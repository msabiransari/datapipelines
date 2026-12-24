package co.datapipelines.application.registry

import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * #1338 for #1298: an entry end is settled only on its whole recorded evidence. Each case ends one entry through the real
 * command, then changes one stored part of that end; nothing but the changed part can explain a different answer.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryClosureEvidenceIntegrationTest {
    private val rig = RegistryRig()

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `an end with its applied receipt, completed transition and own closed fence is settled`() {
        val world = EntryWorld(rig)
        val end = world.ended("good")

        val recorded = inspect(end).shouldBeInstanceOf<ClosureEvidence.Recorded>()
        recorded.settled shouldBe true
        recorded.transitionId shouldBe end.transitionId
        recorded.closedFenceEpochs shouldBe mapOf(hex(end.fenceKey) to rig.fence(end.fence).epoch)
        recorded.affectedDecisionIds shouldBe emptyList()
    }

    @Test
    fun `a pending receipt or a pending transition with everything else present is recorded and not settled`() {
        val world = EntryWorld(rig)
        val receipt = world.ended("receipt")
        change(receipt, "UPDATE business_auth.command_receipts SET state = 'PENDING' WHERE transition_id = ?")
        val transition = world.ended("transition")
        change(transition, PENDING_TRANSITION)
        val both = world.ended("both")
        change(both, "UPDATE business_auth.command_receipts SET state = 'PENDING' WHERE transition_id = ?")
        change(both, PENDING_TRANSITION)

        listOf(receipt, transition, both).forEach { end ->
            withClue(end.name) {
                val recorded = inspect(end).shouldBeInstanceOf<ClosureEvidence.Recorded>()
                recorded.settled shouldBe false
                recorded.transitionId shouldBe end.transitionId
            }
        }
    }

    @Test
    fun `a missing, duplicate or contradictory part leaves the closure unproven, whether the transition completed or waits`() {
        val world = EntryWorld(rig)
        val sibling = world.pair("sibling")
        val siblingFence = rig.bed.digests.fenceKey(WriteFenceTargets.entryBinding(NS, sibling.entry.entryId.toString()))
        rig.bed.admissionStore.provisionFences(listOf(siblingFence))
        val parts =
            linkedMapOf<String, (End) -> Any>(
                "no receipt" to { change(it, "DELETE FROM business_auth.command_receipts WHERE transition_id = ?") },
                "two receipts" to { duplicateReceipt(it) },
                "rejected receipt" to
                    { change(it, "UPDATE business_auth.command_receipts SET state = 'REJECTED' WHERE transition_id = ?") },
                "receipt of another command" to {
                    change(it, "UPDATE business_auth.command_receipts SET command_kind = 'client.update' WHERE transition_id = ?")
                },
                "receipt of another revision" to {
                    change(it, "UPDATE business_auth.command_receipts SET result_revision = 9 WHERE transition_id = ?")
                },
                "transition of another command" to {
                    change(it, "UPDATE public.write_transitions SET target_ref = 'registry:client_entry.end:other' WHERE transition_id = ?")
                },
                "entry fence missing" to { change(it, "DELETE FROM public.write_transition_fences WHERE transition_id = ?") },
                "only another entry's fence" to {
                    rig.bed.migrator.update(
                        "UPDATE public.write_transition_fences SET fence_key = ? WHERE transition_id = ?",
                        siblingFence.bytes(),
                        it.transitionId,
                    )
                },
                "recorded epoch differs" to {
                    change(it, "UPDATE public.write_transition_fences SET advanced_epoch = advanced_epoch + 1 WHERE transition_id = ?")
                },
                "fence epoch differs" to {
                    rig.bed.migrator.update("UPDATE public.write_fences SET epoch = epoch + 1 WHERE fence_key = ?", it.fenceKey)
                },
                "fence open again" to {
                    rig.bed.migrator.update(
                        "UPDATE public.write_fences SET closed = false, transition_id = NULL WHERE fence_key = ?",
                        it.fenceKey,
                    )
                },
            )
        var index = 0
        // Every case reports its own answer, so a reader that skips one part names exactly the cases it gets wrong.
        assertSoftly {
            parts.forEach { (name, plant) ->
                listOf(false, true).forEach { waiting ->
                    val end = world.ended("part-${index++}")
                    withClue("$name, waiting=$waiting") {
                        inspect(end).shouldBeInstanceOf<ClosureEvidence.Recorded>().settled shouldBe true
                        if (waiting) change(end, PENDING_TRANSITION)
                        plant(end)
                        inspect(end) shouldBe UNPROVEN
                    }
                }
            }
        }
    }

    @Test
    fun `a transition that failed or was terminated proves no closure`() {
        val world = EntryWorld(rig)
        listOf("failed", "terminated").forEach { state ->
            val end = world.ended(state)
            change(
                end,
                "UPDATE public.write_transitions SET state = '$state', active_revision = expected_revision WHERE transition_id = ?",
            )
            withClue(state) { inspect(end) shouldBe UNPROVEN }
        }
    }

    private fun inspect(end: End): ClosureEvidence =
        rig.business.entryClosure
            .shouldNotBeNull()
            .inspect(end.entryId, end.revision)

    private fun change(
        end: End,
        sql: String,
    ) {
        rig.bed.migrator.update(sql, end.transitionId) shouldBe 1
    }

    /** A second receipt of the same stored result, under its own id and command identity. */
    private fun duplicateReceipt(end: End) {
        rig.bed.migrator.update(
            """
            INSERT INTO business_auth.command_receipts (id, command_identity_key, caller_principal_id, client_id, actor_principal_id,
                scope, tenant_id, command_kind, request_digest, state, transition_id, result_ref, result_revision, correlation_id)
            SELECT ?, ?, caller_principal_id, client_id, actor_principal_id, scope, tenant_id, command_kind, request_digest, state,
                   transition_id, result_ref, result_revision, correlation_id
              FROM business_auth.command_receipts WHERE transition_id = ?
            """,
            UUID.randomUUID(),
            RegistryDigests.sha256Hex(end.name),
            end.transitionId,
        ) shouldBe 1
    }

    private fun EntryWorld.ended(name: String): End {
        val pair = pair(name)
        val view =
            rig.entries
                .end(operator, pair.entry)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientEntryView>>()
                .value
        val transition =
            rig.text(
                "SELECT transition_id::text FROM business_auth.command_receipts WHERE result_ref LIKE ?",
                "%:${view.entryId}:ENDED:${view.entryRevision}",
            )
        return End(name, view.entryId, view.entryRevision, UUID.fromString(transition.shouldNotBeNull()))
    }

    private inner class End(
        val name: String,
        val entryId: UUID,
        val revision: Long,
        val transitionId: UUID,
    ) {
        val fence = WriteFenceTargets.entryBinding(NS, entryId.toString())
        val fenceKey: ByteArray =
            rig.bed.digests
                .fenceKey(fence)
                .bytes()
    }

    private fun hex(key: ByteArray): String = key.joinToString("") { "%02x".format(it) }

    private companion object {
        const val NS = "business"
        const val PENDING_TRANSITION =
            "UPDATE public.write_transitions SET state = 'pending', completed_at = NULL, active_revision = expected_revision " +
                "WHERE transition_id = ?"
        val UNPROVEN = ClosureEvidence.Unavailable("closure_unproven")
    }
}
