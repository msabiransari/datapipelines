package co.datapipelines.pages.store

import io.kotest.matchers.shouldBe
import java.util.UUID

/** What an exhausted CLI allowance means for the installed commands: refused before the first contact, then admitted. */
internal class AllowanceScenarios(
    private val recovery: RecoveryRig,
) {
    private val rig = recovery.rig

    /** With both CLI grants of a primary held, a third command opens nothing. One release admits it. */
    fun exhaustedAllowance() {
        rig.enroll()
        recovery.workspace.open()
        val environment = rig.fx.environment
        val socket = environment.remove("DP_PAGES_PERMIT_SOCKET")
        val before = contacts()
        try {
            environment["DP_PAGES_PERMIT_CONTROL_DIR"] =
                rig.fx.root
                    .resolve("permits")
                    .toString()
            val refused = rig.migrateVirgin()
            refused.exitCode shouldBe 1
            refused.stderr.trim() shouldBe """{"code":"page.unavailable"}"""
            contacts() shouldBe before
        } finally {
            environment.remove("DP_PAGES_PERMIT_CONTROL_DIR")
            environment["DP_PAGES_PERMIT_SOCKET"] = requireNotNull(socket)
        }
        admittedAfterRelease(rig.contentSource) { rig.migrateVirgin() }
        rig.repin()
        recovery.workspace.attach()

        recovery.custodian.start()
        recovery.custodian.awaitActive()
        listOf(rig.contentSource, rig.metadataSource).forEachIndexed { index, source ->
            // A running custodian has contacts of its own, so none may be counted beside the refused command's.
            recovery.custodian.stop()
            admittedAfterRelease(source, recovery.custodian::start) { recovery.backup("base-$index") }
        }
        recovery.custodian.awaitActive()
        admittedAfterRelease(rig.contentSource) { recovery.backup("continued", previous = "base-1") }
    }

    private fun admittedAfterRelease(
        source: String,
        beforeRetry: () -> Unit = {},
        command: () -> CliResult,
    ) {
        val held = (1..CLI_ALLOWANCE).map { rig.permits.acquireCli(source, UUID.randomUUID(), "held-$it") }
        val contacts = contacts()
        val third = command()
        third.exitCode shouldBe 1
        third.stdout shouldBe ""
        third.stderr.trim() shouldBe """{"code":"page.unavailable"}"""
        if (!recovery.custodian.alive) contacts() shouldBe contacts

        rig.permits.release(source, held.first().grantId) shouldBe true
        beforeRetry()
        val admitted = command()
        admitted.stderr shouldBe ""
        admitted.exitCode shouldBe 0
        rig.permits.release(source, held.last().grantId) shouldBe true
        var remaining = emptyList<PermitGrant>()
        recovery.custodian.await("all ordinary grants returned") {
            remaining =
                rig.permits
                    .read(source)
                    .activeGrants
                    .filter { it.kind != PermitKind.RECEIVER }
            remaining.isEmpty()
        }
        remaining.size shouldBe 0
    }

    private fun contacts() = listOf(rig.contentEndpoint.connections, rig.metadataEndpoint.connections)

    private companion object {
        const val CLI_ALLOWANCE = 2
    }
}
