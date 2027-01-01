package co.datapipelines.pages.store

import co.datapipelines.pages.witness.SettlementPackage.ORDINARY
import co.datapipelines.pages.witness.SettlementPackage.V1
import co.datapipelines.pages.witness.WitnessCoordinates
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/** Custodian consent: the closed proposal, the two-phase shipped prompt, and recovery of every interruption. */
class MigrationConsentTest {
    @TempDir
    lateinit var temp: Path

    private val fx by lazy { ConsentFixture(temp) }

    @Test
    fun `an exact retry keeps its operation id and the approved change is consumed once`() {
        val before = Files.readAllBytes(fx.registry)
        refused("page.conflict") { fx.settle(V1) }
        val first = Files.readAllBytes(fx.custody.proposalFile)
        refused("page.conflict") { fx.settle(V1) }
        Files.readAllBytes(fx.custody.proposalFile) shouldBe first
        Files.readAllBytes(fx.registry) shouldBe before
        mode(fx.custody.proposalFile) shouldBe "rw-------"
        fx.proposal().keys shouldBe setOf("operation_id", "tuple", "expected_generation", "prior", "proposed", "replacement")

        val approved = fx.script.approve()
        approved.exitCode shouldBe 0
        Files.readAllBytes(fx.custody.confirmFile) shouldBe first
        mode(fx.custody.confirmFile) shouldBe "rw-------"
        fx.settle(V1).generation shouldBe 4L
        fx.record.bindings[fx.tuple] shouldBe V1
        fx.distributed shouldBe listOf(fx.pin)
        noConsentFiles()
        fx.settle(V1) shouldBe fx.pin
    }

    @Test
    fun `the prompt shows every member and holds no custody lock while it waits`() {
        refused("page.conflict") { fx.settle(V1) }
        val process = fx.script.start()
        val shown = fx.script.prompt(process)
        listOf("operation_id: ", "tuple: ", "expected_generation: 3", "prior: null", "proposed: 1", "replacement: ")
            .forEach { shown shouldContain it }
        shown shouldContain fx.tuple.bindingId.toString()
        fx.script.lockIsFree() shouldBe true
        Files.exists(fx.custody.confirmFile) shouldBe false
        fx.script.reply(process, fx.proposal()["operation_id"] as String)
        fx.script.finish(process, shown).exitCode shouldBe 0
        Files.exists(fx.custody.confirmFile) shouldBe true
    }

    @Test
    fun `a superseded proposal or an advanced registry refuses the open prompt`() {
        refused("page.conflict") { fx.settle(V1) }
        val superseded = fx.script.start()
        val shown = fx.script.prompt(superseded)
        val operation = fx.proposal()["operation_id"] as String
        Files.delete(fx.custody.proposalFile)
        refused("page.conflict") { fx.settle(V1) }
        fx.proposal()["operation_id"] shouldNotBe operation
        fx.script.reply(superseded, operation)
        refusedPrompt(fx.script.finish(superseded, shown))

        val advanced = fx.script.start()
        val again = fx.script.prompt(advanced)
        fx.publishFlip()
        fx.script.reply(advanced, fx.proposal()["operation_id"] as String)
        refusedPrompt(fx.script.finish(advanced, again))
    }

    @Test
    fun `an accepted operation or a held lock refuses the reply`() {
        refused("page.conflict") { fx.settle(V1) }
        val held = fx.script.start()
        val shown = fx.script.prompt(held)
        val operation = fx.proposal()["operation_id"] as String
        fx.script.whileHeld {
            fx.script.reply(held, operation)
            refusedPrompt(fx.script.finish(held, shown), "page.unavailable")
        }
        val accepted = fx.script.start()
        val again = fx.script.prompt(accepted)
        Files.copy(fx.custody.proposalFile, fx.custody.acceptedFile)
        fx.script.reply(accepted, operation)
        refusedPrompt(fx.script.finish(accepted, again))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "\n", "6f1f2c1e-6a53-4c0b-9b57-0d6b9f0a1c11\n"])
    fun `end of input or another operation id writes nothing`(input: String) {
        refused("page.conflict") { fx.settle(V1) }
        refusedPrompt(fx.script.run(input = input))
        refusedPrompt(fx.script.run(input = fx.proposal()["operation_id"] as String))
    }

    @Test
    fun `only no argument or a withdrawal is accepted`() {
        refused("page.conflict") { fx.settle(V1) }
        val operation = fx.proposal()["operation_id"] as String
        listOf(
            arrayOf("--confirm", operation),
            arrayOf(operation),
            arrayOf("--withdraw"),
            arrayOf("--yes"),
            arrayOf("--withdraw", operation, "--force"),
        ).forEach { args -> refusedPrompt(fx.script.run(*args, input = "$operation\n"), "page.unavailable") }
    }

    @Test
    fun `an unsafe proposal refuses before the prompt`() {
        refused("page.conflict") { fx.settle(V1) }
        val operation = fx.proposal()["operation_id"] as String + "\n"
        val proposal = fx.custody.proposalFile
        Files.setPosixFilePermissions(proposal, PosixFilePermissions.fromString("rw-r--r--"))
        refusedPrompt(fx.script.run(input = operation))
        refused("page.conflict") { fx.settle(V1) }

        Files.setPosixFilePermissions(proposal, PosixFilePermissions.fromString("rw-------"))
        val elsewhere = Files.move(proposal, proposal.resolveSibling("elsewhere"))
        Files.createSymbolicLink(proposal, elsewhere)
        refusedPrompt(fx.script.run(input = operation))
        refused("page.conflict") { fx.settle(V1) }
        Files.isSymbolicLink(proposal) shouldBe true

        Files.delete(proposal)
        Files.createLink(proposal, elsewhere)
        refusedPrompt(fx.script.run(input = operation))
        Files.delete(elsewhere)
        val swapped = fx.script.start()
        val shown = fx.script.prompt(swapped)
        Files.move(proposal, elsewhere)
        Files.createSymbolicLink(proposal, elsewhere)
        fx.script.reply(swapped, operation.trim())
        refusedPrompt(fx.script.finish(swapped, shown))
    }

    @Test
    fun `a withdrawal removes only a matching approval that was not consumed`() {
        refused("page.conflict") { fx.settle(V1) }
        val operation = fx.proposal()["operation_id"] as String
        fx.script.approve().exitCode shouldBe 0
        fx.script.run("--withdraw", UUID.randomUUID().toString()).exitCode shouldBe 1
        fx.script.whileHeld { fx.script.run("--withdraw", operation) }.stderr shouldBe "{\"code\":\"page.unavailable\"}\n"
        Files.copy(fx.custody.proposalFile, fx.custody.acceptedFile)
        fx.script.run("--withdraw", operation).exitCode shouldBe 1
        Files.exists(fx.custody.confirmFile) shouldBe true
        Files.delete(fx.custody.acceptedFile)
        fx.script.run("--withdraw", operation).exitCode shouldBe 0
        noConsentFiles()
        fx.script.run("--withdraw", operation).exitCode shouldBe 1
        refused("page.conflict") { fx.settle(V1) }
        fx.pin.generation shouldBe 3L
    }

    @Test
    fun `a forged or stale confirmation publishes nothing`() {
        refused("page.conflict") { fx.settle(V1) }
        val proposal = Files.readAllBytes(fx.custody.proposalFile).decodeToString()
        val operation = fx.proposal()["operation_id"] as String
        writeSidecar(fx.custody.confirmFile, proposal.replace(operation, UUID.randomUUID().toString()))
        refused("page.conflict") { fx.settle(V1) }
        writeSidecar(fx.custody.confirmFile, proposal.replace("\"proposed\":1", "\"proposed\":null"))
        refused("page.conflict") { fx.settle(V1) }
        writeSidecar(fx.custody.confirmFile, proposal)
        refused("page.conflict") { fx.settle(ORDINARY) }
        Files.setPosixFilePermissions(fx.custody.confirmFile, PosixFilePermissions.fromString("rw-r--r--"))
        refused("page.conflict") { fx.settle(V1) }
        fx.pin.generation shouldBe 3L
        Files.exists(fx.custody.acceptedFile) shouldBe false
    }

    @Test
    fun `an interruption before or after publication completes the accepted operation`() {
        refused("page.conflict") { fx.settle(V1) }
        Files.move(fx.custody.proposalFile, fx.custody.acceptedFile)
        fx.custody.recovers(fx.tuple.bindingId) shouldBe true
        fx.custody.recovers(UUID.randomUUID()) shouldBe false
        fx.settle(V1).generation shouldBe 4L
        noConsentFiles()

        refused("page.conflict") { fx.settle(ORDINARY) }
        Files.copy(fx.custody.proposalFile, fx.custody.acceptedFile)
        val landed = fx.publishFlip()
        fx.settle(ORDINARY) shouldBe landed
        fx.distributed.last() shouldBe landed
        noConsentFiles()
    }

    @Test
    fun `a superseded acceptance needs a new approval and a damaged one stays held`() {
        refused("page.conflict") { fx.settle(V1) }
        val stale = Files.readAllBytes(fx.custody.proposalFile)
        fx.publishFlip()
        fx.publishFlip()
        writeSidecar(fx.custody.acceptedFile, stale.decodeToString())
        refused("page.conflict") { fx.settle(V1) }
        Files.readAllBytes(fx.custody.supersededFile) shouldBe stale
        Files.exists(fx.custody.acceptedFile) shouldBe false
        fx.proposal()["expected_generation"] shouldBe 5L
        fx.pin.generation shouldBe 5L

        writeSidecar(fx.custody.acceptedFile, "{}")
        refused("page.recovery_hold") { fx.settle(V1) }
    }

    @Test
    fun `an accepted operation blocks a different change`() {
        refused("page.conflict") { fx.settle(V1) }
        Files.move(fx.custody.proposalFile, fx.custody.acceptedFile)
        fx.settle(ORDINARY) shouldBe fx.pin
        val other = fx.tuple.copy(bindingId = UUID.randomUUID())
        refused("page.conflict") {
            val authority = fx.authority()
            fx.custody.settle(
                MigrationAuthority(
                    authority.pin,
                    authority.selections + (other to ORDINARY),
                    false,
                    authority.successor,
                    authority.publish,
                ) {},
                other,
                V1,
            )
        }
        fx.pin.generation shouldBe 3L
    }

    private fun refused(
        code: String,
        action: () -> Any?,
    ) {
        shouldThrow<StoreRefusal> { action() }.envelope() shouldBe "{\"code\":\"$code\"}"
    }

    private fun refusedPrompt(
        result: CliResult,
        code: String = "page.conflict",
    ) {
        result.exitCode shouldBe 1
        result.stdout shouldBe ""
        result.stderr
            .lines()
            .dropLast(1)
            .last()
            .takeLast(code.length + 11) shouldBe "{\"code\":\"$code\"}"
        Files.exists(fx.custody.confirmFile) shouldBe false
        Files
            .list(fx.registry.parent)
            .use { files -> files.filter { it.fileName.toString().startsWith(".confirm-") }.count() } shouldBe 0L
    }

    private fun noConsentFiles() {
        with(fx.custody) { listOf(proposalFile, confirmFile, acceptedFile) }.forEach { Files.exists(it) shouldBe false }
    }

    private fun mode(file: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(file))

    private fun writeSidecar(
        file: Path,
        content: String,
    ) {
        val pending = Files.createTempFile(file.parent, "sidecar", null)
        Files.write(pending, WitnessCoordinates.encode(WitnessCoordinates.document(content.toByteArray())))
        Files.move(pending, file, REPLACE_EXISTING)
    }
}
