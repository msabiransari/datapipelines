package co.datapipelines.pages.store

import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.PhysicalTarget
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class SuccessorDispatchTest {
    @Test
    fun `only complete scoped login sets reach the physical operation`(
        @TempDir root: Path,
    ) {
        val profile = StoreProfile.decode(javaClass.getResourceAsStream("/profiles/directory.json")!!.use { it.readBytes() })
        val workspace = UUID.randomUUID()
        val binding = UUID.randomUUID()
        val target = PhysicalTarget(profile.targets.getValue("orders").database, "45")
        val participants = setOf(BindingTuple(profile.installation, workspace, binding, target))
        val migrate = arrayOf("migrate", "--binding", binding.toString(), "--migrator-secret-ref", "alter")
        val backup = arrayOf("backup", "--workspace", workspace.toString(), "--manifest", root.resolve("backup").toString())
        val grants =
            mapOf(
                "reader/read_orders" to "orders_ro",
                "writer/write_orders" to "orders_rw",
                "migrator/alter" to "ddl",
                "replication/meta_backup" to "core_copy",
                "replication/orders_backup" to "orders_copy",
            )
        grants.forEach { (file, user) ->
            Files.createDirectories(root.resolve(file).parent)
            Files.writeString(root.resolve(file), """{"username":"$user","password":"fixture"}""")
        }
        val effects = mutableListOf<Map<String, String>>()
        val mounts = MountedCredentials(root)
        val dispatcher = SuccessorDispatch(mounts) { _, inputs -> effects.add(inputs.mapValues { it.value.username }) }
        dispatcher.dispatch(migrate, profile, participants)
        dispatcher.dispatch(backup, profile, participants)
        val provision = migrate + arrayOf("--workspace", workspace.toString(), "--target", "orders")
        dispatcher.dispatch(provision, profile, emptySet())
        effects.last() shouldBe effects.first()
        effects.size shouldBe 3
        effects.first() shouldBe mapOf("reader" to "orders_ro", "writer" to "orders_rw", "migrator" to "ddl")
        effects[1] shouldBe mapOf("metadata" to "core_copy", "content/orders" to "orders_copy")
        Files.createDirectory(root.resolve("operator"))
        grants.keys.forEach { name ->
            val argv = if (name.startsWith("replication/")) backup else migrate
            val file = root.resolve(name)
            val misplaced = root.resolve("operator").resolve(file.fileName)
            val data = Files.readAllBytes(file)
            Files.delete(file)
            shouldThrow<java.io.IOException> { dispatcher.dispatch(argv, profile, participants) }
            Files.write(misplaced, data)
            shouldThrow<java.io.IOException> { dispatcher.dispatch(argv, profile, participants) }
            Files.move(misplaced, file)
            effects.size shouldBe 3
        }
        shouldThrow<IllegalStateException> { SuccessorDispatch(mounts).dispatch(provision, profile, emptySet()) }
        shouldThrow<IllegalStateException> { SuccessorDispatch(mounts).dispatch(backup, profile, participants) }
        Files.exists(root.resolve("backup")) shouldBe false
    }
}
