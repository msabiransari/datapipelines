package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlin.system.exitProcess

/** Installed operator boundary. Never forward arbitrary exception text, filesystem names or login details. */
object PagesStoreMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val status = execute(args, System.getenv(), System.out::println, System.err::println)
        if (status != 0) exitProcess(status)
    }

    internal fun execute(
        args: Array<String>,
        environment: Map<String, String>,
        output: (String) -> Unit,
        diagnostic: (String) -> Unit,
    ): Int {
        val action =
            try {
                StoreArguments.parse(args)
            } catch (_: IllegalArgumentException) {
                diagnostic("Usage: dp-pages-store <command> <options>")
                return USAGE
            }
        val reply =
            try {
                HostCustody.verify(environment)
                val profile = load(environment.getValue("DP_PAGES_STORE_PROFILE"))
                StoreOperator(profile, MountedCredentials(), environment).perform(action, args)
            } catch (refusal: StoreRefusal) {
                diagnostic(refusal.envelope())
                return REFUSED
            } catch (_: Exception) {
                diagnostic(StoreRefusal(StoreFailure.UNAVAILABLE).envelope())
                return REFUSED
            }
        output(reply)
        return 0
    }

    private fun load(input: String): StoreProfile {
        val path = Path.of(input)
        require(path.isAbsolute && path.toRealPath() == path && Files.isRegularFile(path, NOFOLLOW_LINKS))
        return Files.newInputStream(path, NOFOLLOW_LINKS).use { StoreProfile.decode(it.readNBytes(LIMIT + 1)) }
    }

    private const val REFUSED = 1
    private const val USAGE = 2
    private const val LIMIT = 1_048_576
}

internal enum class StoreFailure(
    val code: String,
) {
    UNAVAILABLE("page.unavailable"),
    INCOMPATIBLE("page.incompatible"),
    HOLD("page.recovery_hold"),
    REQUIRED("page.enrollment_required"),
    CONFLICT("page.conflict"),
}

internal class StoreRefusal(
    private val failure: StoreFailure,
    private val installation: UUID? = null,
) : IllegalStateException(failure.code) {
    init {
        require((failure == StoreFailure.CONFLICT) == (installation != null))
    }

    fun envelope(): String {
        val fields = mutableMapOf("code" to failure.code)
        if (installation != null) fields["installation_id"] = installation.toString()
        return WitnessCoordinates.encode(fields).decodeToString()
    }
}

/** Contradictory custody evidence requires reconciliation even when the backend is reachable. */
internal fun requireHistory(verified: Boolean) {
    if (!verified) throw StoreRefusal(StoreFailure.HOLD)
}
