package com.example.dashboardrelay

import org.junit.jupiter.api.Assumptions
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
 * relay is told to trust, one for 127.0.0.1 it is not, and one it trusts but issued for another name. In CI a missing
 * `openssl` fails the test (the job installs nothing else); in a copy of this folder elsewhere it skips.
 */
object TestCertificates {
    val dir: Path by lazy { Files.createTempDirectory("relay-tls") }

    val trusted: CertificatePair by lazy { make("trusted", "IP:127.0.0.1") }
    val untrusted: CertificatePair by lazy { make("untrusted", "IP:127.0.0.1") }
    val otherName: CertificatePair by lazy { make("other-name", "DNS:other.example") }

    fun requireOpenssl() {
        val present = runCatching { run(listOf("openssl", "version")) }.isSuccess
        if (!present && Prerequisites.required) error("openssl is required in CI for the TLS tests and was not found")
        Assumptions.assumeTrue(present, "openssl is not installed: the TLS tests are skipped outside CI")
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

/** The tests' prerequisites outside the JVM (openssl, Node and the checking tool): required in CI, optional elsewhere. */
object Prerequisites {
    val required: Boolean = System.getProperty("relay.check.required") == "true"
}
