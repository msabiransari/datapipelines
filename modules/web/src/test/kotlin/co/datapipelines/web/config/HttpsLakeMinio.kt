package co.datapipelines.web.config

import co.datapipelines.lake.LakeProperties
import co.datapipelines.lake.delivery.LakeStagingStorage
import org.springframework.mock.env.MockEnvironment
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * #1265 (A9, the original brief's Security item): ONE MinIO per test JVM serving HTTPS with a throwaway CA, for the
 * append writer's real local HTTPS write. The CA and the server certificate (SAN `127.0.0.1`) are made by `openssl` in a
 * private temporary directory; the root user and password are random for this JVM and nothing prints them.
 *
 * [storage] is PRODUCTION's storage initializer ([LakeAppendConfiguration.lakeStorageSetup] and
 * [LakeAppendConfiguration.lakeStagingStorage] over a `https://127.0.0.1:<port>` endpoint: `USE_SSL true`, the one
 * secret `dp_lake`) followed by one test-only statement, `SET ca_cert_file` to a CA bundle FILE — the host's system bundle
 * with the throwaway CA appended — which the writer database reads from the local file system. TLS verification stays
 * on: without the bundle the same write is refused ([plainStorage]). The host's own trust store is never modified.
 *
 * The image is the module trees' one MinIO pin (`LakeMinio`, `LakeConnectivityIntegrationTest`, `SharedE2e`); move
 * them together. Named without the `Test` suffix so `verifyTestsExecuted` counts only real test classes.
 */
internal object HttpsLakeMinio {
    private const val IMAGE = "cgr.dev/chainguard/minio@sha256:bd014394a80898e68c149f2311fdf8d5a2c2f3bb2c33b9327ae6d02b4b065ae1"
    private const val PORT = 9000
    private const val REGION = "us-east-1"
    private const val READABLE_0644 = 0x1a4 // the container's minio user reads the copied files
    private const val SYSTEM_BUNDLE = "/etc/ssl/certs/ca-certificates.crt"
    private val random = SecureRandom()

    val user: String = "lake" + HexFormat.of().formatHex(ByteArray(8).also(random::nextBytes))
    private val password: String = HexFormat.of().formatHex(ByteArray(24).also(random::nextBytes))

    /** The throwaway TLS material; deleted when the JVM exits. */
    private val certs: Path by lazy { generate(Files.createTempDirectory("dp1265-tls-")) }

    /** The CA bundle file DuckDB reads: the system bundle (when the host has one) plus the throwaway CA. */
    val caBundle: Path by lazy {
        val system =
            Path
                .of(SYSTEM_BUNDLE)
                .takeIf(Files::isReadable)
                ?.let(Files::readString)
                .orEmpty()
        certs.resolve("bundle.crt").also { Files.writeString(it, system + "\n" + Files.readString(certs.resolve("ca.crt"))) }
    }

    private val container: GenericContainer<*> by lazy {
        GenericContainer(DockerImageName.parse(IMAGE))
            .withEnv("MINIO_ROOT_USER", user)
            .withEnv("MINIO_ROOT_PASSWORD", password)
            .withCopyToContainer(Transferable.of(Files.readAllBytes(certs.resolve("server.crt")), READABLE_0644), "/certs/public.crt")
            .withCopyToContainer(Transferable.of(Files.readAllBytes(certs.resolve("server.key")), READABLE_0644), "/certs/private.key")
            .withCommand("server", "/data", "--certs-dir", "/certs")
            .withExposedPorts(PORT)
            .waitingFor(Wait.forHttps("/minio/health/ready").forPort(PORT).allowInsecure())
            .also { it.start() }
    }

    val endpoint: String get() = "https://127.0.0.1:${container.getMappedPort(PORT)}"

    /** The secret a suite asserts never leaks into a message or a log line. */
    val secret: String get() = password

    /** Creates [bucket] (a signed `PUT`), verifying the server against the throwaway CA. */
    fun createBucket(bucket: String) {
        val response = signed("PUT", "/$bucket")
        check(response.statusCode() == 200) { "bucket creation answered ${response.statusCode()}" }
    }

    fun properties(bucket: String): LakeProperties =
        LakeProperties(
            enabled = true,
            storage =
                LakeProperties.Storage(
                    bucket = bucket,
                    region = REGION,
                    endpoint = endpoint,
                    pathStyle = true,
                    accessKey = user,
                    secretKey = password,
                ),
        )

    /** Production's storage initializer for [bucket], without the CA bundle: the system trust store only. */
    fun plainStorage(bucket: String): LakeStagingStorage {
        val configuration = LakeAppendConfiguration()
        return configuration.lakeStagingStorage(configuration.lakeStorageSetup(properties(bucket), MockEnvironment()))
    }

    /** [plainStorage], then the writer database is pointed at [caBundle] (class KDoc). */
    fun storage(bucket: String): LakeStagingStorage {
        val production = plainStorage(bucket)
        val bundle = caBundle.toString().replace("'", "''")
        return LakeStagingStorage { connection, deadline, statements ->
            production.configure(connection, deadline, statements)
            connection.createStatement().use { it.execute("SET ca_cert_file = '$bundle'") }
        }
    }

    private fun signed(
        method: String,
        path: String,
    ): HttpResponse<String> {
        val now = ZonedDateTime.now(ZoneOffset.UTC)
        val stamp = now.format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"))
        val day = stamp.substring(0, 8)
        val host = endpoint.removePrefix("https://")
        val emptyHash = hex(MessageDigest.getInstance("SHA-256").digest(ByteArray(0)))
        val canonical =
            "$method\n$path\n\nhost:$host\nx-amz-content-sha256:$emptyHash\nx-amz-date:$stamp\n\n" +
                "host;x-amz-content-sha256;x-amz-date\n$emptyHash"
        val scope = "$day/$REGION/s3/aws4_request"
        val toSign = "AWS4-HMAC-SHA256\n$stamp\n$scope\n${hex(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()))}"
        var key = "AWS4$password".toByteArray()
        listOf(day, REGION, "s3", "aws4_request").forEach { key = hmac(key, it) }
        val signature = hex(hmac(key, toSign))
        val request =
            HttpRequest
                .newBuilder(URI.create(endpoint + path))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("x-amz-content-sha256", emptyHash)
                .header("x-amz-date", stamp)
                .header(
                    "Authorization",
                    "AWS4-HMAC-SHA256 Credential=$user/$scope, SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature=$signature",
                ).build()
        return HttpClient
            .newBuilder()
            .sslContext(trustingCa())
            .build()
            .use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
    }

    private fun trustingCa(): SSLContext {
        val ca = Files.newInputStream(certs.resolve("ca.crt")).use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        store.setCertificateEntry("dp1265-ca", ca)
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    }

    private fun hmac(
        key: ByteArray,
        data: String,
    ): ByteArray = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data.toByteArray())

    private fun hex(bytes: ByteArray): String = HexFormat.of().formatHex(bytes)

    private fun generate(dir: Path): Path {
        Files.writeString(
            dir.resolve("server.ext"),
            "subjectAltName=IP:127.0.0.1,DNS:localhost\nbasicConstraints=CA:FALSE\n" +
                "keyUsage=digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\n",
        )
        openssl(
            dir,
            "req",
            "-x509",
            "-newkey",
            "rsa:2048",
            "-nodes",
            "-keyout",
            "ca.key",
            "-out",
            "ca.crt",
            "-days",
            "2",
            "-subj",
            "/CN=dp1265-throwaway-ca",
            "-addext",
            "basicConstraints=critical,CA:TRUE",
            "-addext",
            "keyUsage=critical,keyCertSign,cRLSign",
        )
        openssl(dir, "req", "-newkey", "rsa:2048", "-nodes", "-keyout", "server.key", "-out", "server.csr", "-subj", "/CN=127.0.0.1")
        openssl(
            dir,
            "x509",
            "-req",
            "-in",
            "server.csr",
            "-CA",
            "ca.crt",
            "-CAkey",
            "ca.key",
            "-CAcreateserial",
            "-out",
            "server.crt",
            "-days",
            "2",
            "-extfile",
            "server.ext",
        )
        Runtime.getRuntime().addShutdownHook(Thread { dir.toFile().deleteRecursively() })
        return dir
    }

    private fun openssl(
        dir: Path,
        vararg args: String,
    ) {
        val process =
            ProcessBuilder(listOf("openssl") + args)
                .directory(dir.toFile())
                .redirectErrorStream(true)
                .start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { "openssl ${args.first()} failed: $output" }
    }
}
