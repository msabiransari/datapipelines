package co.datapipelines.pages.store

import co.datapipelines.pages.witness.DirectoryTransitionWriter
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlin.system.exitProcess

/** Host service installed from the operator distribution, separate from the short-lived custody commands. */
object DirectoryWriter {
    @JvmStatic
    fun main(args: Array<String>) {
        runCatching {
            require(args.size == 2)
            val file = Path.of(args.first())
            require(file.isAbsolute && file.toRealPath() == file && Files.isRegularFile(file, NOFOLLOW_LINKS))
            val input = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(LIMIT + 1) }
            require(input.size in 1..LIMIT)
            val expected = WitnessCoordinates.document(input)
            val coordinate = requireNotNull(expected["witness_target"] as? Map<*, *>)
            val location = requireNotNull(WitnessCoordinates.location(coordinate) as? WitnessLocation.Directory)
            val identity = WitnessIdentity(expected.id("installation_id"), expected.id("witness_id"))
            check(expected.keys == FIELDS)
            val operator = Files.getOwner(Path.of("/proc/self").toRealPath())
            check(operator == Files.getOwner(location.path) && operator.name != args.last())
            val head = DirectoryWitness(location.path, identity).verifyPrefix()
            check(expected["digest"] == head.digest && expected["sequence"] == head.sequence && expected["fence"] == head.fence)
            DirectoryTransitionWriter(location, identity, args.last()).use { writer ->
                while (!Thread.currentThread().isInterrupted) writer.serveOne()
            }
        }.onFailure { problem ->
            if (problem is Error) throw problem
            System.err.println("""{"code":"page.unavailable"}""")
            exitProcess(1)
        }
    }

    private fun Map<String, Any?>.id(name: String): UUID =
        UUID.fromString(requireNotNull(this[name] as? String)).also { require(it.toString() == this[name]) }

    private const val LIMIT = 65_536
    private val FIELDS = setOf("installation_id", "witness_id", "witness_target", "sequence", "digest", "fence")
}
