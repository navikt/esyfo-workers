package no.nav.esyfo.workers

import kotlinx.coroutines.runBlocking
import no.nav.esyfo.workers.exposed.workerTransaction
import no.nav.esyfo.workers.outbox.*
import no.nav.esyfo.workers.testkit.PostgresFixture
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.sql.SQLException
import kotlin.time.Duration.Companion.minutes

class SchemaTest {
    @Test
    fun `upgrades existing pending claims and rejects inconsistent state`() {
        PostgresFixture(installOutbox = false).use { pg ->
            pg.migrate("1")
            pg.dataSource.connection.use { connection ->
                connection.createStatement().use {
                    it.executeUpdate(
                        """
                        INSERT INTO outbox (uuid,message_type,dedup_key,external_ref,payload,available_at,status,claim_token,lease_until)
                        VALUES (gen_random_uuid(),'DOC','old','1','{}',now(),'CLAIMED',gen_random_uuid(),now() - interval '1 minute')
                        """.trimIndent(),
                    )
                }
            }
            pg.migrate()
            pg.dataSource.connection.use { connection ->
                connection.createStatement().use {
                    assertThrows(SQLException::class.java) { it.executeUpdate("UPDATE outbox SET claim_token = NULL") }
                    assertThrows(SQLException::class.java) { it.executeUpdate("UPDATE outbox SET status = 'FAILED'") }
                    assertThrows(SQLException::class.java) { it.executeUpdate("UPDATE outbox SET payload = '[]'") }
                }
            }
            runBlocking {
                val claim = pg.database.workerTransaction { claimOutbox(MessageType("DOC"), 1, 1.minutes).single() }
                val result = pg.database.workerTransaction { finishOutbox(claim, Outcome.Sent) }
                assertEquals(RowResult.COMPLETED, result)
            }
        }
    }
}
