package no.nav.toi.kandidatvarsel

import no.nav.toi.kandidatvarsel.minside.MinsideConsumerErLukket
import no.nav.toi.kandidatvarsel.minside.MinsideProdusent
import no.nav.toi.kandidatvarsel.minside.OPPDATERING_TOPIC
import no.nav.toi.kandidatvarsel.minside.VarselOppdatering
import no.nav.toi.kandidatvarsel.minside.pollOppdateringer
import org.apache.kafka.clients.consumer.CommitFailedException
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.Optional
import java.util.UUID

/**
 * Når behandlingen av en batch feiler, skal den samme batchen leveres på nytt ved neste poll.
 * Ingen melding skal hoppes over, og offset skal ikke committes forbi meldinger som ikke er behandlet.
 *
 * Hendelser om varsler fra andre apper skal hoppes over før de tolkes, slik at de aldri kan stoppe køen.
 * Hendelser om denne appens varsler som ikke kan tolkes, skal stoppe køen i stedet for å gå tapt.
 *
 * Testene bruker [KafkaLogg] i stedet for en ren [MockConsumer]. MockConsumer glemmer en melding
 * så snart den er levert, og kan derfor ikke levere den på nytt etter `seek`. En ekte broker
 * beholder meldingene, så KafkaLogg leverer alt fra og med consumerens posisjon ved hver poll.
 */
class VarselOppdateringRetryTest {

    // Ny levering av batcher som feilet

    @Test
    fun `batch som feilet leveres på nytt ved neste poll`() {
        val consumer = KafkaLogg().apply { leggTil() }

        consumer.pollMedFeil()
        val mottatt = consumer.pollOgSamle()

        assertThat(mottatt).containsExactly("$P0:0")
        assertThat(consumer.committedOffset()).isEqualTo(1)
    }

    @Test
    fun `batch som feilet hoppes ikke over når nye meldinger har kommet`() {
        val consumer = KafkaLogg().apply { leggTil() }

        consumer.pollMedFeil()
        consumer.leggTil()
        val mottatt = consumer.pollOgSamle()

        assertThat(mottatt).containsExactly("$P0:0", "$P0:1")
        assertThat(consumer.committedOffset()).isEqualTo(2)
    }

    @Test
    fun `hele batchen leveres på nytt når feilen skjer midt i batchen`() {
        val consumer = KafkaLogg().apply {
            leggTil()
            leggTil()
            leggTil()
        }

        assertThatThrownBy {
            consumer.pollOppdateringer(denneAppen) { oppdateringer ->
                oppdateringer.forEach { if (it.partitionOffset == "$P0:1") throw RuntimeException("databasen er nede") }
            }
        }.hasMessage("databasen er nede")
        val mottatt = consumer.pollOgSamle()

        assertThat(mottatt).containsExactly("$P0:0", "$P0:1", "$P0:2")
        assertThat(consumer.committedOffset()).isEqualTo(3)
    }

    @Test
    fun `offset committes ikke forbi en batch som feilet etter en vellykket batch`() {
        val consumer = KafkaLogg().apply { leggTil() }
        assertThat(consumer.pollOgSamle()).containsExactly("$P0:0")
        assertThat(consumer.committedOffset()).isEqualTo(1)

        consumer.leggTil()
        consumer.pollMedFeil()
        val mottatt = consumer.pollOgSamle()

        assertThat(mottatt).containsExactly("$P0:1")
        assertThat(consumer.committedOffset()).isEqualTo(2)
    }

    @Test
    fun `batch leveres på nytt etter flere feil på rad`() {
        val consumer = KafkaLogg().apply { leggTil() }

        consumer.pollMedFeil()
        consumer.pollMedFeil()
        consumer.pollMedFeil()
        val mottatt = consumer.pollOgSamle()

        assertThat(mottatt).containsExactly("$P0:0")
        assertThat(consumer.committedOffset()).isEqualTo(1)
    }

    @Test
    fun `begge partisjoner leveres på nytt når batchen feiler`() {
        val consumer = KafkaLogg(P0, P1).apply {
            leggTil(partisjon = P0)
            leggTil(partisjon = P1)
            leggTil(partisjon = P1)
        }

        consumer.pollMedFeil()
        assertThat(consumer.committedOffset(P0)).isNull()
        assertThat(consumer.committedOffset(P1)).isNull()

        val mottatt = consumer.pollOgSamle()

        assertThat(mottatt).containsExactlyInAnyOrder("$P0:0", "$P1:0", "$P1:1")
        assertThat(consumer.committedOffset(P0)).isEqualTo(1)
        assertThat(consumer.committedOffset(P1)).isEqualTo(2)
    }

    // Commit av offset

    /**
     * Hvis Kafka avkorter loggen ved et lederbytte, kan nye meldinger få samme offset som
     * meldinger vi allerede har behandlet. Uten `leaderEpoch` kan consumeren da hoppe over
     * nye varseloppdateringer ved omstart eller rebalansering.
     *
     * Testen sjekker at vi committer neste offset og `leaderEpoch` fra `poll()` uendret for
     * hver partisjon, også når neste offset ikke er siste synlige offset pluss én.
     */
    @Test
    fun `committer neste offset og leader epoch fra Kafka for hver partisjon`() {
        // På P0 har Kafka lest en kontrollmelding på offset 1 som appen ikke får i batchen.
        val nesteOffsets = mapOf(
            TopicPartition(OPPDATERING_TOPIC, P0) to OffsetAndMetadata(2L, Optional.of(7), ""),
            TopicPartition(OPPDATERING_TOPIC, P1) to OffsetAndMetadata(1L, Optional.of(9), ""),
        )
        val consumer = KafkaLogg(P0, P1, nesteOffsets = nesteOffsets).apply {
            leggTil(partisjon = P0)
            leggTil(partisjon = P1, verdi = null)
        }

        assertThat(consumer.pollOgSamle()).containsExactly("$P0:0")
        assertThat(consumer.committed(nesteOffsets.keys)).isEqualTo(nesteOffsets)
    }

    @Test
    fun `tom batch gir ingen commit og kaller ikke behandlingen`() {
        val consumer = KafkaLogg()
        var kalt = false

        consumer.pollOppdateringer(denneAppen) { kalt = true }

        assertThat(kalt).isFalse()
        assertThat(consumer.committedOffset()).isNull()
    }

    @Test
    fun `offset committes forbi siste melding også når den er en tombstone`() {
        val consumer = KafkaLogg().apply {
            leggTil()
            leggTil(verdi = null)
        }

        assertThat(consumer.pollOgSamle()).containsExactly("$P0:0")
        assertThat(consumer.committedOffset()).isEqualTo(2)
    }

    @Test
    fun `offset committes forbi siste melding også når den gjelder en annen app`() {
        val consumer = KafkaLogg().apply {
            leggTil()
            leggTil(verdi = hendelse(namespace = "team-test", appnavn = "demo-app"))
        }

        assertThat(consumer.pollOgSamle()).containsExactly("$P0:0")
        assertThat(consumer.committedOffset()).isEqualTo(2)
    }

    @Test
    fun `batch med bare tombstones og hendelser for andre apper sine varsler committes`() {
        val consumer = KafkaLogg().apply {
            leggTil(verdi = null)
            leggTil(verdi = hendelse(namespace = "team-test", appnavn = "demo-app"))
        }

        assertThat(consumer.pollOgSamle()).isEmpty()
        assertThat(consumer.committedOffset()).isEqualTo(2)
    }

    @Test
    fun `batchen spoles ikke tilbake når commit feiler`() {
        val consumer = KafkaLogg().apply {
            leggTil()
            leggTil()
            commitFeil = CommitFailedException()
        }

        assertThatThrownBy { consumer.pollOgSamle() }.isInstanceOf(CommitFailedException::class.java)

        assertThat(consumer.position(TopicPartition(OPPDATERING_TOPIC, P0))).isEqualTo(2)
        assertThat(consumer.committedOffset()).isNull()
    }

    @Test
    fun `spoler bare tilbake partisjoner som fortsatt er tildelt`() {
        val consumer = KafkaLogg(P0, P1).apply {
            leggTil(partisjon = P0)
            leggTil(partisjon = P1)
        }

        assertThatThrownBy {
            consumer.pollOppdateringer(denneAppen) {
                consumer.rebalance(listOf(TopicPartition(OPPDATERING_TOPIC, P0)))
                throw RuntimeException("databasen er nede")
            }
        }.hasMessage("databasen er nede").satisfies({ assertThat(it.suppressed).isEmpty() })

        assertThat(consumer.position(TopicPartition(OPPDATERING_TOPIC, P0))).isEqualTo(0)
    }

    @Test
    fun `rebalansering mellom to forsøk bevarer ucommittede meldinger for både beholdt og mistet partisjon`() {
        val tp0 = TopicPartition(OPPDATERING_TOPIC, P0)
        val tp1 = TopicPartition(OPPDATERING_TOPIC, P1)
        val consumer = KafkaLogg(P0, P1).apply {
            leggTil(partisjon = P0)
            leggTil(partisjon = P1)
        }
        assertThat(consumer.pollOgSamle()).containsExactlyInAnyOrder("$P0:0", "$P1:0")
        assertThat(consumer.committedOffset(P0)).isEqualTo(1)
        assertThat(consumer.committedOffset(P1)).isEqualTo(1)

        consumer.leggTil(partisjon = P0)
        consumer.leggTil(partisjon = P1)
        consumer.pollMedFeil()

        // Consumeren mister P1 før neste forsøk, og beholder bare P0.
        consumer.rebalance(listOf(tp0))
        assertThat(consumer.pollOgSamle()).containsExactly("$P0:1")
        assertThat(consumer.committedOffset(P0)).isEqualTo(2)

        // Når P1 tildeles igjen, står committed offset fortsatt på 1, så P1:1 går ikke tapt.
        consumer.rebalance(listOf(tp0, tp1))
        assertThat(consumer.committedOffset(P1)).isEqualTo(1)
        assertThat(consumer.pollOgSamle()).containsExactly("$P1:1")
        assertThat(consumer.committedOffset(P1)).isEqualTo(2)
    }

    @Test
    fun `opprinnelig feil beholdes når tilbakespolingen feiler`() {
        val seekFeil = IllegalStateException("seek feilet")
        val consumer = KafkaLogg().apply { leggTil() }

        // Settes etter poll, fordi MockConsumer selv kaller seek første gang posisjonen leses.
        assertThatThrownBy {
            consumer.pollOppdateringer(denneAppen) {
                consumer.seekFeil = seekFeil
                throw RuntimeException("databasen er nede")
            }
        }
            .isInstanceOf(MinsideConsumerErLukket::class.java)
            .cause()
            .hasMessage("databasen er nede")
            .satisfies({ assertThat(it.suppressed).containsExactly(seekFeil) })
    }

    @Test
    fun `consumeren lukkes når tilbakespolingen feiler, så ingen senere batch committes forbi batchen som feilet`() {
        val consumer = KafkaLogg().apply { leggTil() }
        assertThat(consumer.pollOgSamle()).containsExactly("$P0:0")
        assertThat(consumer.committedOffset()).isEqualTo(1)

        consumer.leggTil()
        assertThatThrownBy {
            consumer.pollOppdateringer(denneAppen) {
                consumer.seekFeil = IllegalStateException("seek feilet")
                throw RuntimeException("databasen er nede")
            }
        }.isInstanceOf(MinsideConsumerErLukket::class.java).cause().hasMessage("databasen er nede")
        consumer.seekFeil = null
        assertThat(consumer.closed()).isTrue()

        // backgroundThread kaller pollOppdateringer på nytt. Den lukkede consumeren skal kaste
        // i stedet for å levere neste melding og committe forbi P0:1, som ble rullet tilbake.
        consumer.leggTil()
        assertThatThrownBy { consumer.pollOgSamle() }.isInstanceOf(IllegalStateException::class.java)
        assertThat(consumer.commits).containsExactly(mapOf(P0 to 1L))
    }

    @Test
    fun `consumeren lukkes ikke når tilbakespolingen lykkes`() {
        val consumer = KafkaLogg().apply { leggTil() }

        consumer.pollMedFeil()

        assertThat(consumer.closed()).isFalse()
    }

    // Filtrering på eierskap

    @Test
    fun `hendelser for andre apper sine varsler hoppes over uten tolking, også når de ikke kan tolkes`() {
        val annenApp = arrayOf("namespace" to "team-test", "appnavn" to "demo-app")
        val consumer = KafkaLogg().apply {
            leggTil(verdi = hendelse(eventName = "eksternStatusOppdatert", "status" to "ny-ukjent-status", *annenApp))
            leggTil()
            leggTil(verdi = hendelse(eventName = "eksternStatusOppdatert", "status" to "sendt", *annenApp))
            leggTil(verdi = hendelse(eventName = "eksternStatusOppdatert", "status" to "sendt", "kanal" to "BREVDUE", *annenApp))
            leggTil(verdi = hendelse(eventName = "eksternStatusOppdatert", "status" to "feilet", *annenApp))
            leggTil(verdi = hendelse(eventName = "ukjentHendelse", *annenApp))
            leggTil(verdi = """{"namespace":"team-test","appnavn":"demo-app","varselId":42}""")
        }

        assertThat(consumer.pollOgSamle()).containsExactly("$P0:1")
        assertThat(consumer.committedOffset()).isEqualTo(7)
    }

    @Test
    fun `hendelser for en annen app i samme namespace hoppes over`() {
        val consumer = KafkaLogg().apply {
            leggTil(verdi = hendelse(eventName = "ukjentHendelse", "namespace" to denneAppen.namespace, "appnavn" to "annen-app"))
        }

        assertThat(consumer.pollOgSamle()).isEmpty()
        assertThat(consumer.committedOffset()).isEqualTo(1)
    }

    @Test
    fun `hendelse for denne appens varsel med ukjent status stopper køen`() =
        assertKøenStopper(hendelse(eventName = "eksternStatusOppdatert", "status" to "ny-ukjent-status"))

    @Test
    fun `hendelse for denne appens varsel med ukjent hendelsestype stopper køen`() =
        assertKøenStopper(hendelse(eventName = "ukjentHendelse"))

    @Test
    fun `sendt-hendelse for denne appens varsel uten kanal stopper køen`() =
        assertKøenStopper(hendelse(eventName = "eksternStatusOppdatert", "status" to "sendt"))

    @Test
    fun `sendt-hendelse for denne appens varsel med ukjent kanal stopper køen`() =
        assertKøenStopper(hendelse(eventName = "eksternStatusOppdatert", "status" to "sendt", "kanal" to "BREVDUE"))

    @Test
    fun `feilet-hendelse for denne appens varsel uten feilmelding stopper køen`() =
        assertKøenStopper(hendelse(eventName = "eksternStatusOppdatert", "status" to "feilet"))

    @Test
    fun `hendelse for denne appens varsel med tom varselId stopper køen`() =
        assertKøenStopper(hendelse(eventName = "opprettet", "varselId" to ""))

    @Test
    fun `hendelse for denne appens varsel med blank varselId stopper køen`() =
        assertKøenStopper(hendelse(eventName = "opprettet", "varselId" to "   "))

    @Test
    fun `hendelse for denne appens varsel uten varselId stopper køen`() =
        assertKøenStopper("""{"@event_name":"opprettet","namespace":"${denneAppen.namespace}","appnavn":"${denneAppen.appnavn}"}""")

    @Test
    fun `hendelse for en annen apps varsel med tom varselId hoppes over`() {
        val consumer = KafkaLogg().apply { leggTil(verdi = hendelse(eventName = "opprettet", "varselId" to "", namespace = "team-test")) }

        assertThat(consumer.pollOgSamle()).isEmpty()
        assertThat(consumer.committedOffset()).isEqualTo(1)
    }

    @Test
    fun `melding som ikke er gyldig JSON stopper køen`() =
        assertKøenStopper("""{"namespace":"team-test",""")

    @Test
    fun `melding som ikke er et JSON-objekt stopper køen`() =
        assertKøenStopper("""["namespace","team-test"]""")

    @Test
    fun `melding uten namespace og appnavn stopper køen`() =
        assertKøenStopper(hendelse(namespace = null, appnavn = null))

    @Test
    fun `melding med denne appens namespace uten appnavn stopper køen`() =
        assertKøenStopper(hendelse(appnavn = null))

    @Test
    fun `melding med denne appens appnavn uten namespace stopper køen`() =
        assertKøenStopper(hendelse(namespace = null))

    @Test
    fun `melding med tomt namespace og tomt appnavn stopper køen`() =
        assertKøenStopper(hendelse(namespace = "", appnavn = ""))

    @Test
    fun `melding med denne appens namespace og blankt appnavn stopper køen`() =
        assertKøenStopper(hendelse(appnavn = "   "))

    @Test
    fun `melding med tomt namespace og denne appens appnavn stopper køen`() =
        assertKøenStopper(hendelse(namespace = ""))

    @Test
    fun `melding med annet namespace uten appnavn hoppes over`() {
        val consumer = KafkaLogg().apply { leggTil(verdi = hendelse(namespace = "team-test", appnavn = null)) }

        assertThat(consumer.pollOgSamle()).isEmpty()
        assertThat(consumer.committedOffset()).isEqualTo(1)
    }

    @Test
    fun `melding med annet namespace og tomt appnavn hoppes over`() {
        val consumer = KafkaLogg().apply { leggTil(verdi = hendelse(namespace = "team-test", appnavn = "")) }

        assertThat(consumer.pollOgSamle()).isEmpty()
        assertThat(consumer.committedOffset()).isEqualTo(1)
    }

    @Test
    fun `mellomrom rundt denne appens produsentverdier hopper ikke over varselet`() {
        val consumer = KafkaLogg().apply {
            leggTil(verdi = hendelse(namespace = " ${denneAppen.namespace} "))
            leggTil(verdi = hendelse(appnavn = "${denneAppen.appnavn}  "))
            leggTil(verdi = hendelse(namespace = "  ${denneAppen.namespace}", appnavn = " ${denneAppen.appnavn}"))
        }

        assertThat(consumer.pollOgSamle()).containsExactly("$P0:0", "$P0:1", "$P0:2")
        assertThat(consumer.committedOffset()).isEqualTo(3)
    }

    @Test
    fun `mellomrom rundt en annen apps produsentverdier hopper fortsatt over varselet`() {
        val consumer = KafkaLogg().apply {
            leggTil(verdi = hendelse(eventName = "ukjentHendelse", namespace = " team-test "))
            leggTil(verdi = hendelse(eventName = "ukjentHendelse", appnavn = " annen-app "))
        }

        assertThat(consumer.pollOgSamle()).isEmpty()
        assertThat(consumer.committedOffset()).isEqualTo(2)
    }

    /** En melding som stopper køen, skal ikke kalle behandlingen, oppgi partition:offset i feilen, ikke committes og leveres på nytt ved hver poll. */
    private fun assertKøenStopper(verdi: String) {
        val consumer = KafkaLogg().apply {
            leggTil()
            leggTil(verdi = verdi)
        }
        var kalt = false

        repeat(2) {
            assertThatThrownBy { consumer.pollOppdateringer(denneAppen) { kalt = true } }
                .hasMessageContaining("$P0:1")
            assertThat(consumer.position(TopicPartition(OPPDATERING_TOPIC, P0))).isEqualTo(0)
        }

        assertThat(kalt).isFalse()
        assertThat(consumer.committedOffset()).isNull()
    }

    private fun KafkaLogg.pollMedFeil() {
        assertThatThrownBy { pollOppdateringer(denneAppen) { throw RuntimeException("databasen er nede") } }
            .hasMessage("databasen er nede")
    }

    private fun KafkaLogg.pollOgSamle(): List<String> {
        val mottatt = mutableListOf<String>()
        pollOppdateringer(denneAppen) { oppdateringer: List<VarselOppdatering> -> oppdateringer.forEach { mottatt += it.partitionOffset } }
        return mottatt
    }
}

private const val P0 = 3
private const val P1 = 7

/** Testene sender inn sine egne produsentverdier, slik at de ikke avhenger av miljøvariabler. */
private val denneAppen = MinsideProdusent(namespace = "toi", appnavn = "rekrutteringsbistand-kandidatvarsel-api")

/** En hendelse fra Min side. Uten andre verdier er det `opprettet` for et av denne appens varsler. */
private fun hendelse(
    eventName: String = "opprettet",
    vararg felt: Pair<String, String>,
    namespace: String? = denneAppen.namespace,
    appnavn: String? = denneAppen.appnavn,
): String {
    val alle = linkedMapOf<String, String?>(
        "@event_name" to eventName,
        "varseltype" to "beskjed",
        "varselId" to UUID.randomUUID().toString(),
        "namespace" to namespace,
        "appnavn" to appnavn,
    )
    felt.forEach { [navn, verdi] -> alle[navn] = verdi }
    return alle.filterValues { it != null }.entries.joinToString(",", "{", "}") { (navn, verdi) -> "\"$navn\":\"$verdi\"" }
}

/**
 * Consumer som oppfører seg som en broker: meldingene blir liggende,
 * og hver poll leverer alle meldinger fra og med nåværende posisjon i hver tildelte partisjon.
 * [commitFeil] og [seekFeil] lar testene simulere feil fra Kafka.
 */
private class KafkaLogg(
    vararg partisjoner: Int = intArrayOf(P0),
    private val nesteOffsets: Map<TopicPartition, OffsetAndMetadata> = emptyMap(),
) : MockConsumer<String, String>("earliest") {
    private val logg = mutableMapOf<TopicPartition, MutableList<ConsumerRecord<String, String>>>()
    var commitFeil: RuntimeException? = null
    var seekFeil: RuntimeException? = null

    /** Alle vellykkede commits, som partisjon til offset. Kan leses også etter at consumeren er lukket. */
    val commits = mutableListOf<Map<Int, Long>>()

    init {
        val tildelte = partisjoner.map { TopicPartition(OPPDATERING_TOPIC, it) }
        subscribe(listOf(OPPDATERING_TOPIC))
        rebalance(tildelte)
        updateBeginningOffsets(tildelte.associateWith { 0L })
        updateEndOffsets(tildelte.associateWith { 0L })
    }

    fun leggTil(verdi: String? = hendelse(), partisjon: Int = P0) {
        val tp = TopicPartition(OPPDATERING_TOPIC, partisjon)
        val meldinger = logg.getOrPut(tp) { mutableListOf() }
        @Suppress("UNCHECKED_CAST")
        meldinger += ConsumerRecord<String, String?>(
            OPPDATERING_TOPIC, partisjon, meldinger.size.toLong(), UUID.randomUUID().toString(), verdi,
        ) as ConsumerRecord<String, String>
    }

    fun committedOffset(partisjon: Int = P0): Long? {
        val tp = TopicPartition(OPPDATERING_TOPIC, partisjon)
        return committed(setOf(tp))[tp]?.offset()
    }

    @Synchronized
    override fun poll(timeout: Duration): ConsumerRecords<String, String> {
        // Som KafkaConsumer: en lukket consumer kan ikke polle.
        check(!closed()) { "This consumer has already been closed." }
        val leverte = assignment()
            .associateWith { tp -> logg[tp].orEmpty().filter { it.offset() >= position(tp) } }
            .filterValues { it.isNotEmpty() }
        if (leverte.isEmpty()) return ConsumerRecords.empty()

        val neste = leverte.mapValues { (tp, meldinger) ->
            nesteOffsets[tp] ?: OffsetAndMetadata(meldinger.last().offset() + 1)
        }
        neste.forEach { (tp, offset) -> super.seek(tp, offset.offset()) }
        return ConsumerRecords(leverte, neste)
    }

    @Synchronized
    override fun seek(partition: TopicPartition, offset: Long) {
        seekFeil?.let { throw it }
        super.seek(partition, offset)
    }

    @Synchronized
    override fun commitSync(offsets: Map<TopicPartition, OffsetAndMetadata>) {
        commitFeil?.let { throw it }
        super.commitSync(offsets)
        commits += offsets.entries.associate { (tp, offset) -> tp.partition() to offset.offset() }
    }
}
