package co.datapipelines.integration

import co.datapipelines.auth.business.BusinessAssignmentRestoreBoundary
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessScope
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import java.io.File
import java.util.UUID

/**
 * An installation that Business V5 quarantined and V6 upgraded (#1339, C2-12). The receipts and grants are written by the
 * real ports; the V6 tables are then dropped with their history rows, so that V6 runs its backfill over a V5 image.
 */
internal class RestoreMarkerUpgradeScenario(
    private val harness: BusinessMetadataContractHarness,
    private val database: SharedE2e.SharedPostgresRef,
) {
    private data class Legacy(
        val admin: UUID,
        val scope: BusinessScope,
        val roles: Pair<UUID, UUID>,
        val old: ContractHolder,
        val held: HeldFixture,
        val unordered: UUID,
        val ordered: UUID,
    )

    private val pending = ContractRefusal(BusinessError.CONFLICT, "settlement_pending")

    fun postUpgradeMarkerGoverns() {
        val legacy = harness.openReplica().use(::quarantineOnV5)
        upgradeFromV5(legacy.unordered)
        val scopes = ActivatedScopes(harness)
        harness.onTwoReplicas(ContractBusinessRecovery(scopeObserver = scopes)) { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val peer = BusinessContractScenario(harness, second)
            val between = onlyLegacyMarkers(first, biz, peer, scopes, legacy)

            val quarantine = biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "after the upgrade"), legacy.admin)
            for (replica in listOf(first, second)) {
                replica.latestMarker() shouldBe BusinessAssignmentRestoreBoundary(quarantine.receiptId, quarantine.resultingRevision)
                replica.stageActivation(replica.activationOf(quarantine.receiptId), legacy.held.pair)
                for (superseded in listOf(legacy.unordered, legacy.ordered)) {
                    shouldThrow<IllegalArgumentException> { replica.stageActivation(replica.activationOf(superseded), legacy.held.pair) }
                }
            }
            scopes.activation = second.activationOf(quarantine.receiptId, releaseRevision = 2L)

            peer.refused(between, ContractSender(legacy.admin)) shouldBe pending
            verifyBirthBeforeMarkers(biz, peer, legacy)
            verifyBirthAfterMarker(first, biz, peer, scopes, legacy)
        }
    }

    private fun BusinessContractReplica.latestMarker(): BusinessAssignmentRestoreBoundary? {
        val installation = checkNotNull(repositories.installation.findInstallation()).installationId
        return repositories.grants.assignmentRestore.latest(installation)
    }

    private fun quarantineOnV5(replica: BusinessContractReplica): Legacy {
        val biz = BusinessContractScenario(harness, replica)
        val admin = biz.administrator()
        biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
        val scope = BusinessScope.tenant(biz.tenant(admin))
        val roles = biz.ordinaryRole(admin) to biz.ordinaryRole(admin)
        val old = biz.holder(admin, biz.client(admin), roles.first, scope)
        val held = biz.heldPair(harness, admin, scope, roles)
        val unordered = biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "legacy without an order"), admin)
        val ordered = biz.applied(BusinessAdminCommand.RestoreQuarantine(reason = "legacy with an order"), admin)
        return Legacy(admin, scope, roles, old, held, unordered.receiptId, ordered.receiptId)
    }

    /** Leaves the V5 image, where another receipt claims the revision of [unordered], and lets V6 upgrade it. */
    private fun upgradeFromV5(unordered: UUID) {
        val script = File(harness.root, "modules/app/src/main/resources/db/business-auth/V6__assignment_restore_obligations.sql").readText()
        val tables = Regex("""(?m)^CREATE TABLE (business_auth\.\w+)""").findAll(script).map { it.groupValues[1] }.toList()
        tables.size shouldBe V6_TABLES
        // Business V7 (#1239) sits on top of V6; its documented rollback leaves before V6 does.
        harness.migrator.execute(businessV7Rollback())
        harness.migrator.execute("DROP TABLE ${tables.joinToString()} CASCADE")
        harness.migrator.update(
            "DELETE FROM business_auth.flyway_schema_history WHERE version = '6' OR script = 'R__assignment_restore_downgrade_barrier.sql'",
        ) shouldBe 2
        harness.migrator.update(
            """
            UPDATE business_auth.command_receipts
               SET result_revision = (SELECT result_revision FROM business_auth.command_receipts WHERE id = ?)
             WHERE id = (SELECT id FROM business_auth.command_receipts WHERE command_kind = 'tenant.create' LIMIT 1)
            """.trimIndent(),
            unordered,
        ) shouldBe 1
        harness.migrateBusiness(database)
    }

    private fun businessV7Rollback(): String =
        File(harness.root, "docs/metadata-db.md")
            .readText()
            .substringAfter("<!-- v7-business-rollback:start -->")
            .substringBefore("<!-- v7-business-rollback:end -->")
            .substringAfter("```sql")
            .substringBefore("```")

    /** Round 2's rule, unchanged: the unordered legacy marker governs, and no birth is provably later than it. */
    private fun onlyLegacyMarkers(
        first: BusinessContractReplica,
        biz: BusinessContractScenario,
        peer: BusinessContractScenario,
        scopes: ActivatedScopes,
        legacy: Legacy,
    ): BusinessAdminCommand.GrantAssignment {
        first.latestMarker() shouldBe BusinessAssignmentRestoreBoundary(legacy.unordered, null)
        biz.number("SELECT count(*) FROM business_auth.assignment_restore_boundaries WHERE authorization_revision IS NOT NULL") shouldBe 1L
        biz.text("SELECT count(*)::text FROM business_auth.assignment_births WHERE assignment_id = ?", legacy.old.assignmentId) shouldBe "1"
        scopes.activation = first.activationOf(legacy.unordered)
        val person = biz.human(legacy.admin)
        biz.applied(biz.membership(checkNotNull(legacy.scope.tenantId), person), legacy.admin)
        val grant = biz.grant(person, legacy.roles.first, legacy.scope)
        biz.applied(grant, legacy.admin)
        biz.applied(BusinessAdminCommand.RevokeAssignment(grant.assignmentId, legacy.scope, 2L, "after the upgrade"), legacy.admin)
        val replacement = biz.grant(person, legacy.roles.second, legacy.scope)
        peer.refused(replacement, ContractSender(legacy.admin)) shouldBe pending
        return replacement
    }

    /** Their births precede the governing marker, so an ordinary settlement is not proof for either reader. */
    private fun verifyBirthBeforeMarkers(
        biz: BusinessContractScenario,
        peer: BusinessContractScenario,
        legacy: Legacy,
    ) {
        val revoke = BusinessAdminCommand.RevokeAssignment(legacy.old.assignmentId, legacy.scope, 2L, "ordinary close")
        biz.applied(revoke, legacy.admin)
        peer.refused(biz.grant(legacy.old.id, legacy.roles.second, legacy.scope), ContractSender(legacy.admin)) shouldBe pending

        biz.applied(legacy.held.revokeFirst(), legacy.admin)
        biz.sweep()
        biz.holdMembersOf(legacy.held.pair.principalId) shouldBe 3L
        biz.holdReleasesOf(legacy.held.pair.principalId) shouldBe 0L
    }

    /** Both readers accept the ordinary F02 settlement of a grant made after the post-upgrade quarantine. */
    private fun verifyBirthAfterMarker(
        first: BusinessContractReplica,
        biz: BusinessContractScenario,
        peer: BusinessContractScenario,
        scopes: ActivatedScopes,
        legacy: Legacy,
    ) {
        val person = biz.human(legacy.admin)
        biz.applied(biz.membership(checkNotNull(legacy.scope.tenantId), person), legacy.admin)
        val grant = biz.grant(person, legacy.roles.first, legacy.scope)
        biz.applied(grant, legacy.admin)
        biz.applied(BusinessAdminCommand.RevokeAssignment(grant.assignmentId, legacy.scope, 2L, "ordinary close"), legacy.admin)
        peer.applied(biz.grant(person, legacy.roles.second, legacy.scope), legacy.admin)

        val held = biz.heldPair(harness, legacy.admin, legacy.scope, legacy.roles)
        biz.applied(held.revokeFirst(), legacy.admin)
        biz.holdMembersOf(held.pair.principalId) shouldBe 3L
        first.stageActivation(checkNotNull(scopes.activation), held.pair)
        biz.sweep()
        biz.holdMembersOf(held.pair.principalId) shouldBe 0L
        biz.holdReleasesOf(held.pair.principalId) shouldBe 1L
    }

    private companion object {
        const val V6_TABLES = 8
    }
}
