package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.DeclaredPin
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotableStoragePort
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class RetainedExposureTest {
    private val clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)
    private val page = RetainedExposure.PAGE
    private val key = LogicalObjectKey(listOf("Public/Index"))
    private val digest = "5".repeat(64)
    private val current = mapOf("version" to 5, "body_hash" to digest)
    private val member = mapOf("family" to page.wire, "identity" to key.components, "current" to current)
    private val release =
        PromotionWire.StoredRelease(
            identity = key.components,
            name = "Public/Index",
            version = 5,
            bodyHash = digest,
            formatVersion = 1,
            visibility = PromotionWire.VISIBILITY_ELIGIBLE,
            currentVersion = 5,
            pointerState = PromotionWire.POINTER_RELEASED,
        )

    private fun projection(
        fact: Map<String, Any>,
        versions: List<PromotionWire.StoredRelease> = listOf(release),
    ) = RetainedExposure.project(
        mapOf(
            page.wire to
                PromotionWire.FamilyInventory(
                    capabilities = mapOf(RetainedExposure.CAPABILITY to fact),
                    storedReleases = versions,
                ),
        ),
    )

    @Test
    fun `the comparison binds the admitted pointer independently of a newer staged release`() {
        val fact = mapOf("available" to true, "stamp" to digest, "members" to listOf(member))
        val staged = release.copy(version = 8, bodyHash = "a".repeat(64), visibility = PromotionWire.VISIBILITY_STAGED)
        val result = requireNotNull(projection(fact, listOf(release, staged)))
        result.members[page to key] shouldBe RetainedExposure.Current(5, digest)
        projection(mapOf("available" to false)) shouldBe null
        shouldThrow<IllegalArgumentException> { projection(fact + ("stamp" to "short")) }
        shouldThrow<IllegalArgumentException> { projection(fact + ("members" to listOf(member, member))) }
        shouldThrow<IllegalArgumentException> { projection(fact, emptyList()) }
        shouldThrow<IllegalArgumentException> { projection(fact, listOf(release.copy(bodyHash = staged.bodyHash))) }
        shouldThrow<IllegalArgumentException> { projection(fact + ("available" to false)) }
        shouldThrow<IllegalArgumentException> { projection(fact + ("route" to "/private")) }
    }

    @Test
    fun `verified empty facts are scoped and incomplete enumeration cannot certify an empty graph`() {
        val bound = PromotionExposureWalk.Bound(Duration.ofSeconds(1), StatementCeiling.NONE, clock)
        val registry = mockk<PromotableFamilyRegistry>()
        val workspace = UUID.randomUUID()
        val reader = RetainedPageInventory(RetainedPageRoots { _, _ -> true }, bound, 1)
        val fact = reader.fact(workspace, "green", emptyMap(), registry)
        projection(fact)?.members shouldBe emptyMap()
        reader.fact(workspace, "green", emptyMap(), registry) shouldBe fact
        (reader.fact(workspace, "blue", emptyMap(), registry) == fact) shouldBe false
        (reader.fact(UUID.randomUUID(), "green", emptyMap(), registry) == fact) shouldBe false
        val unknown = RetainedPageInventory(RetainedPageRoots { _, _ -> false }, bound, 1)
        shouldThrow<IllegalArgumentException> { unknown.fact(workspace, "green", emptyMap(), registry) }
    }

    @Test
    fun `the first excessive child ends enumeration before resolving another edge`() {
        val registry = mockk<PromotableFamilyRegistry>()
        val provider = mockk<PromotableFamily<String>>()
        val storage = mockk<PromotableStoragePort<String>>()
        every { registry.requirePortable(page) } returns provider
        every { provider.storage } returns storage
        every { storage.readReleased(any(), any(), 5) } returns "root"
        val first = DeclaredPin(RetainedExposure.SHAPE, "A", 1, LogicalObjectKey(listOf("A")))
        every { provider.declaredPins(any(), "root") } returns listOf(first, first.copy(lookupKey = "B", directKey = null))
        every { registry.requirePortable(first.family) } returns provider
        val roots =
            RetainedPageRoots { _, accept ->
                accept(key, 5)
                accept(key, 5)
                true
            }
        val bound = PromotionExposureWalk.Bound(Duration.ofSeconds(5), StatementCeiling.NONE, clock)
        val reader = RetainedPageInventory(roots, bound, 1)
        shouldThrow<IllegalArgumentException> { reader.fact(UUID.randomUUID(), "green", emptyMap(), registry) }
        verify(exactly = 1) { storage.readReleased(any(), any(), 5) }
        verify(exactly = 1) { registry.requirePortable(first.family) }
        verify(exactly = 0) { storage.resolvePinTarget(any(), any()) }
    }

    @Test
    fun `an expired provider preserves inventory and explicitly withholds the exposure basis`() {
        val registry = mockk<PromotableFamilyRegistry>()
        val provider = mockk<PromotableFamily<String>>(relaxed = true)
        every { registry.portable } returns listOf(provider)
        every { provider.descriptor.key } returns page
        every { provider.descriptor.supportedFormatVersions } returns setOf(1)
        every { provider.descriptor.transportCapabilities } returns emptyMap()
        val store = mockk<PromotionStoredReleases>()
        every { store.registry } returns registry
        every { store.stagedVersions } returns null
        every { store.inventoryReleases(any(), page, emptyList()) } returns listOf(release)
        val workspaces = mockk<co.datapipelines.auth.WorkspaceRepository>()
        every { workspaces.findByName("acme") } returns mockk(relaxed = true)
        val bound = PromotionExposureWalk.Bound(Duration.ofSeconds(1), StatementCeiling.NONE, clock)
        val roots = RetainedPageRoots { _, _ -> throw DeadlineExceeded(page) }
        val service =
            PromotionInventoryService(
                workspaces,
                mockk(relaxed = true),
                "green",
                false,
                store,
                retained = RetainedPageInventory(roots, bound, 2),
            )
        val answer = service.inventoryOf("acme").families.getValue(page.wire)
        answer.storedReleases shouldBe listOf(release)
        answer.capabilities.getValue(RetainedExposure.CAPABILITY) shouldBe mapOf("available" to false)
    }
}
