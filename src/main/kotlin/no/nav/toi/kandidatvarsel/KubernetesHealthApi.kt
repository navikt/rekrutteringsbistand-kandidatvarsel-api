package no.nav.toi.kandidatvarsel

import io.javalin.http.Handler
import io.javalin.http.HttpStatus
import io.javalin.router.JavalinDefaultRoutingApi
import no.nav.toi.kandidatvarsel.Rolle.UNPROTECTED
import org.flywaydb.core.api.output.MigrateResult
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

fun JavalinDefaultRoutingApi.handleHealth(
    dataSource: DataSource,
    migrationResult: AtomicReference<MigrateResult>,
    isRapidRunning: () -> Boolean,
    isMinsideOppdateringRunning: () -> Boolean,
) {
    fun checks(checks: Map<String, () -> Boolean>) = Handler { ctx ->
        val checkOutcomes = checks.mapValues { it.value() }
        val httpStatus = if (checkOutcomes.all { it.value }) HttpStatus.OK else HttpStatus.SERVICE_UNAVAILABLE
        ctx.status(httpStatus).json(checkOutcomes)
    }

    val isReadyChecks = buildMap {
        put("database") { dataSource.isReady() }
        put("migration") { migrationResult.get()?.success == true }
        put("rapid") { isRapidRunning() }
        put("minsideOppdatering") { isMinsideOppdateringRunning() }
    }

    val isAliveChecks = buildMap {
        put("migration") { migrationResult.get()?.success != false }
        put("rapid") { isRapidRunning() }
        put("minsideOppdatering") { isMinsideOppdateringRunning() }
    }

    get("/internal/ready", checks(isReadyChecks), UNPROTECTED)
    get("/internal/alive", checks(isAliveChecks), UNPROTECTED)
}