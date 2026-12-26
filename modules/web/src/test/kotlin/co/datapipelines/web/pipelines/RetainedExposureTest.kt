package co.datapipelines.web.pipelines

import co.datapipelines.application.dashboards.DashboardKeyBinding
import co.datapipelines.application.dashboards.DashboardKeyBindingRepository
import co.datapipelines.application.dependencies.StatementCancelled
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DeadlineExceeded
import co.datapipelines.dependencies.DeclaredPin
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotableStoragePort
import co.datapipelines.dependencies.PromotionPinView
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.api.ApiException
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

    private val workspaceId = UUID.randomUUID()
    private val pageName = release.name
    private val shape = RetainedExposure.SHAPE

    @Test
    fun `a cancelled staged snapshot reports the selected design family before the press deadline`() {
        val ceiling =
            object : StatementCeiling {
                override fun <T> within(
                    bound: () -> Duration?,
                    read: () -> T,
                ): T {
                    requireNotNull(bound()) shouldBe Duration.ofSeconds(1)
                    throw StatementCancelled(java.sql.SQLException("statement timeout", "57014"))
                }
            }
        val storage = mockk<PromotionStoredReleases>()
        val registry = mockk<PromotableFamilyRegistry>()
        every { storage.registry } returns registry
        every { registry.descriptor(page) } returns null
        every { registry.descriptor(shape) } returns null
        val source =
            PromotionSourceReads(
                storage,
                mockk(),
                ceiling,
                statementLimit = Duration.ofSeconds(1),
            ).forPress(workspaceId, UUID.randomUUID())
        for (family in listOf(page, shape)) {
            val deadline = Deadline.after(Duration.ofSeconds(10), clock)
            val refusal = shouldThrow<DatapipelinesException> { source.snapshot(family, pageName, 1, deadline) }
            refusal.code shouldBe "${family.wire}.release.metadata_unavailable"
            ApiErrorCatalog.statusFor(refusal.code).value() shouldBe 503
            deadline.expired() shouldBe false
        }
    }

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

    private fun planStep(
        family: FamilyKey,
        name: String,
        version: Int,
        pins: List<PlannedPin> = emptyList(),
    ) = PlannedStep(family, listOf(PlannedObject(name, name)), listOf(PlannedRelease(name, version, digest, name, pins)))

    private fun inventory(capabilities: Map<String, Any> = emptyMap()): TargetInventoryProjection {
        val entries = PromotionWire.FamilyInventory(capabilities = capabilities, storedReleases = listOf(release))
        val wire =
            PromotionWire.Inventory(
                deployment = "green",
                workspace = "acme",
                authoringEnabled = false,
                families = mapOf(page.wire to entries),
            )
        return PromotionIdentities.fromWire(wire)
    }

    @Test
    fun `empty negotiated roots preserve direct exposure and follow a consumer staged during propagation`() {
        val bindings = mockk<DashboardKeyBindingRepository>()
        every { bindings.findByWorkspace(workspaceId) } returns
            listOf(DashboardKeyBinding("reports", "viewer", workspaceId, UUID.randomUUID(), clock.instant()))
        val classifier = PromotionExposureClassifier(bindings)
        val first = PlannedPin(FamilyKey.PIPELINE, "one", 1, "one", digest)
        val second = first.copy(id = "two", key = "two")
        val steps =
            listOf(
                planStep(FamilyKey.PIPELINE, "one", 1),
                planStep(FamilyKey.PIPELINE, "two", 1),
                planStep(FamilyKey.DASHBOARD, "private/new", 1, listOf(first, second)),
                planStep(FamilyKey.API_ENDPOINT, "GET /query", 1, listOf(first)),
                planStep(FamilyKey.PIPELINE, "other", 1),
                planStep(FamilyKey.DASHBOARD, "reports/sales", 1, listOf(first)),
                planStep(FamilyKey.PIPELINE, "dependent", 1, listOf(first)),
            )
        val plan = PromotionPlan(steps)
        val empty = mapOf("available" to true, "stamp" to digest, "members" to emptyList<Any>())
        val target = inventory(mapOf(RetainedExposure.CAPABILITY to empty))
        classifier.classifyPlan(workspaceId, plan, inventory(), null) shouldBe listOf(true, false, true, true, false, true, true)
        classifier.classifyPlan(workspaceId, plan, target, null) shouldBe listOf(true, true, true, true, false, true, true)
    }

    @Test
    fun `a retained page stages its exact child and every sibling using it regardless of step order`() {
        val keyName = "Question"
        val child = planStep(shape, keyName, 2)
        val pin = PlannedPin(shape, keyName, 2, keyName, digest)
        val first = planStep(page, pageName, 6, listOf(pin))
        val sibling = planStep(page, "Sibling", 1, listOf(pin))
        val other = planStep(page, "Other", 1, listOf(pin.copy(version = 1)))
        val unrelated = planStep(shape, keyName, 3)
        val steps = listOf(child, first, sibling, other, unrelated)
        val fact = mapOf("available" to true, "stamp" to digest, "members" to listOf(member))
        val target = inventory(mapOf(RetainedExposure.CAPABILITY to fact))
        val classifier = PromotionExposureClassifier()
        for (order in listOf(steps, steps.reversed())) {
            val plan = PromotionPlan(order)
            RetainedExposure.negotiatedStamp(target, plan) shouldBe digest
            val flags = classifier.classifyPlan(workspaceId, plan, target, null)
            order
                .zip(flags)
                .filter { it.second }
                .map { it.first }
                .toSet() shouldBe setOf(first, sibling, child)
            classifier.classifyPlan(workspaceId, plan, inventory(), null) shouldBe List(order.size) { false }
        }
    }

    @Test
    fun `a sender distinguishes a missing capability from an incomplete walk even for a pipeline alone`() {
        val plan = PromotionPlan(listOf(planStep(FamilyKey.PIPELINE, "people", 2)))
        val target = inventory()
        RetainedExposure.negotiatedStamp(target.copy(families = emptyMap()), plan) shouldBe null
        RetainedExposure.negotiatedStamp(target, PromotionPlan(emptyList())) shouldBe null
        val missing = shouldThrow<ApiException> { RetainedExposure.negotiatedStamp(target, plan) }
        missing.code shouldBe "pipeline.promotion.steps_unsupported"
        missing.details["family"] shouldBe page.wire
        val unknown = inventory(mapOf(RetainedExposure.CAPABILITY to mapOf("available" to false)))
        val failure = shouldThrow<ApiException> { RetainedExposure.negotiatedStamp(unknown, plan) }
        failure.code shouldBe "page.release.metadata_unavailable"
        failure.details shouldBe emptyMap<String, Any>()
    }

    @Test
    fun `a receiver independently checks an unhinted release against its selected ordinary version`() {
        val registry = mockk<PromotableFamilyRegistry>()
        val provider = mockk<PromotableFamily<String>>()
        val storage = mockk<PromotableStoragePort<String>>()
        val walk = mockk<PromotionExposureWalk>()
        every { walk.exposedObjects(workspaceId, registry, page) } returns emptySet()
        every { registry.requirePortable(page) } returns provider
        every { provider.storage } returns storage
        every { storage.findPointer(any(), any()) } returns StoredPointerState(5)
        every { storage.readReleased(any(), any(), 5) } returns "current"
        every { provider.isPresentationOnlyChange("current", "wording") } returns true
        every { provider.isPresentationOnlyChange("current", "route") } returns false
        val classifier = PromotionExposureClassifier(exposureWalk = walk)
        val view = mockk<PromotionPinView>()

        fun staged(
            body: String,
            retained: Boolean,
        ) = classifier.requiresStagingUnderLock(
            workspaceId,
            page,
            listOf(PromotionExposureClassifier.IncomingRelease(key, pageName, 6, body, true)),
            { emptyList() },
            view,
            registry,
            senderStageRequired = false,
            retained = if (retained) setOf(page to key) else emptySet(),
        )
        staged("route", false) shouldBe false
        staged("route", true) shouldBe true
        staged("wording", true) shouldBe false
        every { storage.readReleased(any(), any(), 5) } returns null
        staged("wording", true) shouldBe true
        verify(exactly = 3) { storage.readReleased(any(), any(), 5) }
    }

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
