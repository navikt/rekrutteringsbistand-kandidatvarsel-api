package no.nav.toi.kandidatvarsel

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class MinsideOppdateringsConsumerConfigTest {

    private val config = KafkaConfig(
        bootstrapServers = "localhost:9092",
        keystoreLocation = "/keystore",
        keystorePassword = "keystore-passord",
        truststoreLocation = "/truststore",
        truststorePassword = "truststore-passord",
    ).minsideOppdateringsConsumerConfig()

    @Test
    fun `starter fra eldste melding når en partisjon mangler committed offset`() {
        // Med Kafkas standardverdi "latest" hoppes meldinger som ikke er committet over etter
        // restart eller ny tildeling, hvis partisjonen ikke har committed offset for gruppen.
        assertThat(config).containsEntry("auto.offset.reset", "earliest")
    }

    @Test
    fun `committer offset selv`() {
        assertThat(config).containsEntry("enable.auto.commit", "false")
    }

    @Test
    fun `bruker samme consumergruppe som før`() {
        assertThat(config).containsEntry("group.id", "rekrutteringsbistand-kandidatvarsel-0")
    }
}
