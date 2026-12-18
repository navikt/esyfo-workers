package no.nav.esyfo.workers

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import no.nav.esyfo.workers.outbox.RetryPolicy
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class LeaseWorkerTest {
    private fun rows(size: Int) =
        List(size) {
            Claimed(Lease(it, ClaimToken.fresh(), Instant.now().plusSeconds(3600)), it)
        }

    @Test
    fun `spent start budget releases only the untouched suffix`() =
        runTest {
            val time = TestTimeSource()
            var released = emptyList<Int>()
            val worker =
                LeaseWorker(
                    "send",
                    timeSource = time,
                    claim = { limit, _ -> rows(limit) },
                    releaseUnstarted = { leases -> released = leases.map { it.id } },
                ) { _, _ ->
                    time += 15.seconds
                    RowResult.COMPLETED
                }
            val report = worker.runOnce()
            assertEquals(StopReason.BUDGET, report.reason)
            assertEquals(16, report.started)
            assertEquals(9, report.unstarted)
            assertEquals((16..24).toList(), released)
        }

    @Test
    fun `claim latency is part of the budget`() =
        runTest {
            val time = TestTimeSource()
            val worker =
                LeaseWorker(
                    "slow",
                    timeSource = time,
                    claim = { _, _ ->
                        time += 241.seconds
                        rows(3)
                    },
                ) { _, _ -> fail("No budget") }
            assertEquals(BatchReport(3, emptyMap(), StopReason.BUDGET), worker.runOnce())
        }

    @Test
    fun `one slow item cannot consume the acknowledgement reserve of the next`() =
        runTest {
            val time = TestTimeSource()
            val worker =
                LeaseWorker(
                    "slow",
                    LeaseSettings(lease = 10.seconds, startFraction = 1.0, commitReserve = 2.seconds),
                    timeSource = time,
                    claim = { _, _ -> rows(3) },
                ) { _, budget ->
                    assertEquals(8.seconds, budget)
                    time += 8.seconds
                    RowResult.COMPLETED
                }
            assertEquals(1, worker.runOnce().started)
        }

    @Test
    fun `isolates row failures resets the streak and stops on a systemic error`() =
        runTest {
            val worker =
                LeaseWorker(
                    "send",
                    claim = { _, _ -> rows(12) },
                    releaseUnstarted = { fail<Unit>("Systemic failures should not trigger an immediate retry") },
                ) { row, _ ->
                    when (row.value) {
                        0, 2 -> error("broken")
                        1 -> RowResult.DEFERRED
                        else -> RowResult.RETRY_SCHEDULED
                    }
                }
            val report = worker.runOnce()
            assertEquals(StopReason.FAILURES, report.reason)
            assertEquals(5, report.started)
            assertEquals(2, report.outcomes[RowResult.PROCESSING_FAILED])
        }

    @Test
    fun `full failing batches cannot spin even with a high failure limit`() =
        runTest {
            var polls = 0
            val worker =
                LeaseWorker(
                    "work",
                    LeaseSettings(batchSize = 2, maxBatches = 9),
                    claim = { n, _ ->
                        polls++
                        rows(n)
                    },
                ) { _, _ -> RowResult.CLAIM_LOST }
            assertEquals(StopReason.NO_PROGRESS, worker.runOnce().reason)
            assertEquals(1, polls)
        }

    @Test
    fun `bounded waves respect concurrency and batch limits`() =
        runTest {
            var running = 0
            var peak = 0
            val worker =
                LeaseWorker(
                    "work",
                    LeaseSettings(batchSize = 5, parallelism = 2, maxBatches = 3),
                    claim = { n, _ -> rows(n) },
                ) { _, _ ->
                    peak = maxOf(peak, ++running)
                    delay(5)
                    running--
                    RowResult.COMPLETED
                }
            val report = worker.runOnce()
            assertEquals(15, report.started)
            assertEquals(StopReason.LIMIT, report.reason)
            assertEquals(2, peak)
        }

    @Test
    fun `a local timeout in a custom processor does not cancel the next row`() =
        runTest {
            val worker =
                LeaseWorker("lookup", claim = { _, _ -> rows(2) }) { row, _ ->
                    if (row.value == 0) withTimeout(10) { awaitCancellation() }
                    RowResult.COMPLETED
                }
            val report = worker.runOnce()
            assertEquals(mapOf(RowResult.TIMED_OUT to 1, RowResult.COMPLETED to 1), report.outcomes)
        }

    @Test
    fun `a cancelled dependency only fails its own row`() =
        runTest {
            val worker =
                LeaseWorker("lookup", claim = { _, _ -> rows(2) }) { row, _ ->
                    if (row.value == 0) CompletableDeferred<Unit>().apply { cancel() }.await()
                    RowResult.COMPLETED
                }
            val report = worker.runOnce()
            assertEquals(mapOf(RowResult.PROCESSING_FAILED to 1, RowResult.COMPLETED to 1), report.outcomes)
        }

    @Test
    fun `timeout leaves started reservations alone`() =
        runTest {
            val worker =
                LeaseWorker(
                    "io",
                    claim = { _, _ -> rows(1) },
                    releaseUnstarted = { fail<Unit>("Uncertain effect must remain leased") },
                ) { _, _ -> awaitCancellation() }
            assertEquals(1, worker.runOnce().outcomes[RowResult.TIMED_OUT])
        }

    @Test
    fun `overlap is rejected and cancellation propagates`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val worker =
                LeaseWorker("io", claim = { _, _ -> rows(3) }) { _, _ ->
                    entered.complete(Unit)
                    awaitCancellation()
                }
            val running = launch { worker.runOnce() }
            entered.await()
            assertEquals(StopReason.ALREADY_RUNNING, worker.runOnce().reason)
            running.cancelAndJoin()
            assertTrue(running.isCancelled)
        }

    @Test
    fun `retry doubles up to a finite cap`() {
        val policy = RetryPolicy(initial = 1.minutes, maximum = 5.minutes, jitter = 0.0)
        assertEquals(1.minutes, policy.delayAfter(0))
        assertEquals(4.minutes, policy.delayAfter(2))
        assertEquals(5.minutes, policy.delayAfter(Int.MAX_VALUE))
        val jitter = RetryPolicy(initial = 1.seconds)
        repeat(80) { assertTrue(jitter.delayAfter(0) in 800.milliseconds..1.seconds) }
    }

    @Test
    fun `invalid configurations fail during registration`() {
        assertThrows(IllegalArgumentException::class.java) { LeaseSettings(batchSize = 0) }
        assertThrows(IllegalArgumentException::class.java) { LeaseSettings(startFraction = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { LeaseSettings(parallelism = 30) }
        assertThrows(IllegalArgumentException::class.java) { LeaseSettings(lease = Duration.INFINITE) }
        assertThrows(IllegalArgumentException::class.java) { RetryPolicy(maxFailures = 0) }
        assertThrows(IllegalArgumentException::class.java) { RetryPolicy(jitter = 1.0) }
    }
}
