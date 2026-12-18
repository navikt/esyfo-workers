package no.nav.esyfo.workers

import no.nav.esyfo.observability.Event
import no.nav.esyfo.observability.createLogger
import no.nav.esyfo.observability.failureFields
import org.slf4j.LoggerFactory
import org.slf4j.event.Level

/** Keep causes out of the logger. The readers only extract technical metadata. */
internal object WorkerLog {
    private val log = createLogger(LoggerFactory.getLogger(BackgroundWorker::class.java))

    class Failure(
        val worker: String,
        val error: Exception,
    )

    private val fields = failureFields<Failure>({ it.error }) + ("worker" to { context: Failure -> context.worker })

    val iteration =
        Event(
            name = "worker_iteration_failed",
            level = Level.ERROR,
            message = "Worker iteration failed",
            operation = "run_worker",
            errorCode = "ITERATION_FAILED",
            fields = fields,
        )
    val processing =
        Event(
            name = "worker_row_failed",
            level = Level.WARN,
            message = "Could not process a reserved row",
            operation = "process_row",
            errorCode = "PROCESSING_FAILED",
            fields = fields,
        )
    val handler =
        Event(
            name = "outbox_handler_failed",
            level = Level.WARN,
            message = "Outbox handler failed",
            operation = "handle_outbox_message",
            errorCode = "HANDLER_FAILED",
            fields = fields,
        )
    private val stopTimeout =
        Event<String>(
            name = "worker_shutdown_timeout",
            level = Level.WARN,
            message = "Worker did not stop within the shutdown budget",
            operation = "stop_worker",
            errorCode = "SHUTDOWN_TIMEOUT",
            fields = mapOf("worker" to { it }),
        )

    fun iterationFailed(
        name: String,
        error: Exception,
    ) = log.event(iteration, Failure(name, error))

    fun rowFailed(
        name: String,
        error: Exception,
    ) = log.event(processing, Failure(name, error))

    fun handlerFailed(
        name: String,
        error: Exception,
    ) = log.event(handler, Failure(name, error))

    fun shutdownTimedOut(name: String) = log.event(stopTimeout, name)
}
