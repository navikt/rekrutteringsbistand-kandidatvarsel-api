package no.nav.toi.kandidatvarsel

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.util.ContextInitializer
import ch.qos.logback.core.read.ListAppender
import com.github.navikt.tbd_libs.kafka.Config
import com.github.navikt.tbd_libs.kafka.ConsumerProducerFactory
import com.github.navikt.tbd_libs.rapids_and_rivers.KafkaRapid
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.apache.kafka.clients.CommonClientConfigs
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.producer.ProducerConfig
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.slf4j.Logger.ROOT_LOGGER_NAME
import org.slf4j.LoggerFactory
import java.io.File
import java.util.Properties

/**
 * KafkaRapid i tbd-libs logger Kafka-nøkkelen når publisering feiler. Nøkkelen kan være et fødselsnummer
 * (se publiserPåRapid i MinsideServices), så prod-oppsettet må holde den unna åpen logg.
 */
class KafkaRapidFeilloggTest {

    private val fnr = "12345678910"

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
        val hendelser = medProdLogback {
            val rapid = KafkaRapid(
                factory = ConsumerProducerFactory(kafkaUtenBroker),
                groupId = "test",
                rapidTopic = "toi.rapid-1",
                meterRegistry = SimpleMeterRegistry(),
            )
            rapid.publish(fnr, """{"@event_name":"minsideVarselSvar"}""")
        }

        val feillogg = hendelser.filter { it.formattedMessage.startsWith("failed to produce message") }
        val (teamLogs, åpenLogg) = feillogg.partition { it.erTeamLogs() }

        val åpneHendelserMedFnr = hendelser
            .filterNot { it.erTeamLogs() }
            .filter { it.formattedMessage.contains(fnr) || it.throwableProxy?.message.orEmpty().contains(fnr) }
            .map { "${it.loggerName}: ${it.formattedMessage.replace(fnr, "<fnr>")}" }
        assertThat(åpneHendelserMedFnr).isEmpty()
        assertThat(teamLogs).singleElement().satisfies({ assertThat(it.formattedMessage).contains("key=$fnr") })
        assertThat(åpenLogg).singleElement().satisfies({
            assertThat(it.formattedMessage).contains("key=<maskert>")
            assertThat(it.throwableProxy).isNotNull
        })
    }

    private fun ILoggingEvent.erTeamLogs() = markerList.orEmpty().any { it.name == "TEAM_LOGS" }

    private fun medProdLogback(block: () -> Unit): List<ILoggingEvent> {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val appender = ListAppender<ILoggingEvent>()
        try {
            context.reset()
            JoranConfigurator().apply {
                this.context = context
                doConfigure(File("src/main/resources/logback.xml"))
            }
            appender.context = context
            appender.start()
            context.getLogger(ROOT_LOGGER_NAME).addAppender(appender)
            block()
            return appender.list.toList()
        } finally {
            context.reset()
            ContextInitializer(context).autoConfig()
        }
    }
}
