package no.nav.toi.kandidatvarsel.minside

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import no.nav.tms.varsel.action.*
import no.nav.tms.varsel.builder.VarselActionBuilder
import no.nav.toi.kandidatvarsel.SecureLog
import no.nav.toi.kandidatvarsel.noClassLogger
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.producer.Producer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/** Dokumentasjon om minside-varsel: https://navikt.github.io/tms-dokumentasjon/varsler/produsere */

const val BESTILLING_TOPIC = "min-side.aapen-brukervarsel-v1"
const val OPPDATERING_TOPIC = "min-side.aapen-varsel-hendelse-v1"

private val log = noClassLogger()
private val secureLog = SecureLog(log)

/**
 * Hvem Min side registrerer som produsent av varslene denne appen bestiller.
 * Hendelsene på [OPPDATERING_TOPIC] har de samme verdiene i feltene `namespace` og `appnavn`,
 * og vi bruker dem til å skille denne appens varsler fra varslene til andre apper,
 * også andre apper i samme namespace.
 */
data class MinsideProdusent(val namespace: String, val appnavn: String)

fun minsideProdusent() = MinsideProdusent(
    namespace = System.getenv("NAIS_NAMESPACE") ?: "toi",
    appnavn = System.getenv("NAIS_APP_NAME") ?: "kandidatvarsel-api",
)

fun Producer<String, String>.sendBestilling(
    minsideVarsel: MinsideVarsel,
    mal: StillingMal,
    tittel: String,
    arbeidsgiver: String
) {
    val clusterName = System.getenv("NAIS_CLUSTER_NAME") ?: "local"
    val isProd = clusterName == "prod-gcp"

    val varselJson = VarselActionBuilder.opprett {
        type = Varseltype.Beskjed
        varselId = minsideVarsel.varselId
        ident = minsideVarsel.mottakerFnr
        tekster += Tekst(
            default = true,
            tekst = mal.minsideTekst(tittel, arbeidsgiver),
            spraakkode = "nb",
        )
        link = mal.lenkeurl(minsideVarsel.avsenderReferanseId, isProd)
        eksternVarsling {
            preferertKanal = EksternKanal.SMS
            epostVarslingstittel = mal.epostTittel()
            epostVarslingstekst = mal.epostHtmlBody()
            smsVarslingstekst = mal.smsTekst()
        }
        aktivFremTil = ZonedDateTime.now(ZoneId.of("Z")).plusWeeks(10)
        sensitivitet = Sensitivitet.Substantial
        produsent = minsideProdusent().let {
            Produsent(appnavn = it.appnavn, cluster = clusterName, namespace = it.namespace)
        }
    }

    val metadataFuture = send(ProducerRecord(BESTILLING_TOPIC, minsideVarsel.varselId, varselJson))

    // Important to wait for send to finish, as it's only then we know the Kafka-server
    // has acknowledged the record.
    metadataFuture.get()

    log.info("kafkameldig sendt. varselId/key: '{}' metadata: {}", minsideVarsel.varselId, metadataFuture.get())
}

/** Holder genererte tekster for et rekrutteringstreff-varsel */
private data class VarselTekster(
    val minsideTekst: String,
    val smsTekst: String,
    val epostHtmlBody: String
)

/** Genererer tekster for rekrutteringstreff-maler, håndterer parametriserte maler */
private fun genererTekster(
    minsideVarsel: MinsideVarsel,
    mal: RekrutteringstreffMal,
): VarselTekster {
    return when (mal) {
        is ParametrisertRekrutteringstreffMal -> {
            val endringsTekster = minsideVarsel.hentEndringsTekster()
            val malNavn = mal::class.simpleName ?: mal.name
            if (endringsTekster.isEmpty()) {
                log.error("$malNavn varsel mangler data (endringsTekster), varselId=${minsideVarsel.varselId}, avsenderReferanseId=${minsideVarsel.avsenderReferanseId}")
                secureLog.error("$malNavn varsel mangler data (endringsTekster), varselId=${minsideVarsel.varselId}, avsenderReferanseId=${minsideVarsel.avsenderReferanseId}, fnr=${minsideVarsel.mottakerFnr}")
                throw IllegalStateException("$malNavn krever at data er satt med displayTekster for endringene")
            }
            val minsideTekst = mal.minsideTekst(endringsTekster)
            val smsTekst = mal.smsTekst(endringsTekster)
            val epostHtmlBody = mal.epostHtmlBody(endringsTekster)
            log.info("Genererte tekster for parametrisert varsel varselId=${minsideVarsel.varselId}")
            VarselTekster(
                minsideTekst = minsideTekst,
                smsTekst = smsTekst,
                epostHtmlBody = epostHtmlBody
            )
        }

        else -> {
            VarselTekster(
                minsideTekst = mal.minsideTekst(),
                smsTekst = mal.smsTekst(),
                epostHtmlBody = mal.epostHtmlBody()
            )
        }
    }
}

fun Producer<String, String>.sendBestilling(minsideVarsel: MinsideVarsel, mal: RekrutteringstreffMal) {
    val clusterName = System.getenv("NAIS_CLUSTER_NAME") ?: "local"
    val isProd = clusterName == "prod-gcp"

    val genererteTekster = genererTekster(minsideVarsel, mal)

    val varselJson = VarselActionBuilder.opprett {
        type = Varseltype.Beskjed
        varselId = minsideVarsel.varselId
        ident = minsideVarsel.mottakerFnr
        tekster += Tekst(
            default = true,
            tekst = genererteTekster.minsideTekst,
            spraakkode = "nb",
        )
        link = mal.lenkeurl(minsideVarsel.avsenderReferanseId, isProd)
        eksternVarsling {
            preferertKanal = EksternKanal.SMS
            epostVarslingstittel = mal.epostTittel()
            epostVarslingstekst = genererteTekster.epostHtmlBody
            smsVarslingstekst = genererteTekster.smsTekst
        }
        aktivFremTil = ZonedDateTime.now(ZoneId.of("Z")).plusWeeks(10)
        sensitivitet = Sensitivitet.Substantial
        produsent = minsideProdusent().let {
            Produsent(appnavn = it.appnavn, cluster = clusterName, namespace = it.namespace)
        }
    }

    val metadataFuture = send(ProducerRecord(BESTILLING_TOPIC, minsideVarsel.varselId, varselJson))

    // Important to wait for send to finish, as it's only then we know the Kafka-server
    // has acknowledged the record.
    metadataFuture.get()

    log.info("kafkameldig sendt. varselId/key: '{}' metadata: {}", minsideVarsel.varselId, metadataFuture.get())
}


sealed interface VarselOppdatering {
    val varselId: String
    val partitionOffset: String
}

data class StatusOppdatering(
    override val varselId: String,
    override val partitionOffset: String,
    val status: MinsideStatus,
) : VarselOppdatering

data class EksternVarselBestilt(
    override val varselId: String,
    override val partitionOffset: String,
) : VarselOppdatering

data class EksternVarselVenter(
    override val varselId: String,
    override val partitionOffset: String,
) : VarselOppdatering

data class EksternVarselKansellert(
    override val varselId: String,
    override val partitionOffset: String,
) : VarselOppdatering

data class EksternVarselFerdigstilt(
    override val varselId: String,
    override val partitionOffset: String,
) : VarselOppdatering

data class EksternVarselSendt(
    override val varselId: String,
    override val partitionOffset: String,
    val kanal: Kanal,
) : VarselOppdatering

data class EksternVarselFeilet(
    override val varselId: String,
    override val partitionOffset: String,
    val feilmelding: String,
) : VarselOppdatering

private val minsideObjectMapper = jacksonObjectMapper()

/**
 * Kastes når consumeren er lukket fordi en batch som feilet, ikke kunne spoles tilbake.
 * Consumeren kan ikke brukes igjen, så appen må restartes. Se `/internal/ready` og `/internal/alive`.
 */
class MinsideConsumerErLukket(feil: Exception) : RuntimeException(
    "Consumeren for Min side-hendelser er lukket fordi tilbakespolingen feilet. Appen må restartes.",
    feil,
)

/**
 * Henter neste batch med hendelser fra Min side og gir [body] hendelsene om varsler som
 * denne appen har bestilt. [denneAppen] er produsentverdiene appen bestiller varsler med.
 *
 * Hendelser med kjent produsent fra en annen app hoppes over før de tolkes, slik at de aldri kan
 * stoppe køen. Hvis en hendelse ikke kan leses som JSON, hvis produsenten er ukjent, hvis en
 * hendelse om denne appens varsler ikke kan tolkes, eller [body] feiler, spoles consumeren
 * tilbake til starten av batchen, og feilen kastes videre. Neste kall leverer da den samme batchen
 * på nytt. Køen står heller stille enn at en oppdatering for denne appens varsler går tapt.
 *
 * Offset committes bare når hele batchen er behandlet.
 */
fun Consumer<String, String>.pollOppdateringer(
    denneAppen: MinsideProdusent = minsideProdusent(),
    body: (List<VarselOppdatering>) -> Unit,
) {
    val records = poll(1.seconds.toJavaDuration())
    if (records.isEmpty) return

    try {
        val oppdateringer = records.mapNotNull { it.tilOppdateringForDenneAppen(denneAppen) }
        body(oppdateringer)
    } catch (e: Exception) {
        if (!spolTilbake(records, e)) throw MinsideConsumerErLukket(e)
        throw e
    }

    // Feiler commit, er behandlingen allerede fullført. Da spoler vi ikke tilbake, men lar Kafka
    // levere batchen på nytt fra siste committede offset. Det kan gi duplikater, men ikke tap.
    commitSync(records.nesteOffsets())
}

/** Hvor neste batch skal starte: siste offset + 1 i hver partisjon, også når siste melding ble hoppet over. */
private fun ConsumerRecords<String, String>.nesteOffsets(): Map<TopicPartition, OffsetAndMetadata> =
    partitions().associateWith { partisjon -> OffsetAndMetadata(records(partisjon).last().offset() + 1) }

/**
 * Flytter posisjonen tilbake til første melding i batchen, i partisjonene vi fortsatt har,
 * og returnerer om det lyktes. Feil herfra legges til [feil], så den opprinnelige feilen ikke går tapt.
 *
 * Lykkes ikke tilbakespolingen, står posisjonen etter batchen som feilet. Neste poll ville da
 * levert senere meldinger og committet forbi oppdateringene som ble rullet tilbake. Derfor lukkes
 * consumeren, slik at senere poll kaster og ingenting committes. Kalleren kaster
 * [MinsideConsumerErLukket], og appen svarer da 503 på `/internal/ready` og `/internal/alive`, slik at podden restartes
 * og en ny consumer fortsetter fra siste committede offset.
 *
 * Tilfellet er svært sjeldent: `seek` kaster bare for en lukket consumer, en partisjon som ikke er
 * tildelt (vi filtrerer på [Consumer.assignment]), negativ offset eller samtidig bruk fra flere tråder.
 */
private fun Consumer<String, String>.spolTilbake(records: ConsumerRecords<String, String>, feil: Exception): Boolean {
    var spoltTilbake = true
    try {
        val tildelte = assignment()
        records.partitions().filter { it in tildelte }.forEach { partisjon ->
            try {
                seek(partisjon, records.records(partisjon).first().offset())
            } catch (seekFeil: Exception) {
                feil.addSuppressed(seekFeil)
                spoltTilbake = false
            }
        }
    } catch (assignmentFeil: Exception) {
        feil.addSuppressed(assignmentFeil)
        spoltTilbake = false
    }

    if (!spoltTilbake) {
        log.error("Klarte ikke å spole tilbake consumeren for Min side-hendelser. Lukker den, så ingen senere batch committes forbi meldinger som ikke er behandlet.")
        try {
            close()
        } catch (lukkeFeil: Exception) {
            feil.addSuppressed(lukkeFeil)
        }
    }
    return spoltTilbake
}

/**
 * Tolker hendelsen hvis den gjelder et varsel denne appen har bestilt, og gir `null` hvis
 * varselet er fra en annen app. Kaster hvis meldingen ikke kan leses, hvis vi ikke kan avgjøre
 * hvilken app som produserte varselet, eller hvis varselet er denne appens og ikke kan tolkes.
 */
private fun ConsumerRecord<String, String>.tilOppdateringForDenneAppen(denneAppen: MinsideProdusent): VarselOppdatering? {
    val verdi = value() ?: return null
    val partitionOffset = "${partition()}:${offset()}"

    val hendelse = try {
        minsideObjectMapper.readTree(verdi)
    } catch (e: Exception) {
        throw IllegalStateException("Klarte ikke å lese JSON i hendelse fra Min side på $partitionOffset", e)
    }
    if (!hendelse.isObject) {
        throw IllegalStateException("Hendelse fra Min side på $partitionOffset er ikke et JSON-objekt")
    }

    return when (produsentAv(hendelse, denneAppen)) {
        VarselProdusent.ANNEN_APP -> null
        VarselProdusent.UKJENT -> throw IllegalStateException(
            "Kan ikke avgjøre hvilken app som produserte varselet i hendelse fra Min side på $partitionOffset: namespace eller appnavn mangler"
        )
        VarselProdusent.DENNE_APPEN -> try {
            minsideObjectMapper.treeToValue(hendelse, VarselOppdateringDto::class.java)
                .asDomain(partitionOffset)
        } catch (e: Exception) {
            throw IllegalStateException("Klarte ikke å tolke hendelse fra Min side på $partitionOffset", e)
        }
    }
}

/** Hvilken app som produserte varselet en hendelse fra Min side gjelder. */
private enum class VarselProdusent { DENNE_APPEN, ANNEN_APP, UKJENT }

/**
 * Varselet er fra en annen app hvis `namespace` eller `appnavn` har en annen verdi enn denne appens.
 * Det er denne appens bare hvis begge feltene har denne appens verdier. Mangler et felt (eller er
 * tomt/blankt), og det andre ikke skiller varselet fra denne appens, vet vi ikke hvilken app som
 * produserte det. Mellomrom foran og bak verdiene ignoreres, slik at de ikke gjør denne appens
 * varsel til en annen apps varsel som hoppes over.
 */
private fun produsentAv(hendelse: JsonNode, denneAppen: MinsideProdusent): VarselProdusent {
    val namespace = hendelse.tekstfelt("namespace")
    val appnavn = hendelse.tekstfelt("appnavn")

    return when {
        namespace != null && namespace != denneAppen.namespace -> VarselProdusent.ANNEN_APP
        appnavn != null && appnavn != denneAppen.appnavn -> VarselProdusent.ANNEN_APP
        namespace == null || appnavn == null -> VarselProdusent.UKJENT
        else -> VarselProdusent.DENNE_APPEN
    }
}

/** Tekstverdien i [navn] uten mellomrom foran og bak, eller `null` hvis feltet mangler, ikke er tekst eller er blankt. */
private fun JsonNode.tekstfelt(navn: String): String? =
    get(navn)?.takeIf { it.isString }?.asString()?.trim()?.takeIf { it.isNotEmpty() }

@JsonIgnoreProperties(ignoreUnknown = true)
private data class VarselOppdateringDto(
    @JsonProperty("@event_name")
    val eventName: String,
    val varselId: String,
    val status: String? = null,
    val kanal: String? = null,
    val feilmelding: String? = null,
) {
    fun asDomain(partitionOffset: String): VarselOppdatering {
        // En blank varselId matcher ingen av denne appens varsler, og oppdateringen ville gått tapt uten feil.
        check(varselId.isNotBlank()) { "Hendelse for denne appens varsel mangler varselId" }
        return tilDomene(partitionOffset)
    }

    private fun tilDomene(partitionOffset: String): VarselOppdatering = when (eventName) {
        "opprettet" -> StatusOppdatering(varselId, partitionOffset, MinsideStatus.OPPRETTET)
        "inaktivert" -> StatusOppdatering(varselId, partitionOffset, MinsideStatus.INAKTIVERT)
        "slettet" -> StatusOppdatering(varselId, partitionOffset, MinsideStatus.SLETTET)
        "eksternStatusOppdatert" -> when (status) {
            "bestilt" -> EksternVarselBestilt(varselId, partitionOffset)
            "sendt" -> EksternVarselSendt(varselId, partitionOffset, Kanal.valueOf(kanal!!))
            "feilet" -> EksternVarselFeilet(varselId, partitionOffset, feilmelding!!)
            "venter" -> EksternVarselVenter(varselId, partitionOffset)
            "kansellert" -> EksternVarselKansellert(varselId, partitionOffset)
            "ferdigstilt" -> EksternVarselFerdigstilt(varselId, partitionOffset)
            else -> {
                secureLog.error("Ukjent status: $status i eksternStatusOppdatert for varselId: $varselId")
                throw IllegalStateException("Ukjent status: $status i eksternStatusOppdatert")
            }
        }

        else -> throw IllegalStateException("Ukjent @event_type '$eventName'")
    }
}
