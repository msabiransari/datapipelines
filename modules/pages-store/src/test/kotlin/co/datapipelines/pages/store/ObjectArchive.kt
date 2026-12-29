package co.datapipelines.pages.store

import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory

/** One real object store behind TLS for every archive and permit test. Its certificate is trusted only where a test says so. */
internal object ObjectArchive {
    /** The digest that `SharedE2e.MINIO_IMAGE` pins and `scripts/verify-image-pins.sh` checks. */
    private const val IMAGE = "cgr.dev/chainguard/minio@sha256:bd014394a80898e68c149f2311fdf8d5a2c2f3bb2c33b9327ae6d02b4b065ae1"
    private const val PORT = 9000
    private const val TRUST_PASSWORD = "changeit"
    private const val KEY_READABLE = 0b110_100_100
    const val ACCESS_KEY = "archive-access"
    const val SECRET_KEY = "archive-secret-key"

    private val tls: Path by lazy { Files.createTempDirectory("dp-object-archive-").also(::certificate) }

    private val container: GenericContainer<*> by lazy {
        GenericContainer(DockerImageName.parse(IMAGE))
            .withEnv("MINIO_ROOT_USER", ACCESS_KEY)
            .withEnv("MINIO_ROOT_PASSWORD", SECRET_KEY)
            .withCopyToContainer(Transferable.of(Files.readAllBytes(tls.resolve("public.crt")), KEY_READABLE), "/certs/public.crt")
            .withCopyToContainer(Transferable.of(Files.readAllBytes(tls.resolve("private.key")), KEY_READABLE), "/certs/private.key")
            .withCommand("server", "--certs-dir", "/certs", "/data")
            .withExposedPorts(PORT)
            .waitingFor(
                Wait
                    .forHttp("/minio/health/ready")
                    .forPort(PORT)
                    .usingTls()
                    .allowInsecure(),
            ).also { it.start() }
    }

    val endpoint: URI by lazy { URI("https://127.0.0.1:${container.getMappedPort(PORT)}") }

    private val trustStore: KeyStore by lazy {
        val certificate = Files.newInputStream(tls.resolve("public.crt")).use(CertificateFactory.getInstance("X.509")::generateCertificate)
        KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("object-archive", certificate)
        }
    }

    val trustManagers: Array<TrustManager> by lazy {
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trustStore) }.trustManagers
    }

    /** JVM options that make a separate process trust this store's certificate. */
    fun trustOptions(directory: Path): String {
        val file = directory.resolve("object-archive.p12")
        Files.newOutputStream(file).use { trustStore.store(it, TRUST_PASSWORD.toCharArray()) }
        return "-Djavax.net.ssl.trustStore=$file -Djavax.net.ssl.trustStorePassword=$TRUST_PASSWORD"
    }

    fun bucket(
        name: String,
        versioned: Boolean = true,
    ): String {
        client().use { s3 ->
            s3.createBucket { it.bucket(name) }
            if (versioned) {
                s3.putBucketVersioning { request ->
                    request.bucket(name).versioningConfiguration { it.status(BucketVersioningStatus.ENABLED) }
                }
            }
        }
        return name
    }

    fun client(): S3Client =
        S3Client
            .builder()
            .endpointOverride(endpoint)
            .region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .httpClient(UrlConnectionHttpClient.builder().tlsTrustManagersProvider { trustManagers }.build())
            .build()

    fun archive(
        bucket: String,
        prefix: String,
    ) = S3ArchiveStore(endpoint, bucket, prefix, ACCESS_KEY, SECRET_KEY, trustManagersProvider = { trustManagers })

    private fun certificate(directory: Path) {
        val command =
            listOf("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-subj", "/CN=127.0.0.1") +
                listOf("-addext", "subjectAltName=IP:127.0.0.1", "-keyout", "private.key", "-out", "public.crt")
        val process = ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0) { "openssl failed: $output" }
    }
}
