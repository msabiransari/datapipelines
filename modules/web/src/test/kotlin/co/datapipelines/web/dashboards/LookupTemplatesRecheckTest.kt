package co.datapipelines.web.dashboards

import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.templates.TemplateRegistry
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateVersion
import co.datapipelines.typesystem.Dialect
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * #1234 — [LookupTemplates.recheck] over a lookup whose templates arrive with an import: while the trial runs, one the
 * import still has to land may be absent; nothing else may, and once it has landed not even that one.
 */
class LookupTemplatesRecheckTest {
    private val workspaceId = UUID.randomUUID()
    private val brought = version("acme/lookup/search.sql", "brought")
    private val held = version("acme/lookup/people.sql", "held")
    private val stored = mutableMapOf(held.id to held)
    private val templates =
        mockk<TemplateRepository> {
            every { lookupVersion(workspaceId, any(), 1) } answers { stored[secondArg<String>()] }
        }
    private val bundle =
        object : TemplateRegistry {
            override fun lookup(
                id: String,
                version: Int,
            ): TemplateVersion? = listOf(brought, held).firstOrNull { it.id == id && it.version == version }

            override fun existsId(id: String): Boolean = true
        }
    private val closure =
        LookupTemplates(templates, workspaceId, requireReleased = true, snapshot = bundle).also { read ->
            listOf(brought, held).forEach { read.lookup(it.id, it.version) }
        }
    private val arriving = setOf(TemplateRef(brought.id, 1))

    @Test
    fun `a template still to land may be absent, and only such a one`() {
        recheck(arriving) shouldBe null
        recheck(emptySet()) shouldBe "absent ${brought.id}"
        stored.remove(held.id)
        recheck(arriving) shouldBe "absent ${held.id}"
    }

    @Test
    fun `one that landed as the same release passes, and as anything else does not`() {
        stored[brought.id] = brought
        recheck(arriving) shouldBe null
        recheck(emptySet()) shouldBe null
        stored[brought.id] = brought.copy(bodyHash = "other")
        recheck(arriving) shouldBe "changed"
        stored[brought.id] = brought.copy(dialect = Dialect.MYSQL)
        recheck(arriving) shouldBe "changed"
        stored[brought.id] = brought.copy(status = PipelineVersionStatus.DRAFT)
        recheck(arriving) shouldBe "absent ${brought.id}"
    }

    /** What the recheck answers: null, `changed`, or the template it found unavailable. */
    private fun recheck(arriving: Set<TemplateRef>): String? =
        closure
            .recheck(
                released = true,
                arriving = arriving,
                unavailable = { ref, _, _ -> ValidationFailure("test", "path", "absent ${ref.id}") },
                changed = { ValidationFailure("test", "path", "changed") },
            )?.message

    private fun version(
        id: String,
        hash: String,
    ): TemplateVersion =
        TemplateVersion(
            id = id,
            version = 1,
            type = TemplateType.SQL,
            dialect = Dialect.POSTGRES,
            isLibrary = true,
            imports = emptyList(),
            body = "SELECT 1",
            createdAt = Instant.EPOCH,
            createdBy = workspaceId,
            bodyHash = hash,
        )
}
