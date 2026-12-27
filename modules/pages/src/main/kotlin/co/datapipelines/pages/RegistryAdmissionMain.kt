package co.datapipelines.pages

import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.readRegistry
import java.nio.file.Path
import kotlin.system.exitProcess

/** Offline reader proof for a proposed serving image. No application context or database connection. */
object RegistryAdmissionMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val result = inspect(args)
        if (result != 0) exitProcess(result)
    }

    internal fun inspect(args: Array<String>): Int =
        try {
            val file = Path.of(args.single())
            RegistryCodec.decode(readRegistry(file))
            0
        } catch (_: Exception) {
            1
        }
}
