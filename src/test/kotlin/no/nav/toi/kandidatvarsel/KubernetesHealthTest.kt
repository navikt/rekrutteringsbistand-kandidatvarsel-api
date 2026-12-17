package no.nav.toi.kandidatvarsel

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KubernetesHealthTest {
    private val app = LocalApp()
    @BeforeEach
    fun beforeEach() = app.prepare()
    @AfterAll
    fun afterAll() = app.close()

    @Test
    fun aliveDuringFlywayMigration() {
        app.migrateResult.set(null)

        app.get("/internal/alive").response().also { [_, response, _] ->
            assertEquals(200, response.statusCode())
        }
    }

    @Test
    fun aliveAfterSuccessfulFlywayMigration() {
        app.migrateResult.get().success = true
        app.get("/internal/alive").response().also { [_, response, _] ->
            assertEquals(200, response.statusCode())
        }
    }

    @Test
    fun notAliveAfterFailingFlywayMigration() {
        app.migrateResult.get().success = false
        app.get("/internal/alive").response().also { [_, response, _] ->
            assertEquals(503, response.statusCode())
        }
    }

    @Test
    fun notAliveWhenMinsideOppdateringHasStopped() {
        app.migrateResult.get().success = true
        app.minsideOppdateringVirker.set(false)
        app.get("/internal/alive").response().also { [_, response, _] ->
            assertEquals(503, response.statusCode())
        }
    }

    @Test
    fun notReadyWhenMinsideOppdateringHasStopped() {
        // Samme konvensjon som for rapiden: ready betyr at alt i appen kjører.
        app.migrateResult.get().success = true
        app.minsideOppdateringVirker.set(false)
        app.get("/internal/ready").response().also { [_, response, _] ->
            assertEquals(503, response.statusCode())
        }
    }

    @Test
    fun notReadyDuringFlywayMigration() {
        app.migrateResult.set(null)

        app.get("/internal/ready").response().also { [_, response, _] ->
            assertEquals(503, response.statusCode())
        }
    }

    @Test
    fun readyAfterSuccessfulFlywayMigration() {
        app.migrateResult.get().success = true
        app.get("/internal/ready").response().also { [_, response, _] ->
            assertEquals(200, response.statusCode())
        }
    }

    @Test
    fun notReadyAfterFailingFlywayMigration() {
        app.migrateResult.get().success = false
        app.get("/internal/ready").response().also { [_, response, _] ->
            assertEquals(503, response.statusCode())
        }
    }

    @Test
    fun becomesReadyWhenFlywayMigrationSucceeds() {
        val successfulMigration = app.migrateResult.getAndSet(null)

        val statusBeforeMigrationCompletes = app.get("/internal/ready").response().second.statusCode()
        assertEquals(503, statusBeforeMigrationCompletes)

        app.migrateResult.set(successfulMigration)

        val statusAfterMigrationSucceeds = app.get("/internal/ready").response().second.statusCode()
        assertEquals(200, statusAfterMigrationSucceeds)
    }
}
