package no.nav.esyfo.workers.outbox

import kotlinx.serialization.json.JsonObject
import no.nav.esyfo.workers.requirePositive
import no.nav.esyfo.workers.technicalName
import java.time.Instant
import java.util.UUID
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** A stable value stored in PostgreSQL. Prefer application-owned constants. */
@JvmInline
public value class MessageType(
    public val value: String,
) {
    init {
        technicalName(value)
    }
}

@JvmInline
public value class Reason(
    public val code: String,
) {
    init {
        technicalName(code)
    }
}

/** Use opaque keys. Payloads are deliberately omitted from string representations. */
public class NewMessage(
    public val type: MessageType,
    public val dedupKey: String,
    public val externalRef: String,
    public val id: UUID = UUID.randomUUID(),
    public val availableAt: Instant? = null,
    public val payload: JsonObject = JsonObject(emptyMap()),
) {
    init {
        require(dedupKey.isNotBlank() && externalRef.isNotBlank())
    }
}

public class OutboxMessage(
    public val id: UUID,
    public val type: MessageType,
    public val externalRef: String,
    public val payload: JsonObject,
    public val failureCount: Int,
    public val createdAt: Instant,
    public val availableAt: Instant,
)

public sealed interface Outcome {
    public data object Sent : Outcome

    public data class Cancelled(
        val reason: Reason,
    ) : Outcome

    public data class Deferred(
        val until: Instant,
    ) : Outcome

    public data class Failed(
        val reason: Reason,
    ) : Outcome

    public data object Retry : Outcome
}

/** Called after commit. Bound client calls by the supplied budget, and reuse a stable receiver key. */
public fun interface OutboxHandler {
    public suspend fun handle(
        message: OutboxMessage,
        budget: Duration,
    ): Outcome
}

public enum class EnqueueResult { INSERTED, DUPLICATE }

/** Maximum number of recorded technical failures. Claims alone never consume a failure. */
public class RetryPolicy(
    public val maxFailures: Int = 10,
    private val initial: Duration = 1.minutes,
    private val maximum: Duration = 1.hours,
    private val jitter: Double = 0.2,
    private val random: Random = Random.Default,
) {
    init {
        require(maxFailures > 0)
        initial.requirePositive()
        maximum.requirePositive()
        require(initial <= maximum && jitter >= 0 && jitter < 1)
    }

    public fun delayAfter(previousFailures: Int): Duration {
        require(previousFailures >= 0)
        val capped = minOf(maximum, initial * (1 shl previousFailures.coerceAtMost(30)))
        return maxOf(1.milliseconds, capped * (1 - jitter * random.nextDouble()))
    }
}
