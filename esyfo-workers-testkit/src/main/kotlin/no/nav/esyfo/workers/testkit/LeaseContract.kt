package no.nav.esyfo.workers.testkit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import no.nav.esyfo.workers.Lease
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Contract for an isolated table with exactly one due row. Supply callbacks for the
 * application's own store. Expire must leave the old token in place until takeover.
 */
public suspend fun <K : Any> verifyLeaseRecovery(
    claimOne: suspend () -> Lease<K>?,
    expire: suspend (Lease<K>) -> Unit,
    complete: suspend (Lease<K>) -> Boolean,
) {
    val first = checkNotNull(claimOne())
    check(claimOne() == null) { "A live reservation was issued twice" }
    expire(first)
    val second = checkNotNull(claimOne())
    check(first.id == second.id && first.token != second.token) { "Takeover did not rotate the token" }
    check(!complete(first)) { "Stale completion was accepted" }
    check(complete(second)) { "Current owner could not complete" }
    check(!complete(second)) { "Completion was accepted twice" }
}

/** Pause the first transaction after claiming. The second one must finish while its locks are held. */
public suspend fun <K : Any> verifyDisjointClaims(
    expected: Set<K>,
    first: suspend (locked: suspend () -> Unit) -> Set<K>,
    second: suspend () -> Set<K>,
    timeout: Duration = 10.seconds,
): Unit =
    withTimeout(timeout) {
        coroutineScope {
            val locked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val a =
                async {
                    first {
                        locked.complete(Unit)
                        release.await()
                    }
                }
            val b =
                try {
                    locked.await()
                    second()
                } finally {
                    release.complete(Unit)
                }
            val rows = a.await()
            check(rows.isNotEmpty() && b.isNotEmpty() && rows.intersect(b).isEmpty()) { "Claims were not disjoint" }
            check(rows + b == expected) { "Claimed keys differ from the fixture" }
        }
    }
