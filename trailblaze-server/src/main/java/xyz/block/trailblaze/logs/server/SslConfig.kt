package xyz.block.trailblaze.logs.server

import io.ktor.network.tls.certificates.buildKeyStore
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.connector
import io.ktor.server.engine.sslConnector
import java.io.File
import java.util.UUID

object SslConfig {
  fun ApplicationEngine.Configuration.configureForSelfSignedSsl(
    requestedHttpPort: Int,
    requestedHttpsPort: Int,
    /** [LendingPort]: loopback only, and the daemon's routing serves it nothing but `/leases`. */
    lendingPort: Int? = null,
    // Retained for callers compiled against the file-backed connector.
    @Suppress("UNUSED_PARAMETER") keyStoreDir: File = File("."),
  ) {
    // Always configure the HTTP connector first so the server starts even if SSL setup fails.
    connector {
      host = "::"
      port = requestedHttpPort
    }
    if (lendingPort != null) {
      connector {
        host = "127.0.0.1"
        port = lendingPort
      }
    }

    try {
      // Netty reads this store directly. Each start gets a fresh key without a file to protect.
      val keyPassword = UUID.randomUUID().toString()
      val keyStore = buildKeyStore {
        certificate("sampleAlias") {
          password = keyPassword
          domains = listOf("127.0.0.1", "0.0.0.0", "localhost")
        }
      }

      // We use SSL so Android devices don't need to allowlist the server as a trusted host.
      sslConnector(
        keyStore = keyStore,
        keyAlias = "sampleAlias",
        keyStorePassword = { keyPassword.toCharArray() },
        privateKeyPassword = { keyPassword.toCharArray() },
      ) {
        port = requestedHttpsPort
      }
    } catch (e: Exception) {
      System.err.println("[SslConfig] HTTPS setup failed (HTTP still available): ${e.message}")
    }
  }
}
