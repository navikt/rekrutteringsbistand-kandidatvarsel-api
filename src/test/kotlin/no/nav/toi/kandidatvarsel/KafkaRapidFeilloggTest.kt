package no.nav.toi.kandidatvarsel

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.ContextInitializer
import ch.qos.logback.core.ConsoleAppender
import ch.qos.logback.core.read.ListAppender
import ch.qos.logback.core.spi.AppenderAttachable
import ch.qos.logback.core.spi.FilterReply
import com.github.navikt.tbd_libs.kafka.Config
import com.github.navikt.tbd_libs.kafka.ConsumerProducerFactory
import com.github.navikt.tbd_libs.rapids_and_rivers.KafkaRapid
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.apache.kafka.clients.CommonClientConfigs
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.producer.ProducerConfig
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Isolated
import org.slf4j.Logger.ROOT_LOGGER_NAME
import org.slf4j.LoggerFactory
import java.io.File
import java.time.Duration
import java.util.Properties

/**
 * KafkaRapid i tbd-libs logger Kafka-nøkkelen når publisering feiler. Nøkkelen kan være et fødselsnummer
 * (se publiserPåRapid i MinsideServices), så prod-oppsettet må holde den unna åpen logg.
 *
 * KafkaRapid logger via den globale LoggerContext, som testen konfigurerer på nytt. Derfor @Isolated.
 */
@Isolated
class KafkaRapidFeilloggTest {

    private val fnr = "12345678910"
    private val kafkaRapidLogger = "com.github.navikt.tbd_libs.rapids_and_rivers.KafkaRapid"

    private val kafkaUtenBroker = object : Config {
        private fun felles(properties: Properties) = Properties().apply {
            putAll(properties)
            put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, "localhost:1")
        }

        override fun producerConfig(properties: Properties) = felles(properties).apply {
            put(ProducerConfig.MAX_BLOCK_MS_CONFIG, "200")
        }

        override fun consumerConfig(groupId: String, properties: Properties) = felles(properties).apply {
            put(ConsumerConfig.GROUP_ID_CONFIG, groupId)
        }

        override fun adminConfig(properties: Properties) = felles(properties)
    }

    @Test
    fun `fødselsnummer som Kafka-nøkkel havner bare i team-logs når publisering feiler`() {
        medProdLogback { context, hendelser ->
            val rapid = KafkaRapid(
                factory = ConsumerProducerFactory(kafkaUtenBroker),
                groupId = "test",
                rapidTopic = "toi.rapid-1",
                meterRegistry = SimpleMeterRegistry(),
            )
            try {
                rapid.publish(fnr, """{"@event_name":"minsideVarselSvar"}""")
            } finally {
                lukkKafkaKlienter(rapid)
            }

            val konsoll = konsollAppender(context)
            val kafkaTraceOgDebug = hendelser.filter { it.loggerName.startsWith("org.apache.kafka") && it.level.levelInt < Level.INFO_INT }
            assertThat(kafkaTraceOgDebug).isNotEmpty.allMatch { it.erTeamLogs() }
            val åpenLogg = hendelser.filter { konsoll.getFilterChainDecision(it) != FilterReply.DENY }
            val åpneLinjerMedFnr = åpenLogg
                .map { String(konsoll.encoder.encode(it)) }
                .filter { it.contains(fnr) }
                .map { it.replace(fnr, "<fnr>") }
            assertThat(åpneLinjerMedFnr).isEmpty()

            val feilITeamLogs = hendelser.filter { it.erTeamLogs() && it.formattedMessage.startsWith("failed to produce message") }
            assertThat(feilITeamLogs).singleElement().satisfies({
                assertThat(it.formattedMessage).contains("key=$fnr")
                assertThat(it.throwableProxy).isNotNull
            })
            assertThat(åpenLogg.filter { it.formattedMessage.startsWith("failed to produce message") })
                .singleElement().satisfies({
                    assertThat(it.formattedMessage).contains("key=<maskert>").contains("ExecutionException <- org.apache.kafka.common.errors.TimeoutException")
                    assertThat(it.throwableProxy).isNull()
                })
        }
    }

    @Test
    fun `nøkler med spesialtegn og meldinger uten feiltekst maskeres`() {
        val nøkler = listOf("HEMMELIG{}", "HEMMELIG: {}", "linje1\nHEMMELIG", "key=<maskert>HEMMELIG")
        nøkler.forEach { nøkkel ->
            val context = LoggerContext().apply { addTurboFilter(MaskerKafkaRapidNokkelFilter()) }
            val appender = ListAppender<ILoggingEvent>().apply { this.context = context; start() }
            context.getLogger(ROOT_LOGGER_NAME).addAppender(appender)

            val feil = IllegalStateException(null as String?, RuntimeException("årsak"))
            context.getLogger(kafkaRapidLogger)
                .error("failed to produce message index=0 of 1, key=$nøkkel: {}", feil.message, feil)

            val (teamLogs, åpenLogg) = appender.list.partition { it.erTeamLogs() }
            assertThat(teamLogs).singleElement().satisfies({
                assertThat(it.formattedMessage).startsWith("failed to produce message index=0 of 1, key=").contains("HEMMELIG")
                if ("{}" !in nøkkel) assertThat(it.formattedMessage).endsWith(": null")
                assertThat(it.throwableProxy).isNotNull
            })
            assertThat(åpenLogg).singleElement().satisfies({
                assertThat(it.formattedMessage).doesNotContain("HEMMELIG").isEqualTo(
                    "failed to produce message index=0 of 1, key=<maskert>: java.lang.IllegalStateException <- java.lang.RuntimeException (detaljer i team-logs)"
                )
                assertThat(it.throwableProxy).isNull()
            })
            context.stop()
        }
    }

    @Test
    fun `TRACE og DEBUG fra Kafka-klienten går bare til team-logs`() {
        val context = LoggerContext().apply { addTurboFilter(MaskerKafkaRapidNokkelFilter()) }
        val appender = ListAppender<ILoggingEvent>().apply { this.context = context; start() }
        context.getLogger(ROOT_LOGGER_NAME).addAppender(appender)
        val kafka = context.getLogger("org.apache.kafka")
        val producer = context.getLogger("org.apache.kafka.clients.producer.KafkaProducer")
        val consumer = context.getLogger("org.apache.kafka.clients.consumer.internals.Fetcher")
        val alleNivåer = listOf(Level.TRACE, Level.DEBUG, Level.INFO, Level.WARN, Level.ERROR)
        val åpent = listOf(Level.INFO, Level.WARN, Level.ERROR)

        // Kafka-klienten logger via LocationAwareLogger.log, med ferdig formatert melding og exception separat
        fun loggAlleNivåer(logger: Logger): Pair<List<Level>, List<Level>> {
            appender.list.clear()
            alleNivåer.forEach {
                logger.log(null, javaClass.name, Level.toLocationAwareLoggerInteger(it), "record med key HEMMELIG", null, IllegalStateException("feil"))
            }
            val (teamLogs, åpenLogg) = appender.list.partition { it.erTeamLogs() }
            assertThat(teamLogs).allMatch { it.formattedMessage == "record med key HEMMELIG" && it.throwableProxy != null }
            return teamLogs.map { it.level } to åpenLogg.map { it.level }
        }

        kafka.level = Level.TRACE
        assertThat(producer.isTraceEnabled).isTrue
        assertThat(loggAlleNivåer(producer)).isEqualTo(listOf(Level.TRACE, Level.DEBUG) to åpent)
        assertThat(loggAlleNivåer(consumer)).isEqualTo(listOf(Level.TRACE, Level.DEBUG) to åpent)

        kafka.level = Level.DEBUG
        assertThat(loggAlleNivåer(producer)).isEqualTo(listOf(Level.DEBUG) to åpent)

        kafka.level = Level.INFO
        assertThat(producer.isTraceEnabled).isFalse
        assertThat(loggAlleNivåer(producer)).isEqualTo(emptyList<Level>() to åpent)

        consumer.level = Level.TRACE
        assertThat(loggAlleNivåer(consumer)).isEqualTo(listOf(Level.TRACE, Level.DEBUG) to åpent)
        context.stop()
    }

    private fun ILoggingEvent.erTeamLogs() = markerList.orEmpty().any { it.name == "TEAM_LOGS" }

    // KafkaRapid lukker ikke producer og consumer når den ikke er startet, så testen gjør det selv.
    private fun lukkKafkaKlienter(rapid: KafkaRapid) {
        listOf("producer", "consumer").forEach { felt ->
            val klient = KafkaRapid::class.java.getDeclaredField(felt).apply { isAccessible = true }.get(rapid)
            klient.javaClass.getMethod("close", Duration::class.java).invoke(klient, Duration.ZERO)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun konsollAppender(context: LoggerContext): ConsoleAppender<ILoggingEvent> {
        val otel = context.getLogger(ROOT_LOGGER_NAME).getAppender("loggIJsonFormatTilKibana-OTEL")
            as AppenderAttachable<ILoggingEvent>
        return otel.getAppender("loggIJsonFormatTilKibana") as ConsoleAppender<ILoggingEvent>
    }

    private fun medProdLogback(block: (LoggerContext, List<ILoggingEvent>) -> Unit) {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val appender = ListAppender<ILoggingEvent>()
        try {
            context.reset()
            JoranConfigurator().apply {
                this.context = context
                doConfigure(File("src/main/resources/logback.xml"))
            }
            // Kafka-klienten kan logge recorden med nøkkel på TRACE. Slår det på for å sjekke at ingenting havner i åpen logg.
            context.getLogger("org.apache.kafka").level = Level.TRACE
            appender.context = context
            appender.start()
            context.getLogger(ROOT_LOGGER_NAME).addAppender(appender)
            block(context, appender.list)
        } finally {
            context.reset()
            ContextInitializer(context).autoConfig()
        }
    }
}
