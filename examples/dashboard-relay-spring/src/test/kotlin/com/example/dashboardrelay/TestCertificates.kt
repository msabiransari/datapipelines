package com.example.dashboardrelay

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** A certificate and its key, as PEM files, for a stand-in's TLS listener. */
class CertificatePair(
    val cert: Path,
    val key: Path,
) {
    /** A server-side TLS context presenting this certificate. */
    fun serverContext(): SSLContext {
        val certificate = Files.newInputStream(cert).use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        val der = Base64.getMimeDecoder().decode(Files.readString(key).replace(Regex("-----[A-Z ]+-----"), ""))
        val privateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        store.setKeyEntry("stand-in", privateKey, PASSWORD, arrayOf(certificate))
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, PASSWORD) }
        return SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    }

    private companion object {
        val PASSWORD = CharArray(0)
    }
}

/**
 * Self-signed certificates made by `openssl` for the tests, under the build's temporary folder: one for 127.0.0.1 the
 * relay is told to trust, one for 127.0.0.1 it is not, and one it trusts but issued for another name. `openssl` is
 * required wherever the tests run: a missing one fails the test that needs it, never skips it.
 */
object TestCertificates {
    val dir: Path by lazy { Files.createTempDirectory("relay-tls") }

    val trusted: CertificatePair by lazy { make("trusted", "IP:127.0.0.1") }
    val untrusted: CertificatePair by lazy { make("untrusted", "IP:127.0.0.1") }
    val otherName: CertificatePair by lazy { make("other-name", "DNS:other.example") }

    /** Whether `openssl` runs here. */
    val opensslPresent: Boolean by lazy { runCatching { run(listOf("openssl", "version")) }.isSuccess }

    fun requireOpenssl() {
        check(opensslPresent) { "openssl is required for the TLS tests and was not found" }
    }

    private fun make(
        name: String,
        subjectAltName: String,
    ): CertificatePair {
        requireOpenssl()
        val key = dir.resolve("$name-key.pem")
        val cert = dir.resolve("$name-cert.pem")
        run(listOf("openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", key.toString()))
        run(
            listOf(
                "openssl", "req", "-new", "-x509", "-key", key.toString(), "-out", cert.toString(), "-days", "2",
                "-subj", "/CN=dashboard-relay-test-$name", "-addext", "subjectAltName=$subjectAltName",
                "-addext", "basicConstraints=critical,CA:TRUE",
            ),
        )
        return CertificatePair(cert, key)
    }

    private fun run(command: List<String>) {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "${command.first()} failed: $output" }
    }
}

/**
 * Whether the checking tool's rounds run here ([RelayCheckIntegrationTest]): one decision, tested row by row in
 * [RelayCheckPrerequisitesTest]. In a checkout of the Datapipelines repository the tool is beside this folder and both
 * rounds are required: a missing Node 18 or later, tool or `openssl` fails, never skips, whatever `CI` says. The one skip
 * is the explicit switch for a copy of this folder outside the repository (`-PrelayCheckStandalone=true`, README
 * "Tests"), and only where the tool is indeed absent; `openssl` is still required there, for the TLS tests.
 */
object RelayCheckPrerequisites {
    sealed interface Decision {
        data object Run : Decision

        data class Skip(
            val reason: String,
        ) : Decision

        data class Fail(
            val message: String,
        ) : Decision
    }

    const val STANDALONE_SKIP =
        "a copy of this folder outside the Datapipelines repository (relayCheckStandalone): the checking tool is not here, so its rounds are skipped"

    fun decide(
        standalone: Boolean,
        toolPresent: Boolean,
        nodeMajor: Int?,
        opensslPresent: Boolean,
    ): Decision {
        if (standalone && toolPresent) {
            return Decision.Fail("relayCheckStandalone is set, but the checking tool is here: in the repository both rounds are required")
        }
        val missing = mutableListOf<String>()
        if (!standalone && (nodeMajor == null || nodeMajor < MIN_NODE)) missing += "Node $MIN_NODE or later (found ${nodeMajor ?: "none"})"
        if (!standalone && !toolPresent) missing += "the checking tool (../dashboard-relay-check/check.mjs)"
        if (!opensslPresent) missing += "openssl"
        return when {
            missing.isNotEmpty() -> Decision.Fail("missing, and required by this folder's tests: ${missing.joinToString(", ")}")
            standalone -> Decision.Skip(STANDALONE_SKIP)
            else -> Decision.Run
        }
    }

    /** The switch, from the build: `-PrelayCheckStandalone=true`. Nothing in the repository sets it. */
    val standalone: Boolean get() = System.getProperty("relay.check.standalone") == "true"

    const val MIN_NODE = 18
}
