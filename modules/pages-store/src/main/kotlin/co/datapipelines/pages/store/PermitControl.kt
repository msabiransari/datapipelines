package co.datapipelines.pages.store

import java.net.URI
import java.nio.file.Path

/** The one deployment-owned control location. Every process that needs a permit reads it from the same closed inputs. */
internal object PermitControl {
    fun open(env: Map<String, String>): PermitControlStore {
        val endpoint = env["DP_PAGES_PERMIT_S3_ENDPOINT"]
        if (!endpoint.isNullOrBlank()) {
            return S3PermitControlStore(
                endpoint = URI(endpoint),
                bucket = env.required("DP_PAGES_PERMIT_S3_BUCKET"),
                prefix = env["DP_PAGES_PERMIT_S3_PREFIX"].orEmpty(),
                accessKey = env.required("DP_PAGES_PERMIT_S3_ACCESS_KEY"),
                secretKey = env.required("DP_PAGES_PERMIT_S3_SECRET_KEY"),
                region = env["DP_PAGES_PERMIT_S3_REGION"] ?: "us-east-1",
            )
        }
        return DirectoryPermitControlStore(Path.of(env.required("DP_PAGES_PERMIT_CONTROL_DIR")))
    }

    private fun Map<String, String>.required(name: String): String =
        this[name]?.takeIf { it.isNotBlank() } ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
}

/** The network name under which one physical source is reached, in the only spelling a reservation accepts. */
internal object SourceAlias {
    private val shape = Regex("[^\\s,A-Z]+:[1-9][0-9]{0,4}")

    fun of(
        host: String,
        port: Int,
    ): String = "${host.lowercase()}:$port"

    fun valid(alias: String): Boolean = shape.matches(alias)
}
