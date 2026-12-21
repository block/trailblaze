package xyz.block.trailblaze.logs.server

import io.ktor.server.engine.EngineSSLConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import xyz.block.trailblaze.logs.server.SslConfig.configureForSelfSignedSsl
import java.net.Proxy
import java.net.URI
import java.security.KeyStore
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SslConfigTest {
  @get:Rule val dir = TemporaryFolder()

  @Test
  fun `restarting one HTTPS server rotates only its certificate without writing a keystore`() {
    withServer { other ->
      val original = other()
      val first = withServer { request ->
        request().also { assertNotEquals(original.publicKey, it.publicKey) }
      }
      withServer { restarted ->
        assertNotEquals(first.publicKey, restarted().publicKey)
        assertEquals(original, other())
      }
    }
    assertTrue(dir.root.listFiles()!!.isEmpty())
  }

  private fun <T> withServer(block: (() -> Certificate) -> T): T {
    val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    val server = embeddedServer(Netty, configure = {
      configureForSelfSignedSsl(0, 0, keyStoreDir = dir.root)
      val ssl = connectors.filterIsInstance<EngineSSLConnectorBuilder>().single()
      assertNull(ssl.keyStorePath)
      // Only expose the test's HTTPS listener on loopback. Trust just this server's certificate.
      connectors.retainAll(listOf(ssl))
      ssl.host = "localhost"
      trust.setCertificateEntry("server", ssl.keyStore.getCertificate(ssl.keyAlias))
    }) {
      routing { get("/") { call.respondText("ready") } }
    }
    try {
      server.start(wait = false)
      val port = runBlocking { server.engine.resolvedConnectors().single().port }
      val managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
      managers.init(trust)
      return block {
        val url = URI("https://localhost:$port/").toURL()
        val connection = url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
          connection.connectTimeout = 5_000
          connection.readTimeout = 5_000
          connection.sslSocketFactory = SSLContext.getInstance("TLS").apply {
            init(null, managers.trustManagers, null)
          }.socketFactory
          assertEquals(200, connection.responseCode)
          val certificate = connection.serverCertificates.first()
          assertEquals("ready", connection.inputStream.bufferedReader().use { it.readText() })
          certificate
        } finally {
          connection.disconnect()
        }
      }
    } finally {
      server.stop(0, 1_000)
    }
  }
}
