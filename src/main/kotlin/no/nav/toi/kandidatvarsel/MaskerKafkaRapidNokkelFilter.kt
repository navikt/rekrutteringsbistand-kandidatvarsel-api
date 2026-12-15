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
 * Filteret stopper den opprinnelige hendelsen, sender den uendret til team-logs og logger en
 * maskert kopi i åpen logg.
 */
class MaskerKafkaRapidNokkelFilter : TurboFilter() {

    private val kafkaRapidLogger = "com.github.navikt.tbd_libs.rapids_and_rivers.KafkaRapid"
    private val teamLogs: Marker = MarkerFactory.getMarker("TEAM_LOGS")
    private val nokkel = Regex("""key=.*?: \{}$""", RegexOption.DOT_MATCHES_ALL)
    private val maskert = "key=<maskert>: {}"

    override fun decide(
        marker: Marker?,
        logger: Logger,
        level: Level,
        format: String?,
        params: Array<out Any?>?,
        t: Throwable?,
    ): FilterReply {
        if (logger.name != kafkaRapidLogger || format == null) return FilterReply.NEUTRAL
        if (!format.startsWith("failed to produce message") || !format.contains("key=")) return FilterReply.NEUTRAL
        if (marker?.contains(teamLogs) == true || format.endsWith(maskert)) return FilterReply.NEUTRAL

        val argumenter = listOfNotNull(*params.orEmpty(), t).toTypedArray()
        logger.log(teamLogs, level, format, argumenter)
        logger.log(null, level, maskerNokkel(format), argumenter)
        return FilterReply.DENY
    }

    private fun maskerNokkel(format: String) =
        if (nokkel.containsMatchIn(format)) format.replace(nokkel, maskert)
        else format.substringBefore("key=") + maskert

    private fun Logger.log(marker: Marker?, level: Level, format: String, argumenter: Array<Any>) {
        when (level) {
            Level.ERROR -> error(marker, format, *argumenter)
            Level.WARN -> warn(marker, format, *argumenter)
            Level.INFO -> info(marker, format, *argumenter)
            Level.DEBUG -> debug(marker, format, *argumenter)
            else -> trace(marker, format, *argumenter)
        }
    }
}
