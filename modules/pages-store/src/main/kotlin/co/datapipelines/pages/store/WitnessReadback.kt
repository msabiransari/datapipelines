package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessHead
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.system.exitProcess

/** A separate protected classpath entry, never a maintenance subcommand or a readiness decision. */
object WitnessReadback {
    @JvmStatic
    fun main(args: Array<String>) {
        val status =
            report(
                System.getenv("DP_PAGES_STORE_PROFILE"),
                args.singleOrNull(),
                MountedCredentials(),
                System.out::println,
                System.err::println,
            )
        if (status != 0) exitProcess(status)
    }

    internal fun report(
        profile: String?,
        pin: String?,
        mounts: MountedCredentials,
        success: (String) -> Unit,
        failure: (String) -> Unit,
    ): Int {
        val status = invoke(profile, pin, mounts, success)
        if (status != 0) failure("""{"code":"page.unavailable"}""")
        return status
    }

    internal fun invoke(
        profilePath: String?,
        pinPath: String?,
        mounts: MountedCredentials,
        emit: (String) -> Unit,
    ): Int {
        val head =
            runCatching {
                val profile = StoreProfile.decode(protectedFile(profilePath))
                val pins = WitnessCoordinates.document(protectedFile(pinPath))
                checkNotNull(DeploymentWitness.connect(profile, pins, mounts).read()).head
            }.getOrElse { cause ->
                if (cause is Error) throw cause
                return 1
            }
        emit(project(head))
        return 0
    }

    private fun protectedFile(input: String?): ByteArray {
        val file = Path.of(requireNotNull(input))
        require(file.isAbsolute && file.toRealPath() == file && Files.isRegularFile(file, NOFOLLOW_LINKS))
        return Files.newInputStream(file, NOFOLLOW_LINKS).use {
            it.readNBytes(LIMIT + 1).also { value -> require(value.size in 1..LIMIT) }
        }
    }

    private fun project(head: WitnessHead): String =
        WitnessCoordinates
            .encode(
                mapOf(
                    "installation_id" to head.identity.installation.toString(),
                    "witness_id" to head.identity.witness.toString(),
                    "fence" to head.fence,
                    "sequence" to head.sequence,
                    "digest" to head.digest,
                ),
            ).decodeToString()

    private const val LIMIT = 1_048_576
}
