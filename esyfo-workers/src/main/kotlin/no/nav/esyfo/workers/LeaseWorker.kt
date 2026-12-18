package no.nav.esyfo.workers

import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.toKotlinDuration

@JvmInline
public value class ClaimToken(
    public val value: UUID,
) {
    public companion object {
        public fun fresh(): ClaimToken = ClaimToken(UUID.randomUUID())
    }
}

public data class Lease<K : Any>(
    val id: K,
    val token: ClaimToken,
    val expiresAt: Instant,
) {
    override fun toString(): String = "Lease(expiresAt=$expiresAt)"
}

/** Snapshot of the work at reservation time. Never log the row or its key. */
public class Claimed<K : Any, V : Any>(
    public val lease: Lease<K>,
    public val value: V,
)

public data class LeaseSettings(
    val batchSize: Int = 25,
    val lease: Duration = 5.minutes,
    val startFraction: Double = 0.8,
    val parallelism: Int = 1,
    val maxConsecutiveFailures: Int = 3,
    val maxBatches: Int = 1,
    val runBudget: Duration = lease,
    val commitReserve: Duration = minOf(5.seconds, lease / 5, runBudget / 5),
) {
    init {
        lease.requirePositive()
        runBudget.requirePositive()
        commitReserve.requirePositive()
        require(commitReserve < minOf(lease, runBudget))
        require(batchSize > 0 && parallelism in 1..batchSize && maxBatches > 0)
        require(maxConsecutiveFailures > 0)
        require(startFraction > 0 && startFraction <= 1)
        (lease * startFraction).requirePositive()
    }
}

public enum class RowResult(
    public val countsAsFailure: Boolean,
) {
    COMPLETED(false),
    DEFERRED(false),
    CANCELLED(false),
    RETRY_SCHEDULED(true),
    FAILED(true),
    CLAIM_LOST(true),
    PROCESSING_FAILED(true),
    TIMED_OUT(true),
}

public enum class StopReason {
    EMPTY,
    DRAINED,
    LIMIT,
    BUDGET,
    FAILURES,
    NO_PROGRESS,
    ALREADY_RUNNING,
}

public data class BatchReport(
    val claimed: Int,
    val outcomes: Map<RowResult, Int>,
    val reason: StopReason,
) {
    public val started: Int get() = outcomes.values.sum()
    public val unstarted: Int get() = claimed - started
}

/**
 * The claim callback returns only committed reservations. The processor must fence every write
 * by key and token. Its duration argument excludes the time reserved for acknowledging the row.
 * Never release in-flight work after cancellation or a timeout with an unknown external effect.
 */
public class LeaseWorker<K : Any, V : Any>(
    public val name: String,
    private val settings: LeaseSettings = LeaseSettings(),
    private val clock: Clock = Clock.systemUTC(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
    metrics: MeterRegistry? = null,
    private val isFailure: (RowResult) -> Boolean = { it.countsAsFailure },
    private val claim: suspend (limit: Int, lease: Duration) -> List<Claimed<K, V>>,
    private val releaseUnstarted: (suspend (List<Lease<K>>) -> Unit)? = null,
    private val process: suspend (Claimed<K, V>, Duration) -> RowResult,
) {
    private val active = Mutex()

    init {
        technicalName(name, 128)
    }

    // Register the zero baseline before polling so the first burst is visible to increase().
    private val outcomes = RowResult.entries.associateWith { metrics?.counter("esyfo.worker.rows", "worker", name, "result", it.name) }
    private val stops = StopReason.entries.associateWith { metrics?.counter("esyfo.worker.batches", "worker", name, "reason", it.name) }
    private val unstarted = metrics?.counter("esyfo.worker.unstarted", "worker", name)

    public fun background(interval: Duration): BackgroundWorker =
        BackgroundWorker(name, interval, staleAfter = maxOf(10.minutes, settings.runBudget + interval * 2)) { runOnce() }

    public suspend fun runOnce(): BatchReport {
        if (!active.tryLock()) {
            stops[StopReason.ALREADY_RUNNING]?.increment()
            return BatchReport(0, emptyMap(), StopReason.ALREADY_RUNNING)
        }
        try {
            val report = drain()
            stops[report.reason]?.increment()
            return report
        } finally {
            active.unlock()
        }
    }

    private suspend fun drain(): BatchReport {
        val startedAt = timeSource.markNow()
        val counts = mutableMapOf<RowResult, Int>()
        var total = 0
        var failures = 0

        fun report(reason: StopReason) = BatchReport(total, counts.toMap(), reason)

        fun remaining() = settings.runBudget - startedAt.elapsedNow()

        repeat(settings.maxBatches) {
            currentCoroutineContext().ensureActive()
            if (remaining() <= settings.commitReserve) return report(StopReason.BUDGET)
            val batchStart = timeSource.markNow()
            val rows = claim(settings.batchSize, settings.lease)
            check(rows.size <= settings.batchSize) { "Claim exceeded requested limit" }
            if (rows.isEmpty()) return report(StopReason.EMPTY)
            check(rows.distinctBy { it.lease.id }.size == rows.size) { "Claim returned duplicate keys" }
            total += rows.size
            var progress = false
            var index = 0
            var stop: StopReason? = null
            while (index < rows.size) {
                currentCoroutineContext().ensureActive()
                val wave = rows.subList(index, index + minOf(settings.parallelism, rows.size - index))
                val results = processWave(wave, startedAt, batchStart)
                if (results.size < wave.size) stop = StopReason.BUDGET
                for (result in results) {
                    index++
                    counts[result] = (counts[result] ?: 0) + 1
                    outcomes[result]?.increment()
                    val failed = isFailure(result)
                    if (!failed) progress = true
                    failures = if (failed) failures + 1 else 0
                    if (failures >= settings.maxConsecutiveFailures) stop = StopReason.FAILURES
                }
                if (stop != null) break
            }
            if (stop != null) {
                if (index < rows.size) {
                    unstarted?.increment((rows.size - index).toDouble())
                    if (stop == StopReason.BUDGET) releaseUnstarted?.invoke(rows.drop(index).map { it.lease })
                }
                return report(stop)
            }
            if (!progress) return report(StopReason.NO_PROGRESS)
            if (rows.size < settings.batchSize) return report(StopReason.DRAINED)
        }
        return report(StopReason.LIMIT)
    }

    private suspend fun processWave(
        rows: List<Claimed<K, V>>,
        runStart: TimeMark,
        batchStart: TimeMark,
    ): List<RowResult> =
        coroutineScope {
            val work = mutableListOf<Deferred<RowResult>>()
            for (row in rows) {
                ensureActive()
                val deadline =
                    minOf(
                        settings.runBudget - runStart.elapsedNow(),
                        settings.lease - batchStart.elapsedNow(),
                        java.time.Duration
                            .between(clock.instant(), row.lease.expiresAt)
                            .toKotlinDuration(),
                    )
                if (batchStart.elapsedNow() >= settings.lease * settings.startFraction || deadline <= settings.commitReserve) break
                // Start in order. Only the suffix that never entered a handler may be released.
                work += async(start = CoroutineStart.UNDISPATCHED) { processOne(row, deadline) }
            }
            work.awaitAll()
        }

    private suspend fun processOne(
        row: Claimed<K, V>,
        deadline: Duration,
    ): RowResult =
        try {
            withTimeoutOrNull(deadline) { process(row, deadline - settings.commitReserve) } ?: RowResult.TIMED_OUT
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            RowResult.TIMED_OUT
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            WorkerLog.rowFailed(name, e)
            RowResult.PROCESSING_FAILED
        }
}
