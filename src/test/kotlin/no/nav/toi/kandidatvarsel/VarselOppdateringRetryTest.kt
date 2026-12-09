package no.nav.toi.kandidatvarsel

import no.nav.toi.kandidatvarsel.minside.OPPDATERING_TOPIC
import no.nav.toi.kandidatvarsel.minside.pollOppdateringer
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

/**
 * Når behandlingen av en batch feiler, skal den samme batchen leveres på nytt ved neste poll.
 * Ingen melding skal hoppes over, og offset skal ikke committes forbi meldinger som ikke er behandlet.
 *
 * Testene bruker [KafkaLogg] i stedet for en ren [MockConsumer]. MockConsumer glemmer en melding
 * så snart den er levert, og kan derfor ikke levere den på nytt etter `seek`. En ekte broker
 * beholder meldingene, så KafkaLogg leverer alt fra og med consumerens posisjon ved hver poll.
 */
@Disabled("TODO Are: Un-ignore etter fiks i prodkoden")
class VarselOppdateringRetryTest {

    @Test
    fun `batch som feilet leveres på nytt ved neste poll`() {
        val consumer = KafkaLogg().apply { leggTil(0) }

        consumer.pollMedFeil()
        val mottatt = consumer.pollOgSamle()

        assertThat(mottatt).containsExactly("$PARTISJON:0")
        assertThat(consumer.committedOffset()).isEqualTo(1)
    }

    @Test
    fun `batch som feilet hoppes ikke over når nye meldinger har kommet`() {
        val consumer = KafkaLogg().apply { leggTil(0) }

        consumer.pollMedFeil()
        consumer.leggTil(1)
        val mottatt = consumer.pollOgSamle()

        assertThat(mottatt).containsExactly("$PARTISJON:0", "$PARTISJON:1")
        assertThat(consumer.committedOffset()).isEqualTo(2)
    }

    @Test
    fun `hele batchen leveres på nytt når feilen skjer midt i batchen`() {
        val consumer = KafkaLogg().apply {
            leggTil(0)
            leggTil(1)
            leggTil(2)
        }

        assertThatThrownBy {
            consumer.pollOppdateringer { oppdateringer ->
                oppdateringer.forEach { if (it.partitionOffset == "$PARTISJON:1") throw RuntimeException("databasen er nede") }
            }
        }.hasMessage("databasen er nede")
        val mottatt = consumer.pollOgSamle()

        assertThat(mottatt).containsExactly("$PARTISJON:0", "$PARTISJON:1", "$PARTISJON:2")
        assertThat(consumer.committedOffset()).isEqualTo(3)
    }

    @Test
    fun `offset committes ikke forbi en batch som feilet etter en vellykket batch`() {
        val consumer = KafkaLogg().apply { leggTil(0) }
        assertThat(consumer.pollOgSamle()).containsExactly("$PARTISJON:0")
        assertThat(consumer.committedOffset()).isEqualTo(1)

        consumer.leggTil(1)
        consumer.pollMedFeil()
        val mottatt = consumer.pollOgSamle()

        assertThat(mottatt).containsExactly("$PARTISJON:1")
        assertThat(consumer.committedOffset()).isEqualTo(2)
    }

    @Test
    fun `batch leveres på nytt etter flere feil på rad`() {
        val consumer = KafkaLogg().apply { leggTil(0) }

        consumer.pollMedFeil()
        consumer.pollMedFeil()
        consumer.pollMedFeil()
        val mottatt = consumer.pollOgSamle()

        assertThat(mottatt).containsExactly("$PARTISJON:0")
        assertThat(consumer.committedOffset()).isEqualTo(1)
    }

    private fun KafkaLogg.pollMedFeil() {
        assertThatThrownBy {
            pollOppdateringer { oppdateringer ->
                oppdateringer.toList()
                throw RuntimeException("databasen er nede")
            }
        }.hasMessage("databasen er nede")
    }

    private fun KafkaLogg.pollOgSamle(): List<String> {
        val mottatt = mutableListOf<String>()
        pollOppdateringer { oppdateringer -> oppdateringer.forEach { mottatt += it.partitionOffset } }
        return mottatt
    }
}

private const val PARTISJON = 3
private val partisjon = TopicPartition(OPPDATERING_TOPIC, PARTISJON)

/**
 * Consumer med én partisjon som oppfører seg som en broker: meldingene blir liggende,
 * og hver poll leverer alle meldinger fra og med nåværende posisjon.
 */
private class KafkaLogg : MockConsumer<String, String>("earliest") {
    private val logg = mutableListOf<ConsumerRecord<String, String>>()

    init {
        assign(setOf(partisjon))
        updateBeginningOffsets(mapOf(partisjon to 0L))
        updateEndOffsets(mapOf(partisjon to 0L))
    }

    fun leggTil(offset: Long) {
        val varselId = UUID.randomUUID().toString()
        logg += ConsumerRecord(
            OPPDATERING_TOPIC,
            PARTISJON,
            offset,
            varselId,
            """{"@event_name":"opprettet","varseltype":"beskjed","varselId":"$varselId","namespace":"team-test","appnavn":"demo-app"}""",
        )
    }

    fun committedOffset(): Long? = committed(setOf(partisjon))[partisjon]?.offset()

    @Synchronized
    override fun poll(timeout: Duration): ConsumerRecords<String, String> {
        val fraOgMed = position(partisjon)
        val leverte = logg.filter { it.offset() >= fraOgMed }
        if (leverte.isEmpty()) return ConsumerRecords.empty()

        val neste = leverte.last().offset() + 1
        seek(partisjon, neste)
        return ConsumerRecords(mapOf(partisjon to leverte), mapOf(partisjon to OffsetAndMetadata(neste)))
    }
}
