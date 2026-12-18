package no.nav.toi.kandidatvarsel

import no.nav.toi.kandidatvarsel.minside.OPPDATERING_TOPIC
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer

class KafkaConfig(
    val bootstrapServers: String,
    val keystoreLocation: String,
    val keystorePassword: String,
    val truststoreLocation: String,
    val truststorePassword: String,
) {
    val asKafkaProperties: Map<String, String> get() = mapOf(
        "bootstrap.servers" to bootstrapServers,
        "security.protocol" to  "SSL",
        "ssl.keystore.type" to "PKCS12",
        "ssl.keystore.location" to keystoreLocation,
        "ssl.keystore.password" to keystorePassword,
        "ssl.truststore.type" to "JKS",
        "ssl.truststore.location" to truststoreLocation,
        "ssl.truststore.password" to truststorePassword,
    )

    companion object {
        fun nais() = KafkaConfig(
            bootstrapServers = System.getenv("KAFKA_BROKERS"),
            keystoreLocation = System.getenv("KAFKA_KEYSTORE_PATH"),
            keystorePassword = System.getenv("KAFKA_CREDSTORE_PASSWORD"),
            truststoreLocation = System.getenv("KAFKA_TRUSTSTORE_PATH"),
            truststorePassword = System.getenv("KAFKA_CREDSTORE_PASSWORD"),
        )
    }
}

fun KafkaConfig.minsideOppdateringsConsumer(): KafkaConsumer<String, String> =
    KafkaConsumer(minsideOppdateringsConsumerConfig(), StringDeserializer(), StringDeserializer()).apply {
        subscribe(listOf(OPPDATERING_TOPIC))
    }

internal fun KafkaConfig.minsideOppdateringsConsumerConfig(): Map<String, String> =
    this.asKafkaProperties + mapOf(
        "group.id" to "rekrutteringsbistand-kandidatvarsel-0",
        "enable.auto.commit" to "false",
        // Kafkas standard er "latest". Mangler en partisjon committed offset (ny gruppe, utløpt offset
        // eller ny partisjon), ville meldinger som ikke er behandlet, blitt hoppet over etter restart.
        // Vi leser heller på nytt og godtar duplikater enn å miste oppdateringer.
        "auto.offset.reset" to "earliest",
    )

fun KafkaConfig.minsideBestillingsProducer(): KafkaProducer<String, String> {
    val config = this.asKafkaProperties
    return KafkaProducer(config, StringSerializer(), StringSerializer())
}
