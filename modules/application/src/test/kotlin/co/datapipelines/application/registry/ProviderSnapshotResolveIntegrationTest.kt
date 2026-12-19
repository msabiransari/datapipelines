package co.datapipelines.application.registry

import co.datapipelines.application.business.statementsOnly
import co.datapipelines.authorization.ProviderResolution
import co.datapipelines.authorization.RegistrySide
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * `resolve` reads one consistent snapshot (#1293 round 5, K5; R5-D8): the provider row, the version row that row names
 * and the registry state come from a single statement, so a version row written after the provider's current one is never
 * returned in its place.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProviderSnapshotResolveIntegrationTest {
    private val rig = RegistryRig()
    private val providers = JdbcProviderRegistry(rig.providerRepo)

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `K5 - resolve returns the digests of the version the provider row names, from one statement`() {
        val provider = rig.createProvider(rig.superAdmin())
        val current =
            requireNotNull(
                rig.bed.migrator.queryForObject(
                    "SELECT current_version FROM public.auth_providers WHERE id = ?",
                    Long::class.java,
                    provider.id,
                ),
            )
        val named =
            rig.bed.migrator.queryForMap(
                "SELECT metadata_digest, jwks_digest FROM public.auth_provider_versions WHERE provider_id = ? AND revision = ?",
                provider.id,
                current,
            )
        val before = rig.providerRow(provider.id)
        rig.bed.migrator.update(
            "INSERT INTO public.auth_provider_versions (provider_id, revision, metadata_digest, metadata_json, jwks_digest) " +
                "VALUES (?, ?, ?, '{}'::jsonb, ?)",
            provider.id,
            current + 1,
            NEWER_METADATA,
            NEWER_JWKS,
        )
        rig.providerRow(provider.id) shouldBe before
        withClue("the version P names differs from the newer row") { named["metadata_digest"] shouldNotBe NEWER_METADATA }

        var outcome: ProviderResolution? = null
        val recorded = rig.bed.dataSource.record { outcome = providers.resolve(RegistrySide.SYSTEM, provider.id) }

        val resolved = outcome.shouldBeInstanceOf<ProviderResolution.Resolved>().provider
        resolved.metadataDigest shouldBe named["metadata_digest"]
        resolved.jwksDigest shouldBe named["jwks_digest"]
        resolved.revisions.providerVersion shouldBe current
        val providerReads = recorded.statementsOnly().filter { PROVIDERS_TABLE.containsMatchIn(it.sql) }
        providerReads shouldHaveSize 1
        providerReads.single().sql shouldContain "auth_provider_versions"
        providerReads.single().sql shouldContain "auth_registry_state"
    }

    private companion object {
        val PROVIDERS_TABLE = Regex("""\bauth_providers\b""")
        val NEWER_METADATA = "b".repeat(64)
        val NEWER_JWKS = "c".repeat(64)
    }
}
