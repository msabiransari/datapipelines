package co.datapipelines.web.config

import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.EditorialShape
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.RecordBindingQuery
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordService
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.ScopedActor
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.HexFormat
import java.util.UUID

/**
 * Disposable PostgreSQL content-store calibration probe for the booted browser application's
 * live [RecordService] bean (B 511/514, I 346, Gate 123). Exercises real write, working-read,
 * and restricted-reader published-read boundaries without ever incrementing counters manually.
 */
class PagesEditorialBoundaryProbe private constructor(
    private val jdbcUrl: String,
    private val adminUser: String,
    private val adminPass: String,
    private val schema: String,
    private val readerRole: String,
    private val writerRole: String,
    private val siteId: UUID,
    private val shape: EditorialShape,
) : AutoCloseable {
    /** Executes a real live published read on [recordService] within [maxRows] using the restricted reader login. */
    fun readLivePublished(
        recordService: RecordService,
        maxRows: Int,
    ): Int {
        val presentation = PagesPresentations.productionDefault(null)
        return DriverManager.getConnection(jdbcUrl, readerRole, ROLE_PASSWORD).use { db ->
            db.autoCommit = false
            db.isReadOnly = true
            try {
                val query =
                    RecordBindingQuery(
                        siteId = siteId,
                        recordType = "faq",
                        shape = shape,
                        fields = listOf("question", "answer"),
                        many = true,
                        required = true,
                        maxRows = maxRows,
                    )
                val result = recordService.readPublished(db, schema, query, presentation)
                db.rollback()
                result.rows.size
            } finally {
                runCatching { db.rollback() }
            }
        }
    }

    override fun close() {
        DriverManager.getConnection(jdbcUrl, adminUser, adminPass).use { db ->
            db.createStatement().use { st ->
                runCatching { st.execute("""DROP SCHEMA IF EXISTS "$schema" CASCADE""") }
                for (role in listOf(readerRole, writerRole)) {
                    runCatching { st.execute("""DROP OWNED BY "$role" CASCADE""") }
                    runCatching { st.execute("""DROP ROLE IF EXISTS "$role"""") }
                }
            }
        }
    }

    companion object {
        private const val ROLE_PASSWORD = "p"
        private const val SCHEMA_SUFFIX_LEN = 8
        private const val SHAPE_JSON =
            """{"name":"SampleEntry","fields":[""" +
                """{"id":"question","label":"Question","type":"STRING","nullable":false},""" +
                """{"id":"answer","label":"Answer","type":"STRING","nullable":false}],""" +
                """"projections":{"public":["question","answer"],"editor":["question","answer"]}}"""

        /**
         * Provisions a disposable content schema, drives real [RecordService.execute] (Create + Publish),
         * [RecordService.readWorkingPreview], and [RecordService.readPublished] on [recordService], verifies
         * every counter observed a real call (`> 0`), and resets all three counters to `0`.
         */
        @JvmStatic
        @Suppress("LongParameterList")
        fun calibrateAndReset(
            recordService: RecordService,
            jdbcUrl: String,
            adminUser: String,
            adminPass: String,
            installSql: String,
        ): PagesEditorialBoundaryProbe {
            val suffix =
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(SCHEMA_SUFFIX_LEN)
            val schema = "cs_brw_$suffix"
            val readerRole = "dp_r_brw_$suffix"
            val writerRole = "dp_w_brw_$suffix"
            val workspaceId = UUID.randomUUID()
            val bindingId = UUID.randomUUID()
            val siteId = UUID.randomUUID()
            provisionSchema(jdbcUrl, adminUser, adminPass, installSql, schema, readerRole, writerRole, workspaceId, bindingId)

            val presentation = PagesPresentations.productionDefault(null)
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(SHAPE_JSON.toByteArray()))
            val pin = RecordShapePin(UUID.randomUUID(), 1, "SampleEntry", digest)
            val shape = EditorialValidation.decodeShape(pin, SHAPE_JSON.toByteArray(), presentation)
            val probe = PagesEditorialBoundaryProbe(jdbcUrl, adminUser, adminPass, schema, readerRole, writerRole, siteId, shape)
            val calibrated =
                runCatching {
                    recordService.counters.reset()
                    executeCalibrationCalls(recordService, probe, workspaceId, bindingId, siteId, shape, presentation)
                    check(recordService.counters.writes.get() > 0L) { "Calibration expected writes > 0 from real RecordService.execute" }
                    check(recordService.counters.workingReads.get() > 0L) {
                        "Calibration expected workingReads > 0 from real RecordService.readWorkingPreview"
                    }
                    check(recordService.counters.publishedReads.get() > 0L) {
                        "Calibration expected publishedReads > 0 from real RecordService.readPublished"
                    }
                    recordService.counters.reset()
                    probe
                }
            calibrated.onFailure { runCatching { probe.close() } }
            return calibrated.getOrThrow()
        }

        @Suppress("LongParameterList")
        private fun provisionSchema(
            jdbcUrl: String,
            adminUser: String,
            adminPass: String,
            installSql: String,
            schema: String,
            readerRole: String,
            writerRole: String,
            workspaceId: UUID,
            bindingId: UUID,
        ) {
            val checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(installSql.toByteArray()))
            val rendered =
                installSql
                    .replace("\${contentSchema}", schema)
                    .replace("\${readerRole}", readerRole)
                    .replace("\${writerRole}", writerRole)
                    .replace("\${workspaceId}", workspaceId.toString())
                    .replace("\${bindingId}", bindingId.toString())
                    .replace("\${schemaChecksum}", checksum)
            DriverManager.getConnection(jdbcUrl, adminUser, adminPass).use { db ->
                db.createStatement().use { st ->
                    st.execute("""CREATE ROLE "$readerRole" LOGIN PASSWORD '$ROLE_PASSWORD'""")
                    st.execute("""CREATE ROLE "$writerRole" LOGIN PASSWORD '$ROLE_PASSWORD'""")
                    st.execute(rendered)
                }
            }
        }

        @Suppress("LongParameterList")
        private fun executeCalibrationCalls(
            recordService: RecordService,
            probe: PagesEditorialBoundaryProbe,
            workspaceId: UUID,
            bindingId: UUID,
            siteId: UUID,
            shape: EditorialShape,
            presentation: co.datapipelines.pages.PagesPresentation,
        ) {
            val actor =
                ScopedActor(
                    workspaceId = workspaceId,
                    siteId = siteId,
                    recordType = "faq",
                    stableActor = "browser-cal",
                    channelActorRevision = EditorialLimits.SESSION_CHANNEL_ACTOR_REVISION,
                    capabilities = setOf(EditorialCapability.READ, EditorialCapability.EDIT, EditorialCapability.PUBLISH),
                    interactiveHuman = true,
                )
            DriverManager.getConnection(probe.jdbcUrl, probe.writerRole, ROLE_PASSWORD).use { db ->
                db.autoCommit = false
                try {
                    val ctx =
                        RecordService.WriteContext(
                            db = db,
                            schema = probe.schema,
                            bindingId = bindingId,
                            activeShape = shape,
                            shapeLoader = { _, _ -> shape },
                            exposedReaders = emptyList(),
                            presentation = presentation,
                        )
                    val created =
                        recordService.execute(
                            actor,
                            RecordCommand.Create("cal-1", shape.pin, mapOf("question" to "Cal Q", "answer" to "Cal A"), "k-cal"),
                            ctx,
                        ) as RecordService.ExecutionOutcome.Applied
                    recordService.execute(actor, RecordCommand.Publish(created.receipt.id, 1L), ctx)
                    db.commit()
                    val previewQ =
                        RecordBindingQuery(siteId, "faq", shape, listOf("question", "answer"), many = true, required = true)
                    recordService.readWorkingPreview(actor, db, probe.schema, previewQ, presentation, shape, { _, _ -> shape })
                    db.rollback()
                } finally {
                    runCatching { db.rollback() }
                }
            }
            check(probe.readLivePublished(recordService, maxRows = 10) == 1) { "Calibration live published read returned 0 rows" }
        }
    }
}
