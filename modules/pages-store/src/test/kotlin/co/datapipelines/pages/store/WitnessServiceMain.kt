package co.datapipelines.pages.store

import co.datapipelines.pages.witness.DirectoryRuntime
import co.datapipelines.pages.witness.DirectoryTransitionWriter
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import java.nio.file.Path
import java.util.UUID

/** What runs inside [WitnessServiceHost]: the host witness service itself, or one read by whichever account started it. */
internal object WitnessServiceMain {
    const val READY = "witness service listens"
    private const val WITNESS = 3

    @JvmStatic
    fun main(args: Array<String>) {
        val (command, root, installation) = args
        val witness = args[WITNESS]
        val location = WitnessLocation.Directory(Path.of(root))
        val identity = WitnessIdentity(UUID.fromString(installation), UUID.fromString(witness))
        if (command == "read") return println(DirectoryRuntime(location, identity).reconciliationPort().readCutover().sequence)
        val servingUser = args.last()
        DirectoryTransitionWriter(location, identity, servingUser).use { writer ->
            println(READY)
            while (true) writer.serveOne()
        }
    }
}
