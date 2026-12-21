package no.nav.toi.kandidatvarsel.minside

import com.github.navikt.tbd_libs.rapids_and_rivers_api.OutgoingMessage
import com.github.navikt.tbd_libs.rapids_and_rivers_api.RapidsConnection
import no.nav.toi.kandidatvarsel.StillingClient
import no.nav.toi.kandidatvarsel.noClassLogger
import no.nav.toi.kandidatvarsel.transaction
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.producer.Producer
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.*
import javax.sql.DataSource

private val objectMapper = jacksonObjectMapper()
private val log = noClassLogger()

/** Finn neste varsel som er klar for bestilling, og bestill det hos minside.
 *
 * Returner false om det ikke var noe å gjøre. */
fun bestillVarsel(
    dataSource: DataSource,
    stillingClient: StillingClient,
    kafkaProducer: Producer<String, String>,
): Boolean = dataSource.transaction { tx ->
    val minsideVarsel = MinsideVarsel.finnOgLåsUsendtVarsel(tx) ?: return@transaction false

    when (val mal = minsideVarsel.mal) {
        is StillingMal -> {
            val stilling = stillingClient.getStilling(UUID.fromString(minsideVarsel.avsenderReferanseId))
                ?: throw IllegalStateException("Kunne ikke hente stilling med id ${minsideVarsel.avsenderReferanseId}")
            kafkaProducer.sendBestilling(minsideVarsel, mal, stilling.title, stilling.businessName)
        }

        is RekrutteringstreffMal -> {
            kafkaProducer.sendBestilling(minsideVarsel, mal)
        }
    }

    val oppdatertVarsel = minsideVarsel.markerBestilt()
    oppdatertVarsel.save(tx)
    return@transaction true
}

/** Les siste oppdateringer fra minside. */
fun sjekkVarselOppdateringer(
    dataSource: DataSource,
    kafkaConsumer: Consumer<String, String>,
    rapidsConnection: RapidsConnection
) {

    kafkaConsumer.pollOppdateringer { oppdateringer ->
        if (oppdateringer.isEmpty()) return@pollOppdateringer

        loggVarsler(oppdateringer)

        dataSource.transaction { tx ->
            val varsler = MinsideVarsel.finnFraVarselIder(tx, oppdateringer.map { it.varselId })
                .associateBy { it.varselId }
                .toMutableMap()

            oppdateringer.forEach { oppdatering ->
                val varsel = varsler[oppdatering.varselId]
                if (varsel == null) {
                    log.warn("Fant ikke varsel ${oppdatering.varselId} for hendelse fra Min side på ${oppdatering.partitionOffset}. Oppdateringen ignoreres.")
                } else {

                    val oppdatertVarsel = varsel.oppdaterFra(oppdatering)
                    oppdatertVarsel.save(tx)
                    varsler[oppdatering.varselId] = oppdatertVarsel
                    log.info("Lagret oppdatering for varsel ${oppdatering.varselId}, status: ${oppdatertVarsel.eksternStatus}, partitionOffset: ${oppdatering.partitionOffset}")

                    if (oppdatertVarsel.mal.brukerRapid() && oppdatertVarsel.skalPubliseresPåRapid()) {
                        log.info("Publiserer varsel ${oppdatering.varselId} på rapid, status: ${oppdatertVarsel.eksternStatus}, partitionOffset: ${oppdatering.partitionOffset}")
                        publiserPåRapid(oppdatertVarsel, rapidsConnection)
                    }
                }
            }
        }
    }
}

private fun loggVarsler(oppdateringer: List<VarselOppdatering>) {
    // Bruker log level debug istedenfor info, for at ikke andre loggmeldinger skal drukne i mengden.
    // Det ble logget 777.000 ganger i løpet av 24 timer, og det er for mye.
    if (log.isDebugEnabled) {
        // Logg alle varselId-er med deres ekstern status i samme loggmelding
        val oppdateringerInfo = oppdateringer.joinToString("; ") { oppdatering ->
            val status = when (oppdatering) {
                is StatusOppdatering -> oppdatering.status.name
                is EksternVarselBestilt -> "bestilt"
                is EksternVarselSendt -> "sendt"
                is EksternVarselFerdigstilt -> "ferdigstilt"
                is EksternVarselFeilet -> "feilet"
                is EksternVarselVenter -> "venter"
                is EksternVarselKansellert -> "kansellert"
            }
            "${oppdatering.varselId}($status,${oppdatering.partitionOffset})"
        }

        log.debug("Behandler ${oppdateringer.size} oppdateringer: $oppdateringerInfo")
    }
}

private fun publiserPåRapid(varsel: MinsideVarsel, rapidsConnection: RapidsConnection) {

    val responseDto = varsel.toResponse()
    val opprettetZoned = responseDto.opprettet.atZone(java.time.ZoneId.of("Europe/Oslo"))
    val packet = mapOf<String, Any?>(
        "@event_name" to "minsideVarselSvar",
        "varselId" to responseDto.id,
        "avsenderReferanseId" to responseDto.stillingId,
        "fnr" to responseDto.mottakerFnr,
        "eksternStatus" to varsel.eksternStatus?.name,
        "minsideStatus" to responseDto.minsideStatus,
        "opprettet" to opprettetZoned.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        "avsenderNavident" to responseDto.avsenderNavident,
        "eksternFeilmelding" to responseDto.eksternFeilmelding,
        "eksternKanal" to responseDto.eksternKanal,
        "mal" to varsel.mal.name,
        "type" to varsel.mal.varselType.name
    ) + if (varsel.flettedata != null) mapOf("flettedata" to varsel.flettedata) else emptyMap()

    // KafkaRapid.publish kaster ikke når Kafka ikke tar imot meldingen, men returnerer feilen og kaller
    // stop() på hele rapiden (som gjør at /internal/alive feiler og podden restartes). Vi sjekker derfor
    // resultatet og kaster selv, slik at databasetransaksjonen rulles tilbake og minside-offset ikke
    // committes før podden restartes og batchen prøves på nytt.
    val (_, feilet) = rapidsConnection.publish(
        listOf(OutgoingMessage(objectMapper.writeValueAsString(packet), responseDto.mottakerFnr))
    )
    feilet.firstOrNull()?.let {
        throw IllegalStateException("Klarte ikke å publisere minsideVarselSvar for varsel ${varsel.varselId} på rapid", it.error)
    }

}
