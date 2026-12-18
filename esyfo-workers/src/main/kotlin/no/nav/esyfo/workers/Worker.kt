package no.nav.esyfo.workers

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal fun technicalName(
    value: String,
    limit: Int = 96,
): String {
    require(value.length <= limit && value.matches(Regex("[a-zA-Z][a-zA-Z0-9_.-]*"))) { "Expected a static technical name" }
    return value
}

internal fun Duration.requirePositive() {
    require(isFinite() && inWholeMilliseconds >= 1) { "Duration must be finite and at least 1 ms" }
}

/** One fixed-delay loop per application instance. The iteration supplies any cross-pod coordination. */
public class BackgroundWorker(
    public val name: String,
    public val interval: Duration,
    private val staleAfter: Duration = maxOf(10.minutes, interval * 3),
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val iteration: suspend () -> Unit,
) {
    private val active = Mutex()
    private val heartbeat = AtomicReference<TimeMark?>()

    init {
        technicalName(name, 128)
        interval.requirePositive()
        staleAfter.requirePositive()
        require(staleAfter > interval)
    }

    /** Returns false on local overlap. The caller sees the original error for a manual iteration. */
    public suspend fun runOnce(): Boolean {
        if (!active.tryLock()) return false
        try {
            currentCoroutineContext().ensureActive()
            heartbeat.set(timeSource.markNow())
            iteration()
            return true
        } finally {
            active.unlock()
        }
    }

    public fun isAlive(): Boolean = heartbeat.get()?.let { it.elapsedNow() < staleAfter } ?: false

    internal suspend fun loop(registry: MeterRegistry) {
        val timer = registry.timer("esyfo.worker.duration", "worker", name)
        val errors = registry.counter("esyfo.worker.errors", "worker", name)
        val overlaps = registry.counter("esyfo.worker.overlaps", "worker", name)
        registry.gauge(
            "esyfo.worker.heartbeat.age.seconds",
            listOf(Tag.of("worker", name)),
            heartbeat,
        ) {
            it
                .get()
                ?.elapsedNow()
                ?.inWholeMilliseconds
                ?.div(1000.0) ?: Double.NaN
        }
        while (currentCoroutineContext().isActive) {
            val started = timeSource.markNow()
            try {
                if (!runOnce()) overlaps.increment()
            } catch (e: Exception) {
                // An interrupted dependency aborts this iteration. Only scope cancellation stops the loop.
                currentCoroutineContext().ensureActive()
                errors.increment()
                // Messages and causes can include the job payload.
                WorkerLog.iterationFailed(name, e)
            } finally {
                timer.record(started.elapsedNow().inWholeNanoseconds, java.util.concurrent.TimeUnit.NANOSECONDS)
            }
            delay(interval)
        }
    }
}

/** Single-use group. The application owns its meter registry, data source and clients. */
public class WorkerGroup(
    workers: List<BackgroundWorker>,
    private val metrics: MeterRegistry,
    private val shutdownTimeout: Duration = 5.seconds,
) : AutoCloseable {
    private val workers = workers.toList()
    private val lock = Any()
    private var running: Map<BackgroundWorker, Job>? = null
    private var closed = false

    init {
        require(this.workers.isNotEmpty())
        require(this.workers.distinctBy { it.name }.size == this.workers.size) { "Duplicate worker name" }
        shutdownTimeout.requirePositive()
    }

    public fun start(scope: CoroutineScope): Unit =
        synchronized(lock) {
            check(!closed && running == null) { "Worker group already started or closed" }
            scope.coroutineContext.ensureActive()
            running =
                workers.associateWith { worker ->
                    scope.launch(Dispatchers.Default + CoroutineName(worker.name)) { worker.loop(metrics) }
                }
        }

    /** Failure of the dependency being called is surfaced by metrics, not liveness. */
    public fun isAlive(): Boolean =
        synchronized(lock) {
            !closed && running?.all { (worker, job) -> job.isActive && worker.isAlive() } == true
        }

    /** Cancellation stops new claims. Work with unknown outcome stays leased for later recovery. */
    public suspend fun stop(): Boolean {
        val jobs =
            synchronized(lock) {
                closed = true
                running.orEmpty().also { it.values.forEach { job -> job.cancel() } }
            }
        return withContext(NonCancellable) {
            val stopped = withTimeoutOrNull(shutdownTimeout) { jobs.values.joinAll() } != null
            if (!stopped) jobs.forEach { (worker, job) -> if (!job.isCompleted) WorkerLog.shutdownTimedOut(worker.name) }
            stopped
        }
    }

    override fun close() {
        runBlocking { stop() }
    }
}
