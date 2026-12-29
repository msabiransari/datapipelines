package co.datapipelines.pages.store

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.sql.Connection
import java.util.UUID

/** What has to hold for every witness and archive: capture, loss, restore, and only then evidence. */
internal class RecoveryScenarios(
    private val recovery: RecoveryRig,
) {
    private val rig = recovery.rig
    private val workspace = recovery.workspace

    /** A bound workspace across a base, a continuation with writes and a continuation without any. */
    fun boundHistory() {
        recovery.enroll()
        workspace.open()
        recovery.bind()
        workspace.publish()
        val base = succeed(recovery.backup("base"))
        succeed(recovery.backup("base")) shouldBe base
        workspace.publish()
        succeed(recovery.backup("written", previous = "base"))
        succeed(recovery.backup("quiet", previous = "written"))
        requireCoverage()

        val source = recovery.rows()
        source.getValue("content_record_revisions").size shouldBe 2
        succeed(recovery.hold())
        recovery.restore("base", "written", "quiet")
        recovery.rows() shouldBe source

        refusesEveryOtherStory()
        val omitted = succeed(recovery.evidence("quiet"))
        recovery.reports() shouldBe 1
        val exact = succeed(recovery.evidence("quiet", listOf(rig.binding)))
        exact shouldBe omitted
        recovery.reports() shouldBe 1
    }

    /** The binding ends before the failure. Its signed receipts carry it, so nothing contacts its server again. */
    fun detachedHistory() {
        recovery.enroll()
        workspace.open()
        recovery.bind()
        workspace.publish()
        succeed(recovery.backup("base"))
        workspace.detach()
        succeed(recovery.backup("detached", previous = "base"))
        val source = recovery.rows(bound = false)
        succeed(recovery.hold())
        recovery.restore("base", "detached")
        recovery.rows(bound = false) shouldBe source

        val contacts = rig.contentEndpoint.connections
        refused(recovery.evidence("base"))
        refused(recovery.evidence("detached", listOf(UUID.randomUUID())))
        val omitted = succeed(recovery.evidence("detached"))
        succeed(recovery.evidence("detached", listOf(rig.binding))) shouldBe omitted
        recovery.reports() shouldBe 1
        rig.contentEndpoint.connections shouldBe contacts
    }

    /** No content store was ever bound, and the first operation is still the only one. */
    fun metadataOnlyHistory() {
        recovery.enroll()
        workspace.open()
        succeed(recovery.backup("base"))
        recovery.payload("base").participants.map { it.role } shouldBe listOf("metadata")
        val source = recovery.rows(bound = false)
        succeed(recovery.hold())
        recovery.restore("base")
        recovery.rows(bound = false) shouldBe source

        refused(recovery.evidence("base", listOf(rig.binding)))
        succeed(recovery.evidence("base"))
        recovery.reports() shouldBe 1
    }

    private fun requireCoverage() {
        val (base, written, quiet) = listOf("base", "written", "quiet").map(recovery::payload)
        base.participants.map { it.role } shouldBe listOf("content", "metadata")
        listOf(base, written).flatMap { it.participants }.forEach { part ->
            Lsn.parse(part.endLsn) shouldBeGreaterThan Lsn.parse(part.startLsn)
            part.receipts.shouldNotBeNull()
        }
        quiet.participants.forEach { it.receipts shouldBe null }
        val versioned =
            rig.fx.profilePath
                .toFile()
                .readText()
                .contains("\"object\"")
        (base.participants + written.participants).flatMap { it.objects }.forEach { (it.versionId != null) shouldBe versioned }
        base.participants.zip(written.participants).forEach { (from, to) -> to.startLsn shouldBe from.endLsn }
    }

    private fun refusesEveryOtherStory() {
        refused(recovery.evidence("base"))
        refused(recovery.evidence("quiet", listOf(rig.binding, UUID.randomUUID())))
        refused(recovery.evidence("quiet", listOf(UUID.randomUUID())))
        refused(recovery.evidence("quiet", listOf(rig.binding, rig.binding)))
        val records = "\"${rig.schema}\".content_records"
        tampered(recovery::content, "UPDATE $records SET published_revision = 1", "UPDATE $records SET published_revision = 2")
        val design = workspace.design
        listOf("page_versions" to design.page, "shape_versions" to design.shape, "shape_versions" to design.nested).forEach { (table, id) ->
            val change = "UPDATE public.$table SET body_json = body_json"
            tampered(recovery::metadata, "$change || '{\"x\": 1}' WHERE object_id = '$id'", "$change - 'x' WHERE object_id = '$id'")
        }
        recovery.reports() shouldBe 0
    }

    /** Changes one restored row and nothing about its marker, then puts it back. */
    private fun tampered(
        connect: () -> Connection,
        change: String,
        undo: String,
    ) {
        update(connect, change)
        refused(recovery.evidence("quiet"))
        update(connect, undo)
    }

    private fun update(
        connect: () -> Connection,
        sql: String,
    ) = connect().use { db -> db.createStatement().use { it.executeUpdate(sql) } shouldBeGreaterThan 0 }

    private fun succeed(result: CliResult): CliResult {
        result.stderr shouldBe ""
        result.exitCode shouldBe 0
        return result
    }

    private fun refused(result: CliResult) {
        result.stderr.trim() shouldBe """{"code":"page.recovery_hold"}"""
        result.exitCode shouldBe 1
        result.stdout
            .lines()
            .filter { it.isNotBlank() }
            .shouldBeEmpty()
    }
}
