package co.datapipelines.web.pipelines

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * #1293 round 5, U6: the ten tables of the provider registry stay on the installation that wrote them. Each is
 * classified `environment-local` in `docs/metadata-db.md` §5A, read the way [PromotionCompletenessReconciler] reads it
 * (through [PromotionCompletenessScanner]), so promotion never carries a provider, a binding or a key pin.
 */
class RegistryTablesEnvironmentLocalTest {
    @Test
    fun `U6 - the ten registry tables are environment-local in metadata-db section 5A`() {
        val rows = PromotionCompletenessScanner(RepositorySources.load(repoRoot())).scan().docRows
        val classified = REGISTRY_TABLES.associateWith { rows[SqlSchemaText.keyOf(it)]?.classification }

        classified.keys shouldHaveSize FLOOR
        classified.forEach { (table, classification) ->
            withClue(table) { classification shouldBe "environment-local" }
        }
    }

    @Test
    fun `Business tenant assignment holds stay on the installation that detected them`() {
        val snapshot = PromotionCompletenessScanner(RepositorySources.load(repoRoot())).scan()
        listOf(
            "assignment_hold_members",
            "assignment_restore_boundaries",
            "assignment_births",
            "assignment_restore_observations",
            "assignment_reduction_pins",
            "assignment_restore_continuations",
            "assignment_restore_discharges",
            "assignment_hold_recovery",
            "assignment_hold_recovery_links",
        ).forEach { table ->
            withClue(table) {
                snapshot.docRows[SqlSchemaText.keyOf("business_auth.$table")]?.classification shouldBe "environment-local"
            }
        }
    }

    private fun repoRoot(): File =
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }

    private companion object {
        const val FLOOR = 10
        val REGISTRY_TABLES =
            listOf(
                "public.auth_registry_state",
                "public.auth_providers",
                "public.auth_provider_versions",
                "public.auth_registry_commands",
                "public.auth_registry_audit",
                "business_auth.provider_bindings",
                "business_auth.client_redirects",
                "business_auth.client_audiences",
                "business_auth.admission_scopes",
                "business_auth.service_keys",
            )
    }
}
