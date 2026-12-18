package no.nav.esyfo.workers

import ch.qos.logback.classic.Logger
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import no.nav.esyfo.observability.testkit.RuntimeLogContract
import no.nav.esyfo.observability.testkit.captureLogs
import no.nav.esyfo.workers.exposed.databaseTime
import no.nav.esyfo.workers.exposed.workerTransaction
import no.nav.esyfo.workers.outbox.*
import no.nav.esyfo.workers.testkit.PostgresFixture
import no.nav.esyfo.workers.testkit.verifyDisjointClaims
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OutboxTest {
    private lateinit var pg: PostgresFixture
    private val type = MessageType("PUBLISH")
    private val other = MessageType("FUTURE")
    private val lease = 5.minutes

    @BeforeAll
    fun start() {
        pg = PostgresFixture()
        runBlocking { tx { exec("CREATE TABLE orders(id bigint primary key)") } }
    }

    @AfterAll
    fun stop() {
        pg.close()
    }

    @BeforeEach
    fun reset() {
        runBlocking { tx { exec("TRUNCATE outbox, orders") } }
    }

    private suspend fun <T> tx(block: JdbcTransaction.() -> T) = pg.database.workerTransaction(block = block)

    private fun message(
        key: String = "one",
        kind: MessageType = type,
        at: Instant? = null,
    ) = NewMessage(kind, key, "order-key", availableAt = at, payload = buildJsonObject { put("v", JsonPrimitive(42)) })

    private suspend fun take() = tx { claimOutbox(type, 1, lease).single() }

    private suspend fun snapshot() = tx { outboxSnapshot(type) }

    private suspend fun add(message: NewMessage = message()) = tx { enqueueOutboxMessage(message) }

    private suspend fun now() = tx { databaseTime() }

    private suspend fun due() {
        tx { exec("UPDATE outbox SET available_at=now() WHERE status='READY'") }
    }

    private suspend fun failedAt() =
        tx {
            exec("SELECT completed_at FROM outbox WHERE status='FAILED'") {
                check(it.next())
                it.getObject(1, OffsetDateTime::class.java).toInstant()
            }!!
        }

    private fun worker(handler: OutboxHandler) = OutboxWorker(pg.database, OutboxRegistration(type, handler))

    @Test
    fun `rolls back domain and command together`() =
        runBlocking {
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    tx {
                        exec("INSERT INTO orders VALUES (1)")
                        enqueueOutboxMessage(message())
                        error("undo")
                    }
                }
            }
            assertEquals(0L, snapshot().waiting)
            assertEquals(
                0,
                tx {
                    exec("SELECT count(*) FROM orders") {
                        it.next()
                        it.getInt(1)
                    }
                },
            )
        }

    @Test
    fun `deduplication is per type and keeps original payload and id`() =
        runBlocking {
            val input = message()
            assertEquals(EnqueueResult.INSERTED, add(input))
            assertEquals(EnqueueResult.DUPLICATE, add(message()))
            assertEquals(EnqueueResult.INSERTED, add(message(kind = other)))
            val claim = take()
            assertEquals(input.id, claim.value.id)
            assertEquals(input.payload, claim.value.payload)
            assertFalse(input.toString().contains(input.externalRef))
            assertFalse(claim.value.toString().contains(input.externalRef))
            assertTrue(tx { claimOutbox(type, 100, lease) }.isEmpty())
            assertEquals(1L, tx { outboxSnapshot(other) }.due)
        }

    @Test
    fun `concurrent enqueues yield one order`() =
        runBlocking {
            val outcomes = List(4) { async(Dispatchers.IO) { add() } }.awaitAll()
            assertEquals(1, outcomes.count { it == EnqueueResult.INSERTED })
            assertEquals(3, outcomes.count { it == EnqueueResult.DUPLICATE })
        }

    @Test
    fun `replicas split work while locks are held`() =
        runBlocking {
            val rows = List(50) { message("k-$it") }
            tx { rows.forEach { enqueueOutboxMessage(it) } }
            verifyDisjointClaims(
                expected = rows.map { it.id }.toSet(),
                first = { locked ->
                    withContext(Dispatchers.IO) {
                        suspendTransaction(db = pg.database) {
                            val result = claimOutbox(type, 25, lease).map { it.lease.id }.toSet()
                            locked()
                            result
                        }
                    }
                },
                second = { tx { claimOutbox(type, 25, lease).map { it.lease.id }.toSet() } },
            )
        }

    @Test
    fun `scheduled rows and unfinished rows have distinct queue ages`() =
        runBlocking {
            add(message(at = now().plusSeconds(120)))
            val view = snapshot()
            assertEquals(0L, view.due)
            assertEquals(1L, view.waiting)
            assertEquals(0.0, view.oldestDueSeconds)
            assertEquals(StopReason.EMPTY, worker { _, _ -> error("early") }.runOnce().reason)
        }

    @Test
    fun `stale token cannot change the result of a new reservation`() =
        runBlocking {
            add()
            val a = take()
            pg.expire(a.lease.id)
            assertEquals(1L, snapshot().expired)
            val b = take()
            assertNotEquals(a.lease.token, b.lease.token)
            val outcomes =
                listOf(
                    Outcome.Sent,
                    Outcome.Cancelled(Reason("INVALID")),
                    Outcome.Retry,
                    Outcome.Deferred(now().plusSeconds(100)),
                    Outcome.Failed(Reason("PERMANENT")),
                )
            outcomes.forEach { assertEquals(RowResult.CLAIM_LOST, tx { finishOutbox(a, it) }) }
            assertEquals(RowResult.COMPLETED, tx { finishOutbox(b, Outcome.Sent) })
            assertEquals(RowResult.CLAIM_LOST, tx { finishOutbox(b, Outcome.Sent) })
            assertEquals(0L, snapshot().waiting)
        }

    @Test
    fun `late ack before takeover is accepted`() =
        runBlocking {
            add()
            val a = take()
            pg.expire(a.lease.id)
            assertEquals(RowResult.COMPLETED, tx { finishOutbox(a, Outcome.Sent) })
        }

    @Test
    fun `defer resets a technical failure streak and preserves the event key`() =
        runBlocking {
            add()
            val a = take()
            assertEquals(RowResult.RETRY_SCHEDULED, tx { finishOutbox(a, Outcome.Retry) })
            assertEquals(1L, snapshot().retrying)
            assertEquals(0L, snapshot().due)
            due()
            val b = take()
            assertEquals(1, b.value.failureCount)
            assertEquals(a.value.id, b.value.id)
            assertEquals(RowResult.DEFERRED, tx { finishOutbox(b, Outcome.Deferred(databaseTime().plusSeconds(60))) })
            assertEquals(0L, snapshot().retrying)
            due()
            assertEquals(0, take().value.failureCount)
        }

    @Test
    fun `a deferral that has already elapsed spends the retry budget`() =
        runBlocking {
            add()
            val config = OutboxRegistration(type, { _, _ -> Outcome.Deferred(Instant.EPOCH) }, RetryPolicy(maxFailures = 1))
            val report = OutboxWorker(pg.database, config).runOnce()
            assertEquals(1, report.outcomes[RowResult.FAILED])
            assertEquals(1L, snapshot().failed)
            assertEquals(0L, snapshot().waiting)
        }

    @Test
    fun `exhausted failures require deliberate replay and retain identity`() =
        runBlocking {
            val input = message()
            add(input)
            val a = take()
            assertEquals(RowResult.FAILED, tx { finishOutbox(a, Outcome.Retry, RetryPolicy(maxFailures = 1)) })
            assertEquals(1L, snapshot().failed)
            val time = failedAt()
            assertFalse(tx { requeueFailed(input.id, time.minusSeconds(1)) })
            assertTrue(tx { requeueFailed(input.id, time) })
            assertFalse(tx { requeueFailed(input.id, time) })
            val b = take()
            assertEquals(input.id, b.value.id)
            assertEquals(0, b.value.failureCount)
        }

    @Test
    fun `cancellation and bounded deletion leave active and failed commands untouched`() =
        runBlocking {
            add()
            val a = take()
            add(message("two"))
            add(message("three"))
            assertEquals(2, tx { cancelPending(type, "order-key", Reason("SUPERSEDED")) })
            assertEquals(RowResult.FAILED, tx { finishOutbox(a, Outcome.Failed(Reason("INVALID"))) })
            add(message("four"))
            assertEquals(1, tx { deleteCompleted(type, databaseTime(), 1) })
            assertEquals(1, tx { deleteCompleted(type, databaseTime(), 10) })
            assertEquals(1L, snapshot().failed)
            assertEquals(1L, snapshot().due)
        }

    @Test
    fun `handler runs after commit and stale ack does not undo a newer send`() =
        runBlocking {
            add()
            val calls = mutableListOf<UUID>()
            val peer =
                worker { row, _ ->
                    calls.add(row.id)
                    Outcome.Sent
                }
            val a =
                worker { row, _ ->
                    assertNull(TransactionManager.currentOrNull())
                    calls.add(row.id)
                    pg.expire(row.id)
                    assertEquals(1, peer.runOnce().outcomes[RowResult.COMPLETED])
                    Outcome.Sent
                }
            assertEquals(1, a.runOnce().outcomes[RowResult.CLAIM_LOST])
            assertEquals(2, calls.size)
            assertEquals(1, calls.distinct().size)
            assertEquals(0L, snapshot().waiting)
        }

    @Test
    fun `a failed completion cannot turn into another send in the same round`() =
        runBlocking {
            val input = message()
            add(input)
            tx { exec("ALTER TABLE outbox ADD CONSTRAINT reject_sent CHECK (status <> 'SENT')") }
            val calls = mutableListOf<UUID>()
            val sender =
                worker { row, _ ->
                    calls.add(row.id)
                    Outcome.Sent
                }
            try {
                assertEquals(1, sender.runOnce().outcomes[RowResult.PROCESSING_FAILED])
            } finally {
                tx { exec("ALTER TABLE outbox DROP CONSTRAINT reject_sent") }
            }
            assertEquals(0L, snapshot().retrying)
            assertEquals(0, sender.runOnce().started)
            pg.expire(input.id)
            assertEquals(1, sender.runOnce().outcomes[RowResult.COMPLETED])
            assertEquals(listOf(input.id, input.id), calls)
        }

    @Test
    fun `a cancelled dependency does not strand the rest of the batch`() =
        runBlocking {
            val first = message(at = now().minusSeconds(10))
            add(first)
            add(message("second"))
            val report =
                worker { row, _ ->
                    if (row.id == first.id) CompletableDeferred<Outcome>().apply { cancel() }.await()
                    Outcome.Sent
                }.runOnce()
            assertEquals(mapOf(RowResult.RETRY_SCHEDULED to 1, RowResult.COMPLETED to 1), report.outcomes)
            assertEquals(1L, snapshot().retrying)
            assertEquals(1L, snapshot().waiting)
        }

    @Test
    fun `shutdown preserves claim without spending a failure`() =
        runBlocking {
            val input = message()
            add(input)
            val started = CompletableDeferred<Unit>()
            val job =
                launch {
                    worker { _, _ ->
                        started.complete(Unit)
                        awaitCancellation()
                    }.runOnce()
                }
            withTimeout(5.seconds) { started.await() }
            job.cancelAndJoin()
            assertEquals(0L, snapshot().due)
            pg.expire(input.id)
            assertEquals(0, take().value.failureCount)
        }

    @Test
    fun `unexpected handler failures are retried without logging their messages`() =
        runBlocking {
            add()
            val capture = captureLogs(LoggerFactory.getLogger("no.nav.esyfo.workers") as Logger, "JSON")
            val report = capture.use { worker { row, _ -> error("synthetic failure ${row.externalRef}") }.runOnce() }
            RuntimeLogContract
                .forEvents(
                    WorkerLog.handler,
                    exceptionTypes = setOf("IllegalStateException"),
                ).assertValid(capture.records, expectedCount = 1)
            val record = capture.records.single()
            assertTrue(record.contains("IllegalStateException"))
            assertFalse(record.contains("synthetic failure") || record.contains("order-key") || record.contains("stack_trace"))
            assertEquals(1, report.outcomes[RowResult.RETRY_SCHEDULED])
            assertEquals(1L, snapshot().retrying)
        }

    @Test
    fun `one handler per type and only known types are polled`() =
        runBlocking {
            val meters = SimpleMeterRegistry()
            val registration = OutboxRegistration(type, { _, _ -> Outcome.Sent }, retention = 5.minutes)
            assertThrows(IllegalArgumentException::class.java) {
                outboxWorkers(pg.database, meters, listOf(registration, registration))
            }
            add(message(kind = other))
            add()
            val jobs = outboxWorkers(pg.database, meters, listOf(registration))
            assertEquals(3, jobs.size)
            assertEquals(
                0.0,
                meters
                    .get("esyfo.worker.rows")
                    .tag("result", "CLAIM_LOST")
                    .counter()
                    .count(),
            )
            jobs.forEach { it.runOnce() }
            assertEquals(0.0, meters.get("esyfo.outbox.due").gauge().value())
            assertEquals(
                1.0,
                meters
                    .get("esyfo.worker.rows")
                    .tag("result", "COMPLETED")
                    .counter()
                    .count(),
            )
            assertTrue(meters.get("esyfo.outbox.snapshot.timestamp.seconds").gauge().value() > 0)
            assertEquals(1L, tx { outboxSnapshot(other) }.due)
            meters.close()
        }

    @Test
    fun `a local handler timeout is retried without killing the loop`() =
        runBlocking {
            add()
            val report = worker { _, _ -> withTimeout(20) { awaitCancellation() } }.runOnce()
            assertEquals(1, report.outcomes[RowResult.RETRY_SCHEDULED])
            assertEquals(1L, snapshot().retrying)
        }

    @Test
    fun `no handler is invoked when a caller already owns a transaction`() =
        runBlocking {
            add()
            val sender = worker { _, _ -> fail("Unexpected send") }
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    suspendTransaction(db = pg.database) { sender.runOnce() }
                }
            }
            assertEquals(1L, snapshot().due)
        }

    @Test
    fun `a stale release cannot give away a peers reservation`() =
        runBlocking {
            add()
            val a = take()
            pg.expire(a.lease.id)
            val b = take()
            tx { releaseOutbox(listOf(a.lease)) }
            assertEquals(0L, snapshot().due)
            tx { releaseOutbox(listOf(b.lease)) }
            assertEquals(1L, snapshot().due)
            assertEquals(0, take().value.failureCount)
        }

    @Test
    fun `an uncommitted domain transaction is invisible to another session`() =
        runBlocking {
            val inserted = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val writer =
                async(Dispatchers.IO) {
                    suspendTransaction(db = pg.database) {
                        enqueueOutboxMessage(message())
                        inserted.complete(Unit)
                        resume.await()
                    }
                }
            try {
                withTimeout(5.seconds) { inserted.await() }
                assertEquals(0L, snapshot().waiting)
            } finally {
                resume.complete(Unit)
            }
            writer.await()
            assertEquals(1L, snapshot().waiting)
        }
}
