package no.nav.esyfo.workers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import no.nav.esyfo.workers.exposed.*
import no.nav.esyfo.workers.testkit.PostgresFixture
import no.nav.esyfo.workers.testkit.verifyLeaseRecovery
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private object Reviews : Table("reviews") {
    val id = long("id")
    val token = javaUUID("token").nullable()
    val until = timestampWithTimeZone("leased_until").nullable()
    val revision = integer("revision")
    val ready = bool("ready")
    val leaseColumns = LeaseColumns(id, token, until)
}

private object Checks : Table("employment_checks") {
    val id = long("id")
    val token = javaUUID("claim_token").nullable()
    val next = timestampWithTimeZone("next_check_at")
    val lease = LeaseColumns.scheduled(id, token, next) { it }
}

class CustomTableTest {
    private val reviewsSchema =
        "CREATE TABLE reviews(id bigint PRIMARY KEY, token uuid, leased_until timestamptz, revision int, ready boolean)"

    @Test
    fun `strict completion checks the deadline after acquiring a contended lock`() =
        runBlocking {
            PostgresFixture(installOutbox = false).use { pg ->
                val db = pg.database
                val row =
                    db.workerTransaction {
                        exec(reviewsSchema)
                        exec("INSERT INTO reviews VALUES (1, NULL, NULL, 1, true)")
                        claimRows(Reviews.leaseColumns, 1, 2.seconds, eligible = { Reviews.ready eq true }) { it[Reviews.id] }.single()
                    }
                pg.dataSource.connection.use { blocker ->
                    blocker.autoCommit = false
                    blocker.createStatement().use { lock ->
                        lock.execute("SELECT id FROM reviews FOR UPDATE")
                        val completion =
                            async(Dispatchers.IO) {
                                db.workerTransaction {
                                    finishClaim(Reviews.leaseColumns, row.lease, requireUnexpired = true) { it[Reviews.ready] = false }
                                }
                            }
                        try {
                            // Release the lock only after the deadline, without changing the row version.
                            lock.execute("SELECT pg_sleep_until(leased_until) FROM reviews")
                            lock
                                .executeQuery(
                                    "SELECT EXISTS (SELECT FROM pg_stat_activity WHERE pg_backend_pid() = ANY(pg_blocking_pids(pid)))",
                                ).use {
                                    assertTrue(it.next() && it.getBoolean(1), "Expected the completing transaction to wait for the row")
                                }
                        } finally {
                            blocker.rollback()
                        }
                        assertFalse(completion.await())
                    }
                }
            }
        }

    @Test
    fun `one column can double as deadline and next due time`() =
        runBlocking {
            PostgresFixture(installOutbox = false).use { pg ->
                val db = pg.database
                db.workerTransaction {
                    exec("CREATE TABLE employment_checks(id bigint PRIMARY KEY, claim_token uuid, next_check_at timestamptz NOT NULL)")
                    exec("INSERT INTO employment_checks VALUES (12, NULL, now())")
                }

                suspend fun reserve() =
                    db.workerTransaction {
                        claimRows(Checks.lease, 1, 1.minutes, eligible = { now -> Checks.next lessEq now }) { it[Checks.id] }
                    }
                val row = reserve().single()
                assertTrue(reserve().isEmpty())
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { db.workerTransaction { finishClaim(Checks.lease, row.lease) {} } }
                }
                val changed =
                    db.workerTransaction {
                        val nextCheck = databaseTime().atOffset(java.time.ZoneOffset.UTC).plusMonths(1)
                        finishClaim(Checks.lease, row.lease) { it[Checks.next] = nextCheck }
                    }
                assertTrue(changed)
                assertTrue(reserve().isEmpty())
                db.workerTransaction { exec("UPDATE employment_checks SET next_check_at = now()") }
                assertNotEquals(row.lease.token, reserve().single().lease.token)
            }
        }

    @Test
    fun `custom table can fence by both expiry and revision`() =
        runBlocking {
            PostgresFixture(installOutbox = false).use { pg ->
                val db = pg.database
                db.workerTransaction {
                    exec(reviewsSchema)
                    exec("INSERT INTO reviews VALUES (41, NULL, NULL, 3, true), (42, NULL, NULL, 4, false)")
                }

                suspend fun reserve() =
                    db.workerTransaction {
                        claimRows(
                            Reviews.leaseColumns,
                            1,
                            1.minutes,
                            projection = listOf(Reviews.revision),
                            eligible = { Reviews.ready eq true },
                        ) { it[Reviews.revision] }.singleOrNull()
                    }

                suspend fun expire() {
                    db.workerTransaction { exec("UPDATE reviews SET leased_until = now() - interval '1 minute' WHERE id=41") }
                }

                suspend fun complete(
                    lease: Lease<Long>,
                    revision: Int,
                ) = db.workerTransaction {
                    finishClaim(Reviews.leaseColumns, lease, requireUnexpired = true, guard = Reviews.revision eq revision) {
                        it[Reviews.ready] = false
                    }
                }
                val first = checkNotNull(reserve())
                assertEquals(41L, first.lease.id)
                assertEquals(3, first.value)
                assertFalse(complete(first.lease, 1))
                expire()
                assertFalse(complete(first.lease, 3))
                verifyLeaseRecovery(
                    claimOne = { reserve()?.lease },
                    expire = { expire() },
                    complete = { complete(it, 3) },
                )
                assertNull(reserve())
            }
        }
}
