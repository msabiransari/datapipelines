package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.readText

/**
 * #1349 A2 (original line 255): every production caller of the datasource definition and grant writers is a row of the
 * Pages platform-root map below, with its Pages status. A new caller (a new direct repository or registry write, a new
 * bulk grant) or a removed one turns this red naming the file and the writer calls it makes, so no root reaches a
 * writer without a decision about its Pages reservation.
 *
 * The scan reads every main Kotlin source that names one of the writer types and records the writer calls it makes. It
 * is a file-level map: a file already in the map that gains another call to the same writer is not seen.
 */
class PagesPlatformRootInventoryTest {
    @Test
    fun `every caller of a datasource definition or grant writer is a row of the Pages platform-root map`() {
        val observed = discover(repoRoot())
        (observed.keys - ROOTS.keys).sorted().map { "UNMAPPED $it: ${observed[it]}" } +
            (ROOTS.keys - observed.keys).sorted().map { "STALE $it: no writer call found" } +
            observed.keys
                .intersect(ROOTS.keys)
                .filter { observed[it] != ROOTS.getValue(it).calls }
                .sorted()
                .map { "CHANGED $it: ${observed[it]} (map: ${ROOTS.getValue(it).calls})" } shouldBe emptyList()
    }

    @Test
    fun `the scan is not vacuous`() {
        val observed = discover(repoRoot())
        (observed.size >= ROOTS.size) shouldBe true
        observed["modules/web/src/main/kotlin/co/datapipelines/web/config/PoolReaperSchedulingConfiguration.kt"] shouldBe
            setOf("regrant")
    }

    private data class Root(
        val calls: Set<String>,
        val pages: String,
    )

    private companion object {
        const val FENCED = "reserved through DatasourceGrantFence / WorkspaceLifecycleFence"

        /** The outermost definition write reserves its owner and every grantee as one operation (#1349 A2). */
        const val DEFINITION = "reserved through DatasourceWriteGuarding.definition (owner and all grantees, one operation)"

        /** The writer itself, its guard or the fence adapter: not a command root. */
        const val WRITER = "writer or fence internals"

        /** Verified-empty affected set: a new workspace is a nonmember (original line 259). */
        const val EMPTY_SET = "verified empty set: new workspace, zero reservations"

        val ROOTS: Map<String, Root> =
            mapOf(
                "modules/application/src/main/kotlin/co/datapipelines/application/datasources/DatasourceCreateService.kt" to
                    Root(setOf("definition", "grantOnRegistration", "save"), DEFINITION),
                "modules/application/src/main/kotlin/co/datapipelines/application/datasources/DatasourceUpdateService.kt" to
                    Root(setOf("save"), DEFINITION),
                "modules/application/src/main/kotlin/co/datapipelines/application/pages/PagesDatasourceGrantFence.kt" to
                    Root(setOf("definition", "grant"), WRITER),
                "modules/auth/src/main/kotlin/co/datapipelines/auth/DemoWorkspaceSeeder.kt" to
                    Root(setOf("grantAllTo"), "$EMPTY_SET; creation verified through WorkspaceLifecycleFence, deferred whole on refusal"),
                "modules/auth/src/main/kotlin/co/datapipelines/auth/WorkspaceService.kt" to
                    Root(setOf("grantManagedLakeTo"), EMPTY_SET),
                "modules/datasources/src/main/kotlin/co/datapipelines/datasources/BootstrapDatasourceRegistrar.kt" to
                    Root(setOf("save"), "$DEFINITION; an entry deferred whole on refusal"),
                "modules/datasources/src/main/kotlin/co/datapipelines/datasources/DatasourceGrantRepository.kt" to
                    Root(setOf("grant"), WRITER),
                "modules/datasources/src/main/kotlin/co/datapipelines/datasources/DatasourceRepository.kt" to
                    Root(setOf("definition"), WRITER),
                "modules/datasources/src/main/kotlin/co/datapipelines/datasources/DatasourceWriteGuarding.kt" to
                    Root(setOf("definition"), WRITER),
                "modules/datasources/src/main/kotlin/co/datapipelines/datasources/DefaultDatasourceRegistry.kt" to
                    Root(setOf("definition"), WRITER),
                "modules/web/src/main/kotlin/co/datapipelines/web/config/DomainConfiguration.kt" to
                    Root(setOf("grantAllInstanceDatasourcesTo", "grantTo"), WRITER),
                "modules/web/src/main/kotlin/co/datapipelines/web/config/ManagedLakeDatasourceRegistrar.kt" to
                    Root(
                        setOf("grant", "grantToEveryWorkspace", "syncManagedLake"),
                        "$FENCED (grants); definition sync $DEFINITION, deferred with its backfill and repair on refusal",
                    ),
                "modules/web/src/main/kotlin/co/datapipelines/web/config/PoolReaperSchedulingConfiguration.kt" to
                    Root(setOf("regrant"), FENCED),
                "modules/web/src/main/kotlin/co/datapipelines/web/datasources/DatasourceGrantsController.kt" to
                    Root(setOf("grant", "revoke"), FENCED),
                "modules/web/src/main/kotlin/co/datapipelines/web/datasources/DatasourcesController.kt" to
                    Root(setOf("delete"), DEFINITION),
                "modules/web/src/main/kotlin/co/datapipelines/web/ui/DatasourceGrantsPartialController.kt" to
                    Root(setOf("grant", "revoke"), FENCED),
                "modules/web/src/main/kotlin/co/datapipelines/web/ui/DatasourcePartialController.kt" to
                    Root(setOf("definition", "delete", "grantOnRegistration", "save"), DEFINITION),
            )

        val TYPES =
            Regex(
                "\\b(DatasourceGrantRepository|DatasourceWriteGuarding|DatasourceRepository|DatasourceRegistry|" +
                    "InstanceDatasourceGrants|ManagedDatasourceGrants|DatasourceCreateService|DatasourceUpdateService|" +
                    "ManagedLakeDatasourceRegistrar|DatasourceGrantFence)\\b",
            )
        val GRANT_CALLS =
            Regex(
                "\\.(grant|revoke|grantOnRegistration|grantAllInstanceDatasourcesTo|grantToEveryWorkspace|grantManagedLakeTo|" +
                    "grantAllTo|grantTo|regrant|syncManagedLake|definition|inTransaction)\\(",
            )
        val REGISTRY_CALLS = Regex("\\b(?:registry|datasources|datasourceRegistry)\\.(save|delete)\\(")

        fun discover(root: Path): Map<String, Set<String>> =
            Files
                .walk(root.resolve("modules"))
                .use { paths ->
                    paths
                        .filter { it.extension == "kt" && it.invariantSeparatorsPathString.contains("/src/main/") }
                        .toList()
                }.mapNotNull { file ->
                    val source = file.readText()
                    if (!TYPES.containsMatchIn(source)) return@mapNotNull null
                    val calls =
                        (GRANT_CALLS.findAll(source) + REGISTRY_CALLS.findAll(source)).map { it.groupValues[1] }.toSet()
                    calls.takeIf { it.isNotEmpty() }?.let { root.relativize(file).invariantSeparatorsPathString to it }
                }.toMap()

        fun repoRoot(): Path =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .first { Files.isRegularFile(it.resolve("docs/auth.md")) }
    }
}
