package co.datapipelines.pages.store

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class OperatorInputsTest {
    private val installation = UUID.randomUUID()
    private val workspace = UUID.randomUUID()
    private val binding = UUID.randomUUID()

    @Test
    fun `the operator commands bind exactly one canonical identifier with its own scope`() {
        val subject = arrayOf("--installation", installation.toString())
        StoreArguments.parse(arrayOf("enroll", *subject)) shouldBe StoreAction.Enroll(installation)
        StoreArguments.parse(arrayOf("restore-witness", *subject)) shouldBe StoreAction.RestoreWitness(installation)
        StoreArguments.parse(arrayOf("retire", *subject)) shouldBe StoreAction.Retire(installation)
        StoreArguments.parse(arrayOf("hold", "--workspace", workspace.toString())) shouldBe StoreAction.Hold(workspace)
        val invalid =
            listOf(
                emptyArray(),
                arrayOf("enroll"),
                arrayOf("enroll", "--installation", "1-1-1-1-1"),
                arrayOf("hold", *subject),
                arrayOf("release", *subject),
                arrayOf("restore-witness", *subject, *subject),
                arrayOf("retire", *subject, "--reason"),
                arrayOf("enroll", *subject, "--force", "true"),
            )
        invalid.forEach { argv -> shouldThrow<IllegalArgumentException> { StoreArguments.parse(argv) } }
    }

    @Test
    fun `requested bindings cover the interval only when each of them is named once and none is missing`() {
        val other = UUID.randomUUID()
        val derived = setOf(binding, other)
        coversExactly(emptyList(), derived) shouldBe true
        coversExactly(listOf(other, binding), derived) shouldBe true
        coversExactly(emptyList(), emptySet()) shouldBe true
        val refused =
            listOf(listOf(binding), listOf(binding, binding), listOf(binding, other, other), listOf(binding, other, UUID.randomUUID()))
        refused.forEach { coversExactly(it, derived) shouldBe false }
        coversExactly(listOf(binding), emptySet()) shouldBe false
    }

    @Test
    fun `recognize both provisioning modes and the separate physical capture verbs`() {
        val upgrade = arrayOf("migrate", "--binding", binding.toString(), "--migrator-secret-ref", "migration_1")
        val scope = arrayOf("--workspace", workspace.toString())
        val manifest = arrayOf("--manifest", "evidence.json")
        val backup = arrayOf("backup", *scope, *manifest)
        val evidence = arrayOf("recovery-evidence", *scope, "--binding", binding.toString(), *manifest)
        val update = StoreAction.Migrate(binding, "migration_1")
        StoreArguments.parse(upgrade) shouldBe update
        StoreArguments.parse(arrayOf(*upgrade, *scope, "--target", "catalog")) shouldBe
            update.copy(workspace = workspace, target = "catalog")
        StoreArguments.parse(backup) shouldBe StoreAction.Backup(workspace, Path.of("evidence.json"), null)
        StoreArguments.parse(arrayOf(*backup, "--previous", "prior")) shouldBe
            StoreAction.Backup(workspace, Path.of("evidence.json"), Path.of("prior"))
        StoreArguments.parse(evidence) shouldBe StoreAction.Evidence(workspace, Path.of("evidence.json"), listOf(binding))
        shouldThrow<IllegalArgumentException> { StoreArguments.parse(arrayOf(*upgrade, *scope)) }
        shouldThrow<IllegalArgumentException> { StoreArguments.parse(arrayOf(*upgrade, "--target", "catalog")) }
        shouldThrow<IllegalArgumentException> { StoreArguments.parse(arrayOf(*backup, "--previous", "a", "--previous", "b")) }
        StoreArguments.parse(arrayOf(*evidence, "--binding", binding.toString())) shouldBe
            StoreAction.Evidence(workspace, Path.of("evidence.json"), listOf(binding, binding))
        shouldThrow<IllegalArgumentException> { StoreArguments.parse(upgrade.copyOf().also { it[it.lastIndex] = "../key" }) }
    }

    @Test
    fun `enrollment cannot consume operator or writer credentials by name or alias`(
        @TempDir home: Path,
    ) {
        val writer = Files.createDirectory(home.resolve("writer"))
        val enrollment = Files.createDirectory(home.resolve("metadata-reader"))
        val probe = Files.writeString(writer.resolve("probe"), """{"username":"db_writer","password":"synthetic"}""")
        val mounts = MountedCredentials(home)
        val role = CredentialPurpose.ENROLLMENT_READER
        shouldThrow<IOException> { mounts.login(role, "probe") { _, _ -> error("Unexpected login") } }
        Files.createSymbolicLink(enrollment.resolve("alias"), probe)
        shouldThrow<IllegalArgumentException> { mounts.login(role, "alias") { _, _ -> error("Unexpected alias") } }
        shouldThrow<IllegalArgumentException> { mounts.login(role, "../writer/probe") { _, _ -> error("Traversal") } }
        val reader = Files.writeString(enrollment.resolve("probe"), """{"username":"db_read","password":"test-read"}""")
        mounts.login(role, "probe") { name, _ -> name } shouldBe "db_read"
        mounts.login(CredentialPurpose.WRITER, "probe") { name, _ -> name } shouldBe "db_writer"
        Files.writeString(reader, """{"username":"db_read","password":"synthetic","password":"different"}""")
        val invalid = shouldThrow<IllegalArgumentException> { mounts.login(role, "probe") { _, _ -> error("Duplicate secret") } }
        invalid.toString().contains("synthetic") shouldBe false
    }
}
