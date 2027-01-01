package co.datapipelines.pages.store

import java.nio.file.Path
import java.util.UUID

/** Command line contains opaque references, never login material. */
internal sealed interface StoreAction {
    data class Enroll(
        val installation: UUID,
    ) : StoreAction

    data class Hold(
        val workspace: UUID,
    ) : StoreAction

    data class RestoreWitness(
        val installation: UUID,
    ) : StoreAction

    data class Retire(
        val installation: UUID,
    ) : StoreAction

    /** P4 supplies the physical effect behind each of these commands. */
    sealed interface Successor : StoreAction

    data class Migrate(
        val binding: UUID,
        val migrator: String,
        val workspace: UUID? = null,
        val target: String? = null,
    ) : Successor

    data class Backup(
        val workspace: UUID,
        val manifest: Path,
        val previous: Path?,
    ) : Successor

    data class Evidence(
        val workspace: UUID,
        val manifest: Path,
        val bindings: List<UUID>,
    ) : Successor
}

/** A malformed command cannot cause a profile, deployment lock or credential lookup. */
internal object StoreArguments {
    private val reference = Regex("[a-zA-Z0-9_-]+")

    fun parse(argv: Array<String>): StoreAction {
        val verb = requireNotNull(argv.firstOrNull())
        val arguments = argv.drop(1)
        require(arguments.size % 2 == 0)
        val options =
            arguments.chunked(2).groupBy(
                { it.first() },
                { it.last().also { value -> require(value.isNotBlank() && !value.startsWith("--")) } },
            )
        return when (verb) {
            "enroll" -> StoreAction.Enroll(options.only("--installation"))
            "restore-witness" -> StoreAction.RestoreWitness(options.only("--installation"))
            "retire" -> StoreAction.Retire(options.only("--installation"))
            "hold" -> StoreAction.Hold(options.only("--workspace"))
            "backup" -> backup(options)
            "migrate" -> migrate(options)
            "recovery-evidence" -> evidence(options)
            else -> throw IllegalArgumentException("Unknown Pages operator command")
        }
    }

    private fun backup(values: Map<String, List<String>>): StoreAction.Backup {
        require(values.keys.minus("--previous") == setOf("--workspace", "--manifest"))
        val previous = if ("--previous" in values) Path.of(values.value("--previous")) else null
        return StoreAction.Backup(uuid(values.value("--workspace")), Path.of(values.value("--manifest")), previous)
    }

    private fun migrate(values: Map<String, List<String>>): StoreAction.Migrate {
        val base = setOf("--binding", "--migrator-secret-ref")
        val binding = uuid(values.value("--binding"))
        val migrator = values.value("--migrator-secret-ref")
        require(reference.matches(migrator))
        return when (values.keys) {
            base -> {
                StoreAction.Migrate(binding, migrator)
            }

            base + setOf("--workspace", "--target") -> {
                StoreAction.Migrate(binding, migrator, uuid(values.value("--workspace")), values.value("--target"))
            }

            else -> {
                throw IllegalArgumentException("Invalid content migration arguments")
            }
        }
    }

    private fun evidence(values: Map<String, List<String>>): StoreAction.Evidence {
        require(values.keys.minus("--binding") == setOf("--workspace", "--manifest"))
        // A repeated binding is well formed. The command itself refuses it as a contradiction of the witnessed history.
        val ids = values["--binding"].orEmpty().map(::uuid)
        return StoreAction.Evidence(uuid(values.value("--workspace")), Path.of(values.value("--manifest")), ids)
    }

    private fun Map<String, List<String>>.value(name: String): String = requireNotNull(this[name]?.singleOrNull())

    private fun Map<String, List<String>>.only(name: String): UUID {
        require(keys == setOf(name))
        return uuid(value(name))
    }

    private fun uuid(raw: String): UUID = UUID.fromString(raw).also { require(it.toString() == raw) }
}
