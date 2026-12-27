package co.datapipelines.pages.store

import co.datapipelines.pages.PagesCapabilities
import java.io.DataInputStream
import java.io.InputStream
import kotlin.system.exitProcess

/** Private host preflight. Each resolved image contributes a length-prefixed packaged resource. */
object FleetAdmissionMain {
    @JvmStatic
    fun main(args: Array<String>) {
        runCatching {
            require(args.isEmpty())
            verify(System.getenv(), System.`in`)
        }.onFailure { failure ->
            if (failure is Error) throw failure
            exitProcess(1)
        }
    }

    internal fun verify(
        environment: Map<String, String>,
        source: InputStream,
    ) {
        val proposed = EnrollmentFleet.read(environment)
        val input = DataInputStream(source)
        val count = input.readInt()
        require(count in 1..MAX_IMAGES)
        val fleet =
            List(count) {
                val length = input.readInt()
                require(length in 1..MAX_INVENTORY)
                val bytes = ByteArray(length)
                input.readFully(bytes)
                PagesCapabilities.decode(bytes)
            }
        require(input.read() == -1)
        EnrollmentFleet.verifyIntersection(proposed, fleet)
    }

    private const val MAX_IMAGES = 32
    private const val MAX_INVENTORY = 1_048_576
}
