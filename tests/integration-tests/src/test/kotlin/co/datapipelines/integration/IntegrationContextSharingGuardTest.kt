package co.datapipelines.integration

import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import java.io.File
import java.lang.reflect.Modifier

/**
 * §D guard enforcing 5-tier shared application-context ownership across every compiled class and
 * Kotlin source under `tests/integration-tests/src/test/kotlin` (#1259).
 *
 * 1. `@DynamicPropertySource` may be declared ONLY on the 3 Tier-2 canonical roots or directly on a
 *    concrete Tier-5 class in [DEDICATED_CONTEXT_ALLOWLIST] (with a non-blank owned-resource reason).
 * 2. Within the [SharedIntegrationContextBase] hierarchy (Tiers 1–4): only Tier 1 declares
 *    `@SpringBootTest`; no Tier-1..4 class declares `@Import`, `@ActiveProfiles`,
 *    `@Mockito*Bean`/`@MockBean`/`@SpyBean`, or method-level / non-`AFTER_CLASS` `@DirtiesContext`;
 *    concrete classes extending any of the 6 Tier-3 multi-class variant bases may not declare
 *    `@TestPropertySource`.
 * 3. Every concrete `*Test` class carrying `@SpringBootTest` anywhere on its superclass chain must
 *    either descend from [SharedIntegrationContextBase] (and stay off the allowlist) or appear in
 *    [DEDICATED_CONTEXT_ALLOWLIST] (and not descend from [SharedIntegrationContextBase]).
 * 4. Non-vacuity floors: concrete `*Test` >= 200, `@SpringBootTest` concrete >= 155,
 *    `SharedIntegrationContextBase` concrete descendants >= 105.
 */
class IntegrationContextSharingGuardTest {
    @Test
    fun `every integration test class and source obeys the 5-tier context-sharing ownership contract`() {
        val sourceRoot = File("src/test/kotlin")
        val ktFiles =
            sourceRoot
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .sortedBy { it.invariantSeparatorsPath }
                .toList()

        val testFqns =
            ktFiles
                .filter { it.name.endsWith("Test.kt") }
                .map {
                    it
                        .relativeTo(sourceRoot)
                        .invariantSeparatorsPath
                        .removeSuffix(".kt")
                        .replace('/', '.')
                }.sorted()

        val testClasses = testFqns.map { Class.forName(it) }
        val problems = mutableListOf<String>()

        validateAllowlistEntries(testFqns.toSet(), problems)
        validateSourceDeclarations(sourceRoot, ktFiles, problems)
        validateHierarchyClasses(testClasses, problems)

        val sbtClasses = testClasses.filter { hasSpringBootTest(it) }
        val sharedClasses = testClasses.filter { SharedIntegrationContextBase::class.java.isAssignableFrom(it) }

        testClasses.size shouldBeGreaterThanOrEqual CONCRETE_TEST_FLOOR
        sbtClasses.size shouldBeGreaterThanOrEqual SPRING_BOOT_TEST_FLOOR
        sharedClasses.size shouldBeGreaterThanOrEqual SHARED_DESCENDANT_FLOOR

        problems.joinToString("\n") shouldBe ""
    }

    private fun validateAllowlistEntries(
        existingTestFqns: Set<String>,
        problems: MutableList<String>,
    ) {
        for ((fqn, reason) in DEDICATED_CONTEXT_ALLOWLIST) {
            if (reason.isBlank()) {
                problems += "ALLOWLIST: $fqn has a blank reason"
            }
            if (fqn !in existingTestFqns) {
                problems += "ALLOWLIST: stale entry $fqn (no matching *Test.kt class)"
                continue
            }
            val clazz = Class.forName(fqn)
            if (SharedIntegrationContextBase::class.java.isAssignableFrom(clazz)) {
                problems += "ALLOWLIST: $fqn descends from SharedIntegrationContextBase and must not be allowlisted"
            }
        }
    }

    private fun validateSourceDeclarations(
        sourceRoot: File,
        ktFiles: List<File>,
        problems: MutableList<String>,
    ) {
        val canonicalRootNames = CANONICAL_SHARED_ROOTS.map { it.name }.toSet()
        for (file in ktFiles) {
            validateSourceFile(sourceRoot, file, canonicalRootNames, problems)
        }
    }

    private fun validateSourceFile(
        sourceRoot: File,
        file: File,
        canonicalRootNames: Set<String>,
        problems: MutableList<String>,
    ) {
        val stripped = stripCommentsAndStrings(file.readText())
        if (!DYNAMIC_PROPERTY_SOURCE_PAT.containsMatchIn(stripped)) return
        val pkg =
            PACKAGE_PAT
                .find(stripped)
                ?.groupValues
                ?.get(1)
                .orEmpty()
        val relPath = file.relativeTo(sourceRoot).invariantSeparatorsPath
        val owners = findDynamicPropertySourceOwners(stripped, pkg)
        if (owners.isEmpty()) {
            problems += "SOURCE($relPath): @DynamicPropertySource outside an allowed class"
            return
        }
        for (ownerFqn in owners) {
            if (ownerFqn !in canonicalRootNames && ownerFqn !in DEDICATED_CONTEXT_ALLOWLIST) {
                problems += "SOURCE($relPath): @DynamicPropertySource on forbidden owner $ownerFqn"
            }
        }
    }

    private fun findDynamicPropertySourceOwners(
        stripped: String,
        pkg: String,
    ): List<String> {
        val classMatches = TOP_LEVEL_CLASS_PAT.findAll(stripped).toList()
        val owners = mutableListOf<String>()
        for (hit in DYNAMIC_PROPERTY_SOURCE_PAT.findAll(stripped)) {
            val enclosing = classMatches.lastOrNull { it.range.first < hit.range.first } ?: continue
            val simple = enclosing.groupValues[1]
            val fqn = if (pkg.isEmpty()) simple else "$pkg.$simple"
            owners += fqn
        }
        return owners
    }

    private fun validateHierarchyClasses(
        testClasses: List<Class<*>>,
        problems: MutableList<String>,
    ) {
        val allSharedTypes = collectSharedHierarchyTypes(testClasses)
        for (type in allSharedTypes) {
            validateSharedTierRules(type, problems)
        }
        for (clazz in testClasses) {
            validateConcreteTestClass(clazz, problems)
        }
    }

    private fun collectSharedHierarchyTypes(testClasses: List<Class<*>>): List<Class<*>> {
        val types = linkedSetOf<Class<*>>()
        types += SharedIntegrationContextBase::class.java
        types += CANONICAL_SHARED_ROOTS
        types += MULTI_CLASS_VARIANT_BASES
        types += EndUserStreamCapE2eBase::class.java
        for (clazz in testClasses) {
            if (!SharedIntegrationContextBase::class.java.isAssignableFrom(clazz)) continue
            var curr: Class<*>? = clazz
            while (curr != null && curr != Any::class.java) {
                types += curr
                curr = curr.superclass
            }
        }
        return types.toList()
    }

    private fun validateSharedTierRules(
        type: Class<*>,
        problems: MutableList<String>,
    ) {
        val name = type.name
        val isTier1 = type == SharedIntegrationContextBase::class.java
        val isTier2 = type in CANONICAL_SHARED_ROOTS
        val isConcrete = !Modifier.isAbstract(type.modifiers)

        if (!isTier1 && type.getDeclaredAnnotation(SpringBootTest::class.java) != null) {
            problems += "TIER($name): only SharedIntegrationContextBase (Tier 1) may declare @SpringBootTest"
        }
        if (isTier1 && type.getDeclaredAnnotation(TestPropertySource::class.java) != null) {
            problems += "TIER($name): Tier 1 must not declare @TestPropertySource"
        }
        if (!isTier2 && declaresDynamicPropertySource(type)) {
            problems += "TIER($name): @DynamicPropertySource is forbidden outside the 3 Tier-2 canonical roots"
        }
        checkForbiddenSharedAnnotations(type, problems)
        checkDirtiesContextRules(type, problems)
        if (isConcrete &&
            type.superclass in MULTI_CLASS_VARIANT_BASES &&
            type.getDeclaredAnnotation(TestPropertySource::class.java) != null
        ) {
            problems +=
                "TIER($name): concrete class on multi-class variant " +
                "${type.superclass.simpleName} must not declare @TestPropertySource"
        }
    }

    private fun checkForbiddenSharedAnnotations(
        type: Class<*>,
        problems: MutableList<String>,
    ) {
        val name = type.name
        if (type.getDeclaredAnnotation(Import::class.java) != null) {
            problems += "TIER($name): @Import is forbidden inside SharedIntegrationContextBase hierarchy"
        }
        if (type.getDeclaredAnnotation(ActiveProfiles::class.java) != null) {
            problems += "TIER($name): @ActiveProfiles is forbidden inside SharedIntegrationContextBase hierarchy"
        }
        val badFieldOrClassAnns =
            (type.declaredAnnotations.toList() + type.declaredFields.flatMap { it.declaredAnnotations.toList() })
                .map { it.annotationClass.qualifiedName.orEmpty() }
                .filter { ann -> FORBIDDEN_BEAN_OVERRIDE_SUFFIXES.any { ann.endsWith(it) } }
        if (badFieldOrClassAnns.isNotEmpty()) {
            problems += "TIER($name): bean override annotations forbidden in shared hierarchy: $badFieldOrClassAnns"
        }
    }

    private fun checkDirtiesContextRules(
        type: Class<*>,
        problems: MutableList<String>,
    ) {
        val name = type.name
        val classDirty = type.getDeclaredAnnotation(DirtiesContext::class.java)
        if (classDirty != null && classDirty.classMode != DirtiesContext.ClassMode.AFTER_CLASS) {
            problems += "TIER($name): @DirtiesContext classMode must be AFTER_CLASS (was ${classDirty.classMode})"
        }
        val dirtyMethods = type.declaredMethods.filter { it.isAnnotationPresent(DirtiesContext::class.java) }
        if (dirtyMethods.isNotEmpty()) {
            problems += "TIER($name): method-level @DirtiesContext is forbidden (${dirtyMethods.map { it.name }})"
        }
    }

    private fun validateConcreteTestClass(
        clazz: Class<*>,
        problems: MutableList<String>,
    ) {
        if (Modifier.isAbstract(clazz.modifiers)) return
        val name = clazz.name
        val isShared = SharedIntegrationContextBase::class.java.isAssignableFrom(clazz)
        val isSbt = hasSpringBootTest(clazz)
        val isAllowlisted = name in DEDICATED_CONTEXT_ALLOWLIST

        if (isSbt && !isShared && !isAllowlisted) {
            problems += "DEDICATED($name): concrete @SpringBootTest class outside SharedIntegrationContextBase is not allowlisted"
        }
        if (!isSbt && isAllowlisted) {
            problems += "ALLOWLIST($name): allowlisted class does not carry @SpringBootTest"
        }
        if (!isShared && !isAllowlisted && declaresDynamicPropertySource(clazz)) {
            problems += "DYNAMIC($name): non-allowlisted class outside SharedIntegrationContextBase declares @DynamicPropertySource"
        }
    }

    private fun hasSpringBootTest(clazz: Class<*>): Boolean = AnnotatedElementUtils.hasAnnotation(clazz, SpringBootTest::class.java)

    private fun declaresDynamicPropertySource(type: Class<*>): Boolean {
        val onSelf = type.declaredMethods.any { it.isAnnotationPresent(DynamicPropertySource::class.java) }
        val onNested =
            type.declaredClasses.any { nested ->
                nested.declaredMethods.any { it.isAnnotationPresent(DynamicPropertySource::class.java) }
            }
        return onSelf || onNested
    }

    private fun stripCommentsAndStrings(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        val n = text.length
        while (i < n) {
            i = advanceStripper(text, i, n, out)
        }
        return out.toString()
    }

    private fun advanceStripper(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int =
        when {
            text.startsWith("//", start) -> {
                skipLineComment(text, start, n, out)
            }

            text.startsWith("/*", start) -> {
                skipBlockComment(text, start, n, out)
            }

            text.startsWith("\"\"\"", start) -> {
                skipTripleString(text, start, n, out)
            }

            text[start] == '"' -> {
                skipDoubleString(text, start, n, out)
            }

            else -> {
                out.append(text[start])
                start + 1
            }
        }

    private fun skipLineComment(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        var i = start + 2
        while (i < n && text[i] != '\n') i++
        if (i < n) {
            out.append('\n')
            i++
        }
        return i
    }

    private fun skipBlockComment(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        var i = start + 2
        var depth = 1
        while (i < n && depth > 0) {
            when {
                text.startsWith("/*", i) -> {
                    depth++
                    i += 2
                }

                text.startsWith("*/", i) -> {
                    depth--
                    i += 2
                }

                else -> {
                    if (text[i] == '\n') out.append('\n')
                    i++
                }
            }
        }
        return i
    }

    private fun skipTripleString(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        out.append("\"\"")
        var i = start + 3
        while (i < n) {
            if (text.startsWith("\"\"\"", i)) return i + 3
            if (text[i] == '\n') out.append('\n')
            i++
        }
        return n
    }

    private fun skipDoubleString(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        out.append("\"\"")
        var i = start + 1
        while (i < n) {
            when (text[i]) {
                '\\' -> i += 2
                '"' -> return i + 1
                else -> i++
            }
        }
        return n
    }

    companion object {
        private const val CONCRETE_TEST_FLOOR = 200
        private const val SPRING_BOOT_TEST_FLOOR = 155
        private const val SHARED_DESCENDANT_FLOOR = 105

        private val PACKAGE_PAT = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
        private val TOP_LEVEL_CLASS_PAT =
            Regex(
                """^(?:(?:public|internal|private|open|abstract|final|sealed)\s+)*class\s+(\w+)\b""",
                RegexOption.MULTILINE,
            )
        private val DYNAMIC_PROPERTY_SOURCE_PAT =
            Regex("""@(?:org\.springframework\.test\.context\.)?DynamicPropertySource\b""")
        private val FORBIDDEN_BEAN_OVERRIDE_SUFFIXES =
            listOf(".MockitoBean", ".MockitoSpyBean", ".MockBean", ".SpyBean")

        /**
         * Dedicated `@SpringBootTest` concrete classes that own private containers,
         * scratch metadata DBs, HTTP/SMTP stubs, `@Import` / `@SpringBootTest(classes = ...)`
         * test configs, `@MockitoSpyBean` overrides, boot-time `LocalAdminSeeder` credentials,
         * temp bootstrap files, per-class managed-lake buckets or non-`RANDOM_PORT` web
         * environments.
         */
        val DEDICATED_CONTEXT_ALLOWLIST: Map<String, String> =
            mapOf(
                "co.datapipelines.integration.ApiKeyMintingTest" to
                    "boot-time LocalAdminSeeder credentials",
                "co.datapipelines.integration.AuditLogRetentionE2eTest" to
                    "boot-time LocalAdminSeeder credentials",
                "co.datapipelines.integration.CsvDownloadRevocationE2eTest" to
                    "@Import(CsvDownloadRevocationE2eTest.HoldConfiguration::class) and two-row result pages",
                "co.datapipelines.integration.DashboardEndUserE2eTest" to
                    "6x @MockitoSpyBean overrides",
                "co.datapipelines.integration.DashboardEndUserHistoryE2eTest" to
                    "owned metadata Postgres (OWN)",
                "co.datapipelines.integration.DashboardLifecycleE2eTest" to
                    "private promotion-target HTTP stub",
                "co.datapipelines.integration.DashboardLookupTransferE2eTest" to
                    "owned metadata Postgres (OWN)",
                "co.datapipelines.integration.DashboardRuntimeE2eTest" to
                    "private promotion-target HTTP stub",
                "co.datapipelines.integration.DatasourceInProcessRegistrationE2eTest" to
                    "temp file-roots directory",
                "co.datapipelines.integration.DatasourceIncarnationE2eTest" to
                    "per-class managed-lake name and S3 bucket",
                "co.datapipelines.integration.DatasourcePoolInvalidationE2eTest" to
                    "owned Redis container",
                "co.datapipelines.integration.DependenciesBlockedStatementE2eTest" to
                    "custom @TestConfiguration BeanPostProcessor (TransactionRecorder) via @SpringBootTest(classes)",
                "co.datapipelines.integration.DependenciesRouteE2eTest" to
                    "private promotion-target closed port and server key",
                "co.datapipelines.integration.DependencyGuardsE2eTest" to
                    "private promotion-target HTTP stub",
                "co.datapipelines.integration.DraftPointerPromotabilityE2eTest" to
                    "private promotion-target HTTP stub",
                "co.datapipelines.integration.EndpointReleaseCascadeE2eTest" to
                    "@Import(EndpointReleaseCascadeE2eTest.FailingAuditConfiguration::class)",
                "co.datapipelines.integration.ExecutionStreamCancelLoadE2eTest" to
                    "owned Redis container",
                "co.datapipelines.integration.FamilyRootsAuditE2eTest" to
                    "@Import(FailingAuditConfiguration::class)",
                "co.datapipelines.integration.FlywayMigrationIntegrationTest" to
                    "webEnvironment=MOCK",
                "co.datapipelines.integration.IdempotentAttachRowOrderE2eTest" to
                    "1x @MockitoSpyBean override",
                "co.datapipelines.integration.LakeEnabledEntryInventoryE2eTest" to
                    "per-class managed-lake name and S3 bucket",
                "co.datapipelines.integration.LakeReferenceIndexE2eTest" to
                    "owned metadata Postgres (sourceDb) and promotion-target receiver",
                "co.datapipelines.integration.LakeRegistryTwoInstanceE2eTest" to
                    "owned Redis container",
                "co.datapipelines.integration.LocalAdminSeedE2eTest" to
                    "boot-time LocalAdminSeeder credentials",
                "co.datapipelines.integration.MailNoticesE2eTest" to
                    "webEnvironment=DEFINED_PORT, Keycloak and GreenMail containers",
                "co.datapipelines.integration.ManagedLakeCompactionE2eTest" to
                    "per-class managed-lake name and S3 bucket",
                "co.datapipelines.integration.ManagedLakeDeliveryE2eTest" to
                    "per-class managed-lake name and S3 bucket",
                "co.datapipelines.integration.ManagedLakeOrderedAppendE2eTest" to
                    "@Import(PublicationFetchFixture::class) and per-class managed-lake bucket",
                "co.datapipelines.integration.ManagedLakeReadsE2eTest" to
                    "scratch metadata DB and private MinIO (ManagedLakeReadsFixture)",
                "co.datapipelines.integration.ManagedLakeWideTextOrderedAppendE2eTest" to
                    "per-class managed-lake name and S3 bucket, and a private OIDC discovery stub",
                "co.datapipelines.integration.MfaKeyRemovalE2eTest" to
                    "scratch metadata DB and multi-version encryption keys",
                "co.datapipelines.integration.OverviewApiE2eTest" to
                    "private promotion-target HTTP stub and server key",
                "co.datapipelines.integration.OverviewSchedulesE2eTest" to
                    "private promotion-target HTTP stub",
                "co.datapipelines.integration.PagesHostDispatchIntegrationTest" to
                    "owned mixed-routing DP Pages host-dispatch context, Redis 7 ACL container, " +
                    "and test-only delivery/preview authority bindings (#1353)",
                "co.datapipelines.integration.ParameterEvaluationHistoryE2eTest" to
                    "private promotion-target HTTP stub and server key",
                "co.datapipelines.integration.ParameterSetFlatListingE2eTest" to
                    "private promotion-target HTTP stub",
                "co.datapipelines.integration.ParameterSetTransferE2eTest" to
                    "owned metadata Postgres (sourceDb)",
                "co.datapipelines.integration.PermissionSeamE2eTest" to
                    "@Import(PermissionSeamE2eTest.SeamConfiguration::class)",
                "co.datapipelines.integration.PipelineCommitDeliveryFailureIntegrationTest" to
                    "@Import(PipelineCommitDeliveryFailureIntegrationTest.FaultyDelivery::class)",
                "co.datapipelines.integration.PipelineCommitResultLossIntegrationTest" to
                    "@Import(PipelineCommitResultLossIntegrationTest.ResultLoss::class)",
                "co.datapipelines.integration.PipelineNameImmutableRaceE2eTest" to
                    "1x @MockitoSpyBean override",
                "co.datapipelines.integration.PromoterLensSweepTest" to
                    "private promotion-target HTTP stub and server key",
                "co.datapipelines.integration.PromotionApiKeyCountIntegrationTest" to
                    "owned metadata Postgres (database) and promotion server key",
                "co.datapipelines.integration.PromotionApiStepReceiveIntegrationTest" to
                    "owned metadata Postgres (database) and promotion server key",
                "co.datapipelines.integration.PromotionLakeTableStatesE2eTest" to
                    "owned metadata Postgres (sourceDb) and promotion forwarder",
                "co.datapipelines.integration.PromotionStepReceiveIntegrationTest" to
                    "owned metadata Postgres (database) and promotion server key",
                "co.datapipelines.integration.ResultRecoveryContractTest" to
                    "@Import(SyntheticReusePolicy::class), owned metadata Postgres and Redis (postgres, redis) and a second server",
                "co.datapipelines.integration.ResultReferencesContractTest" to
                    "@Import(SyntheticReusePolicy::class)",
                "co.datapipelines.integration.SampleDataBootstrapE2eTest" to
                    "temp bootstrap datasources and examples files",
                "co.datapipelines.integration.ScheduleBindingsE2eTest" to
                    "@Import(SchedulerClockTestConfiguration::class)",
                "co.datapipelines.integration.ScheduleNotificationDeliveryE2eTest" to
                    "owned SMTP interposer port",
                "co.datapipelines.integration.ScheduleNotificationMailOffE2eTest" to
                    "owned GreenMail SMTP container",
                "co.datapipelines.integration.ScheduleNotificationSettingsE2eTest" to
                    "private promotion-target HTTP stub",
                "co.datapipelines.integration.SchedulePromoterPagingE2eTest" to
                    "private promotion-target HTTP stub",
                "co.datapipelines.integration.ScheduledRunSurfacesE2eTest" to
                    "private promotion-target HTTP stub",
                "co.datapipelines.integration.TaxiVsRideshareFourEngineE2eTest" to
                    "owned metadata Postgres (metadata), temp examples and staging dirs",
                "co.datapipelines.integration.VisualizationTransferE2eTest" to
                    "owned metadata Postgres (sourceDb)",
                "co.datapipelines.integration.WorkspaceInvitationLocalE2eTest" to
                    "boot-time LocalAdminSeeder credentials",
            )
    }
}
