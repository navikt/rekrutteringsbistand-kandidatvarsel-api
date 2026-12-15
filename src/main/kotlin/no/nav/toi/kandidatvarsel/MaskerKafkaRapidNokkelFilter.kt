package no.nav.toi.kandidatvarsel

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.spi.FilterReply
import org.slf4j.Marker
import org.slf4j.MarkerFactory

/**
 * KafkaRapid i tbd-libs logger Kafka-nøkkelen i åpen logg når publisering feiler:
 * "failed to produce message index=.. of .., key=<nøkkel>: {}". Nøkkelen kan være et fødselsnummer.
 * Filteret stopper den opprinnelige hendelsen og sender den uendret, med exception, til team-logs.
 * Åpen logg får bare en kopi uten nøkkel, med exception-typene i årsakskjeden.
 */
class MaskerKafkaRapidNokkelFilter : TurboFilter() {

    private val kafkaRapidLogger = "com.github.navikt.tbd_libs.rapids_and_rivers.KafkaRapid"
    private val feilmelding = "failed to produce message"
    private val teamLogs: Marker = MarkerFactory.getMarker("TEAM_LOGS")
    private val loggerPåNytt = ThreadLocal.withInitial { false }

    override fun decide(
        marker: Marker?,
        logger: Logger,
        level: Level,
        format: String?,
        params: Array<out Any?>?,
        t: Throwable?,
    ): FilterReply {
        if (logger.name != kafkaRapidLogger || format?.startsWith(feilmelding) != true) return FilterReply.NEUTRAL
        if (loggerPåNytt.get() || marker?.contains(teamLogs) == true) return FilterReply.NEUTRAL

        val argumenter = if (t == null) params.orEmpty() else arrayOf(*params.orEmpty(), t)
        val feil = t ?: params?.lastOrNull() as? Throwable
        loggerPåNytt.set(true)
        try {
            logger.log(teamLogs, level, format, argumenter)
            logger.log(null, level, "${utenNøkkel(format)}key=<maskert>: {} (detaljer i team-logs)", arrayOf(typer(feil)))
        } finally {
            loggerPåNytt.set(false)
        }
        return FilterReply.DENY
    }

    private fun typer(feil: Throwable?) =
        generateSequence(feil) { it.cause?.takeIf { årsak -> årsak !== it } }.take(10).joinToString(" <- ") { it.javaClass.name }

    private fun utenNøkkel(format: String) =
        if (format.contains("key=")) format.substringBefore("key=") else "$feilmelding, "

    private fun Logger.log(marker: Marker?, level: Level, format: String, argumenter: Array<out Any?>) {
        when (level) {
            Level.ERROR -> error(marker, format, *argumenter)
            Level.WARN -> warn(marker, format, *argumenter)
            Level.INFO -> info(marker, format, *argumenter)
            Level.DEBUG -> debug(marker, format, *argumenter)
            else -> trace(marker, format, *argumenter)
        }
    }
}
