package co.datapipelines.parameters

import co.datapipelines.parameters.ParametersTestDb.AUTHOR
import co.datapipelines.parameters.ParametersTestDb.WORKSPACE
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * #523 (promotion-tree-walk R7.2, R7.4, O13, R10) — the parameter-set family's step entry against the real schema: the
 * hash proven or refused, ONE name per set, the row created with no pointer, RELEASED versions landed at their exact
 * numbers (a taken number is the import's own `version_taken`), the pointer set once, and the stored-release reads.
 */
class ParameterSetStepIntegrationTest {
    private lateinit var h: ParametersHarness

    @BeforeEach
    fun reset() {
        ParametersTestDb.reset()
        h = ParametersHarness()
    }

    private fun document(name: String = NAME) =
        h.document(ParameterSetFixtures.setJson(ParameterSetFixtures.countryJson(), ParameterSetFixtures.amountJson(), name = name))

    private fun export(
        id: UUID,
        version: Int,
        name: String = NAME,
    ): ParameterSetExport {
        val doc = document(name)
        return ParameterSetExport(id, doc.name, version, null, Instant.parse("2026-11-30T10:15:30Z"), doc.body)
    }

    @Test
    fun `the hash - this deployment's own is answered, a missing or different one is refused with its reason`() {
        val body = document().body
        val actual = h.repository.computeBodyHash(body)

        h.service.stepHash(body, actual) shouldBe actual
        shouldThrow<DatapipelinesException> { h.service.stepHash(body, null) }.details["reason"] shouldBe "body_hash_missing"
        shouldThrow<DatapipelinesException> { h.service.stepHash(body, "not-the-hash") }.let {
            it.code shouldBe ParameterErrorCodes.VERSION_CONFLICT
            it.details["reason"] shouldBe "hash_mismatch"
        }
    }

    @Test
    fun `one name per set - a second name, a stored set's other name and a name another set holds are refused`() {
        val stored = h.create(document()).record
        val fresh = UUID.randomUUID()

        h.service.checkStepName(WORKSPACE, fresh, listOf("acme/sales/new_set", "acme/sales/new_set"))
        h.service.checkStepName(WORKSPACE, stored.id, listOf(NAME))
        shouldThrow<ParameterSetValidationException> { h.service.checkStepName(WORKSPACE, fresh, listOf("acme/a", "acme/b")) }
        shouldThrow<ParameterSetValidationException> { h.service.checkStepName(WORKSPACE, stored.id, listOf("acme/sales/other")) }
        shouldThrow<DatapipelinesException> { h.service.checkStepName(WORKSPACE, fresh, listOf(NAME)) }.code shouldBe
            ParameterErrorCodes.DUPLICATE_NAME
    }

    @Test
    fun `a step lands the row without a pointer, versions at their exact numbers, a taken number, then the pointer once`() {
        val id = UUID.randomUUID()
        h.service.prepareStepRow(WORKSPACE, export(id, 1), AUTHOR)
        h.repository.findStoredReleases(WORKSPACE).shouldBeEmpty()

        h.service.landStepValidated(WORKSPACE, export(id, 1), AUTHOR)
        h.service.landStepValidated(WORKSPACE, export(id, 2), AUTHOR)
        val taken = shouldThrow<DatapipelinesException> { h.service.landStepValidated(WORKSPACE, export(id, 2), AUTHOR) }
        taken.code shouldBe ParameterErrorCodes.VERSION_CONFLICT
        taken.details["reason"] shouldBe "version_taken"
        val unpointed = h.repository.findStoredReleases(WORKSPACE).single()
        unpointed.pointer shouldBe StoredReleaseRow.POINTER_NONE

        h.service.setStepPointer(WORKSPACE, id, 2) shouldBe true
        h.service.setStepPointer(WORKSPACE, id, 1) shouldBe false

        h.repository.findReleasedVersions(WORKSPACE, id).map { it.version } shouldContainExactly listOf(1, 2)
        h.repository.findStoredReleases(WORKSPACE).single().let {
            it.id shouldBe id.toString()
            it.name shouldBe NAME
            it.newestVersion shouldBe 2
            it.pointer shouldBe StoredReleaseRow.POINTER_RELEASE
            it.currentVersion shouldBe 2
        }
        h.repository.findStoredReleases(ParametersTestDb.OTHER_WORKSPACE).shouldBeEmpty()
    }

    @Test
    fun `a step's new row under a name another set holds is the family's duplicate_name`() {
        h.create(document())

        shouldThrow<DatapipelinesException> {
            h.service.prepareStepRow(WORKSPACE, export(UUID.randomUUID(), 1), AUTHOR)
        }.code shouldBe ParameterErrorCodes.DUPLICATE_NAME
    }

    private companion object {
        const val NAME = "acme/sales/region_filters"
    }
}
