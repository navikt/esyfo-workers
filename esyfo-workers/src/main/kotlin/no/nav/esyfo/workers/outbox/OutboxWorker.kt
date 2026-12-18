package no.nav.esyfo.workers.outbox

import io.ktor.server.plugins.di.DependencyResolver
import io.ktor.server.plugins.di.resolve
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import no.nav.esyfo.workers.*
import no.nav.esyfo.workers.exposed.databaseTime
import no.nav.esyfo.workers.exposed.workerTransaction
import org.jetbrains.exposed.v1.jdbc.Database
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/** One registration per stable type. Unknown types remain untouched during rolling deployments. */
public class OutboxRegistration(
    public val type: MessageType,
    public val handler: OutboxHandler,
    public val retry: RetryPolicy = RetryPolicy(),
    public val settings: LeaseSettings = LeaseSettings(),
    public val interval: Duration = 5.seconds,
    public val releaseUnstarted: Boolean = false,
    public val retention: Duration? = null,
) {
    init {
        interval.requirePositive()
        retention?.requirePositive()
    }
}

public class OutboxWorker(
    private val database: Database,
    private val registration: OutboxRegistration,
    metrics: MeterRegistry? = null,
) {
    private val type = registration.type
    private val name = "outbox.${type.value}"
    private val worker =
        LeaseWorker<UUID, OutboxMessage>(
            name = name,
            settings = registration.settings,
            metrics = metrics,
            claim = { limit, lease -> database.workerTransaction { claimOutbox(type, limit, lease) } },
            releaseUnstarted =
                if (registration.releaseUnstarted) {
                    { leases -> database.workerTransaction { releaseOutbox(leases) } }
                } else {
                    null
                },
        ) { claimed, budget ->
            val outcome =
                try {
                    withTimeoutOrNull(budget) { registration.handler.handle(claimed.value, budget) } ?: Outcome.Retry
                } catch (_: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    Outcome.Retry
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    WorkerLog.handlerFailed(name, e)
                    Outcome.Retry
                }
            // Completion errors are not handler failures. Leave ambiguous writes to lease recovery.
            currentCoroutineContext().ensureActive()
            database.workerTransaction { finishOutbox(claimed, outcome, registration.retry) }
        }

    public suspend fun runOnce(): BatchReport = worker.runOnce()

    public fun background(): BackgroundWorker = worker.background(registration.interval)
}

/** Use the application's default Database and MeterRegistry inside a Ktor workers block. */
public suspend fun DependencyResolver.outboxWorkers(vararg registrations: OutboxRegistration): List<BackgroundWorker> =
    outboxWorkers(database = resolve(), metrics = resolve(), registrations = registrations.toList())

/** Separate queue sampling from delivery so a slow aggregate cannot stall a handler. */
public fun outboxWorkers(
    database: Database,
    metrics: MeterRegistry,
    registrations: List<OutboxRegistration>,
    snapshotInterval: Duration = 30.seconds,
    retentionInterval: Duration = 1.hours,
    retentionBatchSize: Int = 500,
): List<BackgroundWorker> {
    require(registrations.isNotEmpty() && registrations.distinctBy { it.type }.size == registrations.size) {
        "Expected exactly one handler per configured message type"
    }
    require(retentionBatchSize > 0)
    return buildList {
        registrations.forEach { config ->
            val type = config.type
            add(OutboxWorker(database, config, metrics).background())
            val gauges = QueueGauges(metrics, type)
            add(
                BackgroundWorker("snapshot.${type.value}", snapshotInterval) {
                    gauges.record(database.workerTransaction { outboxSnapshot(type) })
                },
            )
            config.retention?.let { retention ->
                val deleted = metrics.counter("esyfo.outbox.deleted", "message_type", type.value)
                add(
                    BackgroundWorker("retention.${type.value}", retentionInterval) {
                        val count =
                            database.workerTransaction {
                                deleteCompleted(type, databaseTime().minus(retention.toJavaDuration()), retentionBatchSize)
                            }
                        deleted.increment(count.toDouble())
                    },
                )
            }
        }
    }
}

private class QueueGauges(
    registry: MeterRegistry,
    type: MessageType,
) {
    private val latest = AtomicReference<QueueSnapshot?>()

    init {
        fun gauge(
            name: String,
            get: (QueueSnapshot) -> Number,
        ) {
            registry.gauge("esyfo.outbox.$name", listOf(Tag.of("message_type", type.value)), latest) { ref ->
                ref.get()?.let(get)?.toDouble() ?: Double.NaN
            }
        }
        gauge("due") { it.due }
        gauge("waiting") { it.waiting }
        gauge("retrying") { it.retrying }
        gauge("expired") { it.expired }
        gauge("failed") { it.failed }
        gauge("oldest.due.seconds") { it.oldestDueSeconds }
        gauge("oldest.waiting.seconds") { it.oldestWaitingSeconds }
        gauge("snapshot.timestamp.seconds") { it.observedAt.epochSecond }
    }

    fun record(snapshot: QueueSnapshot) {
        latest.set(snapshot)
    }
}
