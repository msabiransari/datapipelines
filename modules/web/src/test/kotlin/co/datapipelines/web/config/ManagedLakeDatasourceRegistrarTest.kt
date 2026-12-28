package co.datapipelines.web.config

import co.datapipelines.application.pages.PagesDatasourceGrantFence
import co.datapipelines.auth.User
import co.datapipelines.auth.UserService
import co.datapipelines.datasources.CredentialKind
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceGrantFence
import co.datapipelines.datasources.DatasourceGrantRepository
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DatasourceWriteGuarding
import co.datapipelines.datasources.LakeHttpBounds
import co.datapipelines.datasources.MANAGED_DIALECT_KEY
import co.datapipelines.datasources.ManagedLakeSync
import co.datapipelines.lake.LakeBootCheck
import co.datapipelines.lake.LakeProperties
import co.datapipelines.lake.definitions.LakeApplyRepository
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.pages.EnrolledWriterRig
import co.datapipelines.web.release.GuardRows
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.util.unit.DataSize
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.util.UUID

/**
 * #818 (dp-lake P5, design record §6): the row [ManagedLakeDatasourceRegistrar] asks the registry for, and the
 * boot/tick flow around it. The registry's own sync semantics (CREATED / RESYNCED / UNCHANGED / NAME_TAKEN against a
 * real Postgres) are `ManagedLakeRegistryIntegrationTest`'s; the booted path is `ManagedLakeReadsE2eTest`'s.
 */
class ManagedLakeDatasourceRegistrarTest {
    private val actor = UUID.randomUUID()

    @Test
    fun `the reader pair wins over the writer pair and travels as the credential, never in the dialect`() {
        val desired = desired(storage(readerAccess = "READER-ID", readerSecret = "reader-secret-value"))

        assertAll(
            { desired.name shouldBe "lake" },
            { desired.dialect shouldBe Dialect.LAKE },
            { desired.jdbcUrl shouldBe "jdbc:duckdb::memory:" },
            { desired.isReadonly shouldBe true },
            { desired.ownerWorkspaceId.shouldBeNull() },
            { desired.credentialKind shouldBe CredentialKind.PASSWORD },
            { desired.username shouldBe "READER-ID" },
            { desired.secret shouldBe "reader-secret-value" },
            { desired.properties.dialect.toString() shouldNotContain "secret-value" },
            { desired.properties.dialect.toString() shouldNotContain "READER-ID" },
            { desired.properties.dialect.toString() shouldNotContain "WRITER-ID" },
        )
    }

    @Test
    fun `a half-set reader pair falls back to the writer pair`() {
        val desired = desired(storage(readerAccess = "READER-ID", readerSecret = ""))

        assertAll(
            { desired.credentialKind shouldBe CredentialKind.PASSWORD },
            { desired.username shouldBe "WRITER-ID" },
            { desired.secret shouldBe "writer-secret-value" },
        )
    }

    @Test
    fun `no pair at all means the instance credential chain`() {
        val desired = desired(storage(writerAccess = "", writerSecret = ""))

        assertAll(
            { desired.credentialKind shouldBe CredentialKind.NONE },
            { desired.username.shouldBeNull() },
            { desired.secret.shouldBeNull() },
        )
    }

    @Test
    fun `the dialect map carries the managed marker, the store's addressing and the reader memory limit`() {
        val desired = desired(storage(), reads = LakeProperties.Reads(memoryLimit = DataSize.ofGigabytes(2)))

        desired.properties.dialect shouldBe
            mapOf(
                "catalog.kind" to "s3",
                MANAGED_DIALECT_KEY to "true",
                "region" to "eu-west-1",
                "endpoint" to "http://minio:9000",
                "url_style" to "path",
                "memory_limit" to "2048MB",
            )
    }

    @Test
    fun `862 - a blank region and endpoint render the derived regional form, a non-MB size falls to KB`() {
        val dialect =
            desired(
                storage(region = "", endpoint = "", pathStyle = false),
                reads = LakeProperties.Reads(memoryLimit = DataSize.ofKilobytes(1536)),
            ).properties.dialect

        assertAll(
            // #862: the secret declares the effective region and the derived endpoint ALWAYS — the engine
            // would resolve the same form itself (probe A), and the proxy renderer derives the identical one.
            { dialect["region"] shouldBe "us-east-1" },
            { dialect["endpoint"] shouldBe "https://s3.us-east-1.amazonaws.com" },
            { dialect["url_style"] shouldBe "vhost" },
            { dialect["memory_limit"] shouldBe "1536KB" },
        )
    }

    @Test
    fun `845 - the dialect map carries the egress proxy trimmed when configured, and no key when it is empty`() {
        val withProxy = desired(storage(), reads = LakeProperties.Reads(egressProxy = " egress-proxy:3128 ")).properties.dialect
        val withoutProxy = desired(storage(), reads = LakeProperties.Reads(egressProxy = "")).properties.dialect

        assertAll(
            { withProxy[LakeHttpBounds.EGRESS_PROXY_KEY] shouldBe "egress-proxy:3128" },
            { withoutProxy.containsKey(LakeHttpBounds.EGRESS_PROXY_KEY) shouldBe false },
        )
    }

    @Test
    fun `845 - an unreachable egress proxy refuses the boot with the catalogued id, before anything is written`() {
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val fixture =
            Fixture(enabled = true, sync = ManagedLakeSync.CREATED, reads = LakeProperties.Reads(egressProxy = "127.0.0.1:$closedPort"))

        val refused = shouldThrow<IllegalStateException> { fixture.registrar.register() }

        assertAll(
            { refused.message.orEmpty() shouldStartWith "${LakeBootCheck.Refusal.EGRESS_PROXY.id}: " },
            { verify(exactly = 0) { fixture.users.provisionSystemActor() } },
            { verify(exactly = 0) { fixture.registry.syncManagedLake(any(), any()) } },
            { verify(exactly = 0) { fixture.grants.grantToEveryWorkspace(any(), any()) } },
        )
    }

    @Test
    fun `register syncs the desired row, backfills and grants every workspace`() {
        val fixture = Fixture(enabled = true, sync = ManagedLakeSync.CREATED)

        fixture.registrar.register()

        assertAll(
            { fixture.synced.captured.name shouldBe "lake" },
            { verify(exactly = 1) { fixture.apply.backfillRegistryRows("lake", actor) } },
            { verify(exactly = 1) { fixture.grants.grantToEveryWorkspace("lake", actor) } },
        )
    }

    @Test
    fun `a name held by another datasource refuses the boot with the catalogued id, before backfill or grant`() {
        val fixture = Fixture(enabled = true, sync = ManagedLakeSync.NAME_TAKEN)

        val refused = shouldThrow<IllegalStateException> { fixture.registrar.register() }

        assertAll(
            { refused.message.orEmpty() shouldStartWith "${LakeBootCheck.Refusal.DATASOURCE_NAME_TAKEN.id}: " },
            { verify(exactly = 0) { fixture.apply.backfillRegistryRows(any(), any()) } },
            { verify(exactly = 0) { fixture.grants.grantToEveryWorkspace(any(), any()) } },
        )
    }

    @Test
    fun `1349 - a Pages refusal of the definition sync defers it, its backfill and the grant repair, and the boot continues`() {
        for (code in listOf("page.recovery_hold", "page.unavailable")) {
            val fixture = Fixture(enabled = true, sync = ManagedLakeSync.RESYNCED)
            every { fixture.registry.syncManagedLake(any(), actor) } throws DatapipelinesException(code, "refused")

            fixture.registrar.register()
            fixture.registrar.regrant(fixture.tickGrants)

            assertAll(
                { fixture.registrar.syncDeferred shouldBe true },
                { verify(exactly = 0) { fixture.apply.backfillRegistryRows(any(), any()) } },
                { verify(exactly = 0) { fixture.grants.grantToEveryWorkspace(any(), any()) } },
                { verify(exactly = 0) { fixture.tickGrants.grantToEveryWorkspace(any(), any()) } },
            )
        }
        val other = Fixture(enabled = true, sync = ManagedLakeSync.RESYNCED)
        every { other.registry.syncManagedLake(any(), actor) } throws DatapipelinesException("datasource.write.busy", "busy")
        shouldThrow<DatapipelinesException> { other.registrar.register() }.code shouldBe "datasource.write.busy"
        val clean = Fixture(enabled = true, sync = ManagedLakeSync.UNCHANGED)
        clean.registrar.register()
        clean.registrar.syncDeferred shouldBe false
    }

    @Test
    fun `with the lake disabled nothing is written, at boot or on the tick`() {
        val fixture = Fixture(enabled = false, sync = ManagedLakeSync.CREATED)

        fixture.registrar.register()
        fixture.registrar.regrant(fixture.tickGrants)

        assertAll(
            { verify(exactly = 0) { fixture.registry.syncManagedLake(any(), any()) } },
            { verify(exactly = 0) { fixture.grants.grantToEveryWorkspace(any(), any()) } },
            { verify(exactly = 0) { fixture.tickGrants.grantToEveryWorkspace(any(), any()) } },
        )
    }

    @Test
    fun `the tick regrants through the tick's repository as the boot actor, provisioning nothing - #818b A`() {
        val fixture = Fixture(enabled = true, sync = ManagedLakeSync.UNCHANGED)
        fixture.registrar.register()

        fixture.registrar.regrant(fixture.tickGrants)
        fixture.registrar.regrant(fixture.tickGrants)

        assertAll(
            { verify(exactly = 1) { fixture.registry.syncManagedLake(any(), any()) } },
            // The boot's own grant only: the tick never writes through the boot repository.
            { verify(exactly = 1) { fixture.grants.grantToEveryWorkspace("lake", actor) } },
            { verify(exactly = 2) { fixture.tickGrants.grantToEveryWorkspace("lake", actor) } },
            // Provisioned once, at boot: a tick issues the grant INSERT and nothing else.
            { verify(exactly = 1) { fixture.users.provisionSystemActor() } },
        )
    }

    @Test
    fun `a tick before the boot registration grants nothing`() {
        val fixture = Fixture(enabled = true, sync = ManagedLakeSync.UNCHANGED)

        fixture.registrar.regrant(fixture.tickGrants)

        assertAll(
            { verify(exactly = 0) { fixture.tickGrants.grantToEveryWorkspace(any(), any()) } },
            { verify(exactly = 0) { fixture.users.provisionSystemActor() } },
        )
    }

    @Test
    fun `823 - grantTo writes ONE grant for the named workspace as the boot actor, through the registrar's own repository`() {
        val fixture = Fixture(enabled = true, sync = ManagedLakeSync.UNCHANGED)
        val workspace = UUID.randomUUID()
        every { fixture.grants.grant("lake", workspace, actor) } returns true
        fixture.registrar.register()

        val created = fixture.registrar.grantTo(workspace)

        assertAll(
            { created shouldBe true },
            { verify(exactly = 1) { fixture.grants.grant("lake", workspace, actor) } },
            // Never the tick's bounded repository, never a grant to every workspace: one row, on the caller's transaction.
            { verify(exactly = 0) { fixture.tickGrants.grantToEveryWorkspace(any(), any()) } },
            { verify(exactly = 1) { fixture.users.provisionSystemActor() } },
        )
    }

    @Test
    fun `823 - grantTo reports an existing grant as false, and grants nothing with the lake disabled or before boot`() {
        val workspace = UUID.randomUUID()

        val existing = Fixture(enabled = true, sync = ManagedLakeSync.UNCHANGED)
        every { existing.grants.grant("lake", workspace, actor) } returns false
        existing.registrar.register()
        val disabled = Fixture(enabled = false, sync = ManagedLakeSync.UNCHANGED)
        disabled.registrar.register()
        val beforeBoot = Fixture(enabled = true, sync = ManagedLakeSync.UNCHANGED)

        assertAll(
            { existing.registrar.grantTo(workspace) shouldBe false },
            { disabled.registrar.grantTo(workspace) shouldBe false },
            { beforeBoot.registrar.grantTo(workspace) shouldBe false },
            { verify(exactly = 0) { disabled.grants.grant(any(), any(), any()) } },
            { verify(exactly = 0) { beforeBoot.grants.grant(any(), any(), any()) } },
        )
    }

    /**
     * #1349 A2: on the tick each Pages member's missing grant is its own fenced grant; a refusing member is deferred alone
     * (the other member is granted) and the bulk repair is limited to the planned nonmember, rechecked by the fence.
     */
    @Test
    fun `the tick grants each Pages member through the fence, defers a refusing one and bulk-grants only planned nonmembers`() {
        val held = UUID.fromString("00000000-0000-0000-0000-00000000000a")
        val ready = UUID.fromString("00000000-0000-0000-0000-00000000000b")
        val stranger = UUID.fromString("00000000-0000-0000-0000-00000000000c")
        val fenced = mutableListOf<UUID>()
        val fence =
            object : DatasourceGrantFence {
                override fun <T : Any> around(
                    datasourceName: String,
                    workspaceId: UUID,
                    change: () -> T,
                ): T {
                    fenced += workspaceId
                    if (workspaceId == held) throw DatapipelinesException("page.recovery_hold", "held")
                    return change()
                }

                override fun members(discover: () -> Collection<UUID>): Set<UUID> = discover().filterTo(sortedSetOf()) { it != stranger }

                // The stranger joined Pages after planning: the locked recheck drops it.
                override fun unjoined(workspaceIds: Collection<UUID>): Collection<UUID> = workspaceIds - stranger
            }
        val fixture = Fixture(enabled = true, sync = ManagedLakeSync.UNCHANGED, fence = fence)
        every { fixture.grants.ungranted("lake") } returns emptyList()
        every { fixture.grants.grantToEveryWorkspace("lake", actor, emptySet(), any()) } returns 0
        every { fixture.tickGrants.ungranted("lake") } returns listOf(held, ready, stranger)
        every { fixture.tickGrants.repairBudget } returns null
        every { fixture.tickGrants.grant("lake", ready, actor) } returns true
        val recheck = slot<(List<UUID>) -> Collection<UUID>>()
        every { fixture.tickGrants.grantToEveryWorkspace("lake", actor, setOf(stranger), capture(recheck)) } returns 0
        fixture.registrar.register()

        fixture.registrar.regrant(fixture.tickGrants)

        assertAll(
            { fenced shouldBe listOf(held, ready) },
            { verify(exactly = 1) { fixture.tickGrants.grant("lake", ready, actor) } },
            { verify(exactly = 0) { fixture.tickGrants.grant("lake", held, any()) } },
            { verify(exactly = 1) { fixture.tickGrants.grantToEveryWorkspace("lake", actor, setOf(stranger), any()) } },
            { verify(exactly = 0) { fixture.tickGrants.grantToEveryWorkspace("lake", actor) } },
            { recheck.captured(listOf(stranger)) shouldBe emptyList() },
        )
    }

    /**
     * #1431: the repair over the real fence, grants and lock guard. A first use that was recorded before the plan is one
     * deferred member; one recorded after the plan is dropped by the locked recheck; the healthy sibling is granted by both
     * passes' bulk repair, and the two are granted once after their recovery.
     */
    @Test
    fun `an interrupted first use is skipped before and after planning while its sibling is granted, and granted after recovery`(
        @TempDir root: Path,
    ) {
        val source = SharedPostgres.dataSource()
        val jdbc = JdbcTemplate(source)
        val transaction = TransactionTemplate(DataSourceTransactionManager(source))
        val rig = EnrolledWriterRig(root, jdbc, transaction)
        val (early, late, sibling) = List(3) { UUID.randomUUID() }
        for (id in listOf(early, late, sibling)) {
            jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Lake')", id, "ml-$id") shouldBe 1
        }
        GuardRows().use { rows ->
            val name = rows.datasource("lake")
            val named = NamedParameterJdbcTemplate(jdbc)
            val real = DatasourceGrantRepository(named, DatasourceWriteGuarding(named, transaction, rig.guard))
            val fixture =
                Fixture(true, ManagedLakeSync.UNCHANGED, fence = PagesDatasourceGrantFence(rig.writer), name = name, actor = rows.user)
            every { fixture.grants.ungranted(name) } returns emptyList()
            every { fixture.grants.grantToEveryWorkspace(name, rows.user, emptySet(), any()) } returns 0
            fixture.registrar.register()
            rig.interrupted(early, WitnessKind.MEMBERSHIP)

            // Only this test's workspaces: the shared database holds every other suite's.
            var planned: () -> Unit = {}
            val tick = spyk(real)
            every { tick.ungranted(name) } answers { real.ungranted(name).filter { it in setOf(early, late, sibling) } }
            every { tick.grantToEveryWorkspace(name, rows.user, any(), any()) } answers {
                planned()
                real.grantToEveryWorkspace(name, rows.user, thirdArg(), arg(3))
            }
            planned = { rig.interrupted(late, WitnessKind.RESERVE) }
            fixture.registrar.regrant(tick)
            planned = {}
            rows.grantees(name) shouldBe setOf(sibling)
            val head = rig.head()
            fixture.registrar.regrant(tick)
            rows.grantees(name) shouldBe setOf(sibling)
            rig.head() shouldBe head
            for (id in listOf(early, late)) rig.outcomes(id) shouldBe emptyList()

            for (id in listOf(early, late)) rig.resume(id)
            repeat(2) { fixture.registrar.regrant(tick) }
            rows.grantees(name) shouldBe setOf(early, late, sibling)
            for (id in listOf(early, late)) rig.outcomes(id) shouldBe listOf("CANCELLED", "COMMITTED")
            rig.outcomes(sibling) shouldBe emptyList()
            rig.probe.insideTransaction shouldBe 0
        }
    }

    /**
     * #1349 A2: a pass whose budget runs out after its first member defers the rest, and the next pass starts after that
     * member, so a slow or refusing first member never starves the others.
     */
    @Test
    fun `the member loop resumes after the member the previous pass reached last`() {
        val first = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val second = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val third = UUID.fromString("00000000-0000-0000-0000-000000000003")
        val fenced = mutableListOf<UUID>()
        val fence =
            object : DatasourceGrantFence {
                override fun <T : Any> around(
                    datasourceName: String,
                    workspaceId: UUID,
                    change: () -> T,
                ): T {
                    fenced += workspaceId
                    // The first member spends the whole pass budget before it refuses.
                    if (workspaceId == first) Thread.sleep(SPENT_BUDGET_MILLIS)
                    throw DatapipelinesException("page.recovery_hold", "held")
                }

                override fun members(discover: () -> Collection<UUID>): Set<UUID> = discover().toSet()
            }
        val fixture = Fixture(enabled = true, sync = ManagedLakeSync.UNCHANGED, fence = fence)
        every { fixture.grants.ungranted("lake") } returns emptyList()
        every { fixture.grants.grantToEveryWorkspace("lake", actor, emptySet(), any()) } returns 0
        every { fixture.tickGrants.ungranted("lake") } returns listOf(third, first, second)
        every { fixture.tickGrants.grantToEveryWorkspace("lake", actor, emptySet(), any()) } returns 0
        every { fixture.tickGrants.repairBudget } returns java.time.Duration.ofMillis(PASS_BUDGET_MILLIS)
        every { fixture.tickGrants.writes } returns co.datapipelines.datasources.DatasourceWriteGuarding.UNGUARDED
        fixture.registrar.register()

        fixture.registrar.regrant(fixture.tickGrants)
        fenced shouldBe listOf(first)
        fixture.registrar.regrant(fixture.tickGrants)

        fenced shouldBe listOf(first, second, third, first)
    }

    /** #1349 A2: on the tick, members run inside what the bulk repair left of the one budget; none starts once it is spent. */
    @Test
    fun `a spent tick budget defers every member without entering the fence`() {
        val member = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val fenced = mutableListOf<UUID>()
        val fence =
            object : DatasourceGrantFence {
                override fun <T : Any> around(
                    datasourceName: String,
                    workspaceId: UUID,
                    change: () -> T,
                ): T {
                    fenced += workspaceId
                    return change()
                }

                override fun members(discover: () -> Collection<UUID>): Set<UUID> = discover().toSet()
            }
        val fixture = Fixture(enabled = true, sync = ManagedLakeSync.UNCHANGED, fence = fence)
        every { fixture.grants.ungranted("lake") } returns emptyList()
        every { fixture.grants.grantToEveryWorkspace("lake", actor, emptySet(), any()) } returns 0
        every { fixture.tickGrants.ungranted("lake") } returns listOf(member)
        every { fixture.tickGrants.grantToEveryWorkspace("lake", actor, emptySet(), any()) } returns 0
        every { fixture.tickGrants.repairBudget } returns java.time.Duration.ZERO
        every { fixture.tickGrants.writes } returns co.datapipelines.datasources.DatasourceWriteGuarding.UNGUARDED
        every { fixture.tickGrants.grant("lake", member, actor) } returns true
        fixture.registrar.register()

        fixture.registrar.regrant(fixture.tickGrants)

        assertAll(
            { fenced shouldBe emptyList() },
            { verify(exactly = 0) { fixture.tickGrants.grant(any(), any(), any()) } },
            { verify(exactly = 1) { fixture.tickGrants.grantToEveryWorkspace("lake", actor, emptySet(), any()) } },
        )
    }

    private companion object {
        const val PASS_BUDGET_MILLIS = 200L
        const val SPENT_BUDGET_MILLIS = 400L
    }

    // ------------------ fixtures

    private inner class Fixture(
        enabled: Boolean,
        sync: ManagedLakeSync,
        reads: LakeProperties.Reads = LakeProperties.Reads(),
        fence: DatasourceGrantFence = DatasourceGrantFence.NONE,
        name: String = LakeProperties.DEFAULT_NAME,
        actor: UUID = this@ManagedLakeDatasourceRegistrarTest.actor,
    ) {
        val synced = slot<Datasource>()
        val registry = mockk<DatasourceRegistry> { every { syncManagedLake(capture(synced), actor) } returns sync }
        val grants = mockk<DatasourceGrantRepository> { every { grantToEveryWorkspace(any(), any()) } returns 2 }
        val tickGrants = mockk<DatasourceGrantRepository> { every { grantToEveryWorkspace(any(), any()) } returns 0 }
        val apply = mockk<LakeApplyRepository> { every { backfillRegistryRows(any(), any()) } returns 0 }
        val users =
            mockk<UserService> {
                every { provisionSystemActor() } returns mockk<User> { every { id } returns actor }
            }
        private val properties = LakeProperties(enabled = enabled, name = name, storage = storage(), reads = reads)
        val registrar =
            ManagedLakeDatasourceRegistrar(
                lakeProperties = providerOf(properties),
                registry = registry,
                grants = grants,
                applyRepository = providerOf(apply),
                userService = users,
                bootCheck = LakeCatalogStartupCheck(StaticListableBeanFactory().getBeanProvider(LakeBootCheck::class.java)),
                grantFence = fence,
            )
    }

    private inline fun <reified T : Any> providerOf(bean: T) =
        StaticListableBeanFactory(mapOf("bean" to bean)).getBeanProvider(T::class.java)

    private fun desired(
        storage: LakeProperties.Storage,
        reads: LakeProperties.Reads = LakeProperties.Reads(),
    ): Datasource = ManagedLakeDatasourceRegistrar.desiredDatasource(LakeProperties(enabled = true, storage = storage, reads = reads))

    private fun storage(
        writerAccess: String = "WRITER-ID",
        writerSecret: String = "writer-secret-value",
        readerAccess: String = "",
        readerSecret: String = "",
        region: String = "eu-west-1",
        endpoint: String = "http://minio:9000",
        pathStyle: Boolean = true,
    ) = LakeProperties.Storage(
        bucket = "dp-lake",
        region = region,
        endpoint = endpoint,
        pathStyle = pathStyle,
        accessKey = writerAccess,
        secretKey = writerSecret,
        readerAccessKey = readerAccess,
        readerSecretKey = readerSecret,
    )
}
