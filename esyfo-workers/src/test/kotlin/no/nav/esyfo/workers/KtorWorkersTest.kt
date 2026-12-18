package no.nav.esyfo.workers

import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.resolve
import io.ktor.server.testing.testApplication
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class KtorWorkersTest {
    @Test
    fun `DI resolution is passive and shutdown releases the worker before its resources`() {
        val started = CompletableDeferred<Unit>()
        val stopped = AtomicBoolean()
        val stoppedBeforeCleanup = AtomicBoolean()
        val calls = AtomicInteger()
        testApplication {
            application {
                dependencies {
                    provide<MeterRegistry> { SimpleMeterRegistry() }.cleanup {
                        stoppedBeforeCleanup.set(stopped.get())
                        it.close()
                    }
                    provide<AtomicInteger> { calls }
                    workers {
                        val counter = resolve<AtomicInteger>()
                        listOf(
                            BackgroundWorker("ingest", 1.seconds) {
                                counter.incrementAndGet()
                                started.complete(Unit)
                                try {
                                    awaitCancellation()
                                } finally {
                                    stopped.set(true)
                                }
                            },
                        )
                    }
                }
                val observed: WorkerGroup by dependencies
                assertFalse(observed.isAlive())
                assertEquals(0, calls.get())
                assertSame(observed, startWorkers())
                assertThrows(IllegalStateException::class.java) { startWorkers() }
            }
            startApplication()
            withTimeout(5.seconds) { started.await() }
            val group: WorkerGroup by application.dependencies
            assertTrue(group.isAlive())
        }
        assertTrue(stopped.get())
        assertTrue(stoppedBeforeCleanup.get())
        assertEquals(1, calls.get())
    }

    @Test
    fun `failing and idle rounds are live but a stuck worker becomes stale`() =
        runBlocking {
            val meters = SimpleMeterRegistry()
            val time = TestTimeSource()
            val entered = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val worker =
                BackgroundWorker("retry", 15.milliseconds, 1.seconds, time) {
                    when (calls.incrementAndGet()) {
                        1 -> error("synthetic failure")
                        2 -> throw InterruptedException("synthetic interruption")
                        3 -> withTimeout(1.milliseconds) { delay(1.seconds) }
                        else -> {
                            entered.complete(Unit)
                            awaitCancellation()
                        }
                    }
                }
            val group = WorkerGroup(listOf(worker), meters)
            try {
                val handler = CoroutineExceptionHandler { _, error -> entered.completeExceptionally(error) }
                group.start(this + handler)
                withTimeout(5.seconds) { entered.await() }
                assertTrue(group.isAlive())
                assertFalse(worker.runOnce())
                assertEquals(3.0, meters.get("esyfo.worker.errors").counter().count())
                time += 2.seconds
                assertFalse(group.isAlive())
            } finally {
                assertTrue(group.stop())
            }
            assertFalse(group.isAlive())
            assertTrue(group.stop())
            meters.close()
        }

    @Test
    fun `duplicate names fail before launch`() {
        val task = BackgroundWorker("one", 1.seconds) {}
        assertThrows(IllegalArgumentException::class.java) { WorkerGroup(listOf(task, task), SimpleMeterRegistry()) }
    }
}
