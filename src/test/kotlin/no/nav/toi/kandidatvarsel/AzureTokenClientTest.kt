package no.nav.toi.kandidatvarsel

import com.github.tomakehurst.wiremock.client.WireMock.*
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo
import com.github.tomakehurst.wiremock.junit5.WireMockTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import tools.jackson.core.JacksonException
import java.net.ServerSocket
import java.net.URLDecoder

@WireMockTest
class AzureTokenClientTest {

    private fun klient(tokenEndpoint: String) = AzureTokenClient(
        tokenEndpoint = tokenEndpoint,
        clientId = "klient-id",
        clientSecret = "hemmelig&=+ø",
        scope = "api://dev-gcp.toi.stilling/.default",
    )

    private fun stubToken(token: String = "token-1", expiresIn: Long = 3600, status: Int = 200) = stubFor(
        post(urlEqualTo("/token")).willReturn(
            aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody("""{"token_type":"Bearer","access_token":"$token","expires_in":$expiresIn,"ext_expires_in":$expiresIn}""")
        )
    )

    @Test
    fun `henter token med client credentials som form-parametre`(wm: WireMockRuntimeInfo) {
        stubToken()

        val token = klient("${wm.httpBaseUrl}/token").authToken()

        assertThat(token).isEqualTo("token-1")
        verify(
            postRequestedFor(urlEqualTo("/token"))
                .withHeader("Content-Type", containing("application/x-www-form-urlencoded"))
        )
        val body = wm.wireMock.find(postRequestedFor(urlEqualTo("/token"))).single().bodyAsString
        assertThat(formParametre(body)).isEqualTo(
            mapOf(
                "client_id" to "klient-id",
                "client_secret" to "hemmelig&=+ø",
                "grant_type" to "client_credentials",
                "scope" to "api://dev-gcp.toi.stilling/.default",
            )
        )
    }

    @Test
    fun `gjenbruker token til det nesten er utløpt`(wm: WireMockRuntimeInfo) {
        stubToken()
        val klient = klient("${wm.httpBaseUrl}/token")

        klient.authToken()
        klient.authToken()

        verify(1, postRequestedFor(urlEqualTo("/token")))
    }

    @Test
    fun `henter nytt token når det gamle er utløpt`(wm: WireMockRuntimeInfo) {
        stubToken(expiresIn = 10)
        val klient = klient("${wm.httpBaseUrl}/token")

        klient.authToken()
        klient.authToken()

        verify(2, postRequestedFor(urlEqualTo("/token")))
    }

    @Test
    fun `kaster RuntimeException når token-endepunktet svarer med feil`(wm: WireMockRuntimeInfo) {
        stubToken(status = 500)

        assertThatThrownBy { klient("${wm.httpBaseUrl}/token").authToken() }
            .isInstanceOf(RuntimeException::class.java)
            .hasMessageStartingWith("Failed to get token")
    }

    @Test
    fun `kaster RuntimeException og beholder interrupt-flagget når tråden avbrytes`(wm: WireMockRuntimeInfo) {
        stubFor(post(urlEqualTo("/token")).willReturn(aResponse().withFixedDelay(2000)))

        val (resultat, fortsattAvbrutt) = kjørAvbrutt { klient("${wm.httpBaseUrl}/token").authToken() }

        assertThat(fortsattAvbrutt).isTrue
        assertThat(resultat.exceptionOrNull())
            .isInstanceOf(RuntimeException::class.java)
            .hasMessageStartingWith("Failed to get token")
    }

    @Test
    fun `kaster RuntimeException når token-endepunktet ikke svarer`() {
        assertThatThrownBy { klient("http://localhost:${ledigPort()}/token").authToken() }
            .isInstanceOf(RuntimeException::class.java)
            .hasMessageStartingWith("Failed to get token")
    }

    // Tester for token-svar som avviker fra det normale.
    // Låser oppførselen ved deserialisering med Jackson 3 (manglende eller null expires_in avvises bevisst).

    private fun stubTokenBody(body: String) = stubFor(
        post(urlEqualTo("/token")).willReturn(
            aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(body)
        )
    )

    private fun assertUgyldigTokenSvar(wm: WireMockRuntimeInfo, body: String) {
        stubTokenBody(body)
        assertThatThrownBy { klient("${wm.httpBaseUrl}/token").authToken() }
            .isExactlyInstanceOf(RuntimeException::class.java)
            .hasMessage("Failed to get token: ugyldig svar fra token-endepunktet")
            .hasCauseInstanceOf(JacksonException::class.java)
    }

    @Test
    fun `avviser svar uten access_token`(wm: WireMockRuntimeInfo) =
        assertUgyldigTokenSvar(wm, """{"expires_in":3600}""")

    @Test
    fun `avviser svar med access_token null`(wm: WireMockRuntimeInfo) =
        assertUgyldigTokenSvar(wm, """{"access_token":null,"expires_in":3600}""")

    @Test
    fun `avviser svar uten expires_in`(wm: WireMockRuntimeInfo) =
        assertUgyldigTokenSvar(wm, """{"access_token":"token-1"}""")

    @Test
    fun `avviser svar som ikke er gyldig JSON`(wm: WireMockRuntimeInfo) =
        assertUgyldigTokenSvar(wm, """{"access_token":"token-1",""")

    @Test
    fun `returnerer tomt access_token uendret`(wm: WireMockRuntimeInfo) {
        stubTokenBody("""{"access_token":"","expires_in":3600}""")
        assertThat(klient("${wm.httpBaseUrl}/token").authToken()).isEmpty()
    }

    @Test
    fun `godtar expires_in som tall i en streng`(wm: WireMockRuntimeInfo) {
        stubTokenBody("""{"access_token":"token-1","expires_in":"3600"}""")
        val klient = klient("${wm.httpBaseUrl}/token")

        assertThat(klient.authToken()).isEqualTo("token-1")
        klient.authToken()

        verify(1, postRequestedFor(urlEqualTo("/token")))
    }

    @Test
    fun `henter nytt token ved hvert kall når expires_in er 0`(wm: WireMockRuntimeInfo) {
        stubTokenBody("""{"access_token":"token-1","expires_in":0}""")
        val klient = klient("${wm.httpBaseUrl}/token")

        klient.authToken()
        klient.authToken()

        verify(2, postRequestedFor(urlEqualTo("/token")))
    }

    @Test
    fun `henter nytt token ved hvert kall når expires_in er negativ`(wm: WireMockRuntimeInfo) {
        stubTokenBody("""{"access_token":"token-1","expires_in":-5}""")
        val klient = klient("${wm.httpBaseUrl}/token")

        klient.authToken()
        klient.authToken()

        verify(2, postRequestedFor(urlEqualTo("/token")))
    }

    @Test
    fun `avviser svar med expires_in null`(wm: WireMockRuntimeInfo) =
        assertUgyldigTokenSvar(wm, """{"access_token":"token-1","expires_in":null}""")

    @Test
    fun `lekker ikke token i feilmeldinger når svaret er ugyldig`(wm: WireMockRuntimeInfo) {
        stubTokenBody("""{"access_token":"HEMMELIG123","expires_in":{}}""")

        val feil = runCatching { klient("${wm.httpBaseUrl}/token").authToken() }.exceptionOrNull()

        assertThat(feil)
            .isExactlyInstanceOf(RuntimeException::class.java)
            .hasMessage("Failed to get token: ugyldig svar fra token-endepunktet")
            .hasCauseInstanceOf(JacksonException::class.java)
        generateSequence(feil) { it.cause }.forEach {
            assertThat(it.message.orEmpty()).doesNotContain("HEMMELIG123")
            assertThat(it.toString()).doesNotContain("HEMMELIG123")
        }
    }
}

internal fun formParametre(body: String): Map<String, String> =
    body.split("&").associate {
        val (k, v) = it.split("=", limit = 2)
        URLDecoder.decode(k, Charsets.UTF_8) to URLDecoder.decode(v, Charsets.UTF_8)
    }

internal fun ledigPort(): Int = ServerSocket(0).use { it.localPort }

/** Kjører [block] på en avbrutt tråd og returnerer om interrupt-flagget fortsatt var satt etterpå. */
internal fun <T> kjørAvbrutt(block: () -> T): Pair<Result<T>, Boolean> {
    Thread.currentThread().interrupt()
    val resultat = runCatching(block)
    return resultat to Thread.interrupted()
}
