package co.datapipelines.pages.store

import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Runs the shipped `deploy/pages/confirm-migration` against one profile and one host custody lock. */
internal class ConfirmationScript(
    private val profile: Path,
    private val lockFile: Path,
) {
    fun start(vararg args: String): Process {
        val script = MatrixMetadataDb.repoRoot.toPath().resolve("deploy/pages/confirm-migration")
        val builder = ProcessBuilder(listOf("sh", "-c", "exec \"\$0\" \"\$@\"", script.toString()) + args)
        builder.environment().keys.retainAll(setOf("PATH", "HOME"))
        builder.environment()["DP_PAGES_STORE_PROFILE"] = profile.toString()
        builder.environment()["DP_PAGES_CUSTODY_LOCK_FILE"] = lockFile.toString()
        return builder.start()
    }

    /** Runs to completion with [input] as the operator's whole typed reply. */
    fun run(
        vararg args: String,
        input: String = "",
    ): CliResult {
        val process = start(*args)
        process.outputStream.use { it.write(input.toByteArray()) }
        return finish(process, "")
    }

    /** Approves the pending proposal the way a custodian does: read the prompt, then type its operation id. */
    fun approve(): CliResult {
        val process = start()
        val shown = prompt(process)
        val operation = Regex("operation_id: \"([0-9a-f-]{36})\"").find(shown)
        reply(process, operation?.groupValues?.get(1).orEmpty())
        return finish(process, shown)
    }

    fun prompt(process: Process): String = readUntil(process.errorStream, PROMPT)

    fun reply(
        process: Process,
        line: String,
    ) = process.outputStream.use { it.write("$line\n".toByteArray()) }

    fun finish(
        process: Process,
        shown: String,
    ): CliResult {
        try {
            check(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "confirm-migration timed out" }
            val out = process.inputStream.readAllBytes().decodeToString()
            return CliResult(process.exitValue(), out, shown + process.errorStream.readAllBytes().decodeToString())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    /** True when another process can take the exclusive custody lock at once. */
    fun lockIsFree(): Boolean = flock("true").waitFor() == 0

    /** Holds the exclusive custody lock in another process while [action] runs. */
    fun <T> whileHeld(action: () -> T): T {
        val holder = flock("sh", "-c", "echo held; exec cat")
        try {
            check(holder.inputStream.bufferedReader().readLine() == "held")
            return action()
        } finally {
            holder.outputStream.close()
            holder.waitFor()
        }
    }

    private fun flock(vararg command: String): Process =
        ProcessBuilder(listOf("sh", "-c", "exec flock -xn \"\$0\" \"\$@\"", lockFile.toString()) + command).start()

    private fun readUntil(
        stream: InputStream,
        marker: String,
    ): String {
        val text = StringBuilder()
        while (!text.endsWith(marker)) {
            val next = stream.read()
            if (next < 0) break
            text.append(next.toChar())
        }
        return text.toString()
    }

    private companion object {
        const val PROMPT = "to approve this migration: "
        const val TIMEOUT_SECONDS = 30L
    }
}

/** One active registry holding a single reservation, its consent files, and the shipped approval script. */
internal class ConsentFixture(
    root: Path,
) {
    val installation: UUID = UUID.randomUUID()
    val tuple =
        BindingTuple(
            installation,
            UUID.randomUUID(),
            UUID.randomUUID(),
            PhysicalTarget(WitnessLocation.Postgres("db.invalid", 5432, "content", "cs"), "7001"),
        )
    val registry: Path = root.toRealPath().resolve("enrollment.json")
    val custody = MigrationCustody(registry)
    val distributed = mutableListOf<RegistryPin>()
    val script: ConfirmationScript

    init {
        val witness = WitnessLocation.Directory(registry.resolveSibling("wit"))
        val enrolling = EnrollmentRecord(1L, installation, EnrollmentPhase.ENROLLING, false, witness, emptyMap(), emptyList())
        val active = EnrollmentRecord(2L, installation, EnrollmentPhase.ACTIVE, false, witness, emptyMap(), emptyList())
        val first = RegistryCustodian(registry).first(enrolling)
        val second = RegistryCustodian(registry).update(first) { active }
        RegistryCustodian(registry).update(second) { MigrationCustody.addReservation(active, tuple, SettlementPackage.ORDINARY) }
        val profile = registry.resolveSibling("profile.json")
        Files.write(profile, WitnessCoordinates.encode(mapOf("enrollment_file" to registry.toString())))
        val locks = Files.createDirectory(registry.resolveSibling("lock"))
        Files.setPosixFilePermissions(locks, PosixFilePermissions.fromString("rwx------"))
        script = ConfirmationScript(profile, locks.resolve("enrollment.lock"))
    }

    val record: EnrollmentRecord get() = RegistryCodec.decode(Files.readAllBytes(registry))
    val pin: RegistryPin get() = RegistryReader.pin(record)

    fun authority(): MigrationAuthority {
        val current = record
        val at = RegistryReader.pin(current)
        return MigrationAuthority(
            pin = at,
            selections = current.bindings,
            legacy = false,
            successor = { MigrationCustody.updateSelection(current, tuple, flipped(current)) },
            publish = { MigrationCustody.publishConfirmedSelection(registry, at, it) },
            distribute = { distributed += it },
        )
    }

    fun settle(desired: SettlementPackage): RegistryPin = custody.settle(authority(), tuple, desired)

    /** Publishes the selection change directly, as a landed or a superseding custodian operation would. */
    fun publishFlip(): RegistryPin {
        val current = record
        return MigrationCustody.publishConfirmedSelection(
            registry,
            RegistryReader.pin(current),
            MigrationCustody.updateSelection(current, tuple, flipped(current)),
        )
    }

    fun proposal(): Map<String, Any?> = WitnessCoordinates.document(Files.readAllBytes(custody.proposalFile))

    private fun flipped(current: EnrollmentRecord) =
        if (current.bindings[tuple] == SettlementPackage.V1) SettlementPackage.ORDINARY else SettlementPackage.V1
}
