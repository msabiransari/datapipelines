package co.datapipelines.application.oauth

import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.SystemGrantScope
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.authorization.SystemOperation
import co.datapipelines.authorization.SystemSubject
import co.datapipelines.authorization.SystemUseTarget
import co.datapipelines.authorization.WriteChannel
import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.UUID

/** Every use of a System bearer judges its stored grant again on primary (#1239 §A.2/§A.4). Replica A mints, B verifies. */
class SystemGrantVerificationIntegrationTest {
    @Test
    fun `a member's live bearer is verified for the one action it is used for`() {
        SystemOauthWorld().use { world ->
            val bearer = world.memberBearer()
            val grant = world.verify(bearer).shouldBeInstanceOf<SystemGrantVerdict.Active>().grant
            grant.lineage.subject shouldBe
                SystemSubject.Member(world.member, world.last.pin.ceremonyId, 1)
            grant.lineage.workspaceId shouldBe world.workspace
            grant.lineage.role shouldBe "author"
            grant.lineage.scope shouldBe SystemGrantScope.WORKSPACE
            grant.action.action shouldBe SystemOauthWorld.READ
            requireNotNull(grant.session).sid shouldBe world.last.pin.ceremonyId
            requireNotNull(grant.contextFor(world.operation(SystemOauthWorld.READ))).sid shouldBe world.last.pin.ceremonyId
            withClue("another action or workspace than the verified one has no context") {
                grant.contextFor(world.operation(SystemOauthWorld.WRITE)) shouldBe null
                grant.contextFor(world.operation(SystemOauthWorld.READ, world.otherWorkspace)) shouldBe null
            }
        }
    }

    @Test
    fun `a service's bearer stands on its service and key and has no sign-in`() {
        SystemOauthWorld().use { world ->
            val bearer = world.serviceBearer()
            val grant = world.verify(bearer).shouldBeInstanceOf<SystemGrantVerdict.Active>().grant
            grant.session shouldBe null
            grant.lineage.subject
                .shouldBeInstanceOf<SystemSubject.Service>()
                .kid shouldBe SystemOauthWorld.KEY.keyID
            world.owner.update(
                "UPDATE public.oauth_system_service_keys SET state = 'RETIRED', retired_at = now(), revision = 2 WHERE client_id = ?",
                world.service,
            )
            world.verify(bearer) shouldBe SystemGrantVerdict.Refused("client_key_retired")
        }
    }

    @Test
    fun `whatever a bearer stands on refuses it from the moment it ends`() {
        ENDINGS.forEach { (name, end) ->
            SystemOauthWorld().use { world ->
                val bearer = world.memberBearer()
                withClue("before $name") { world.verify(bearer).shouldBeInstanceOf<SystemGrantVerdict.Active>() }
                end(world)
                withClue("after $name") { world.verify(bearer).shouldBeInstanceOf<SystemGrantVerdict.Refused>().reason shouldBe name }
            }
        }
    }

    @Test
    fun `one ended action denies only itself`() {
        SystemOauthWorld().use { world ->
            val bearer = world.memberBearer()
            world.change(world.browser) { it.copy(actions = it.actions.filter { pin -> pin.action == SystemOauthWorld.READ }) }
            world.verify(bearer, SystemOauthWorld.WRITE) shouldBe SystemGrantVerdict.Denied("action_not_approved")
            world.verify(bearer).shouldBeInstanceOf<SystemGrantVerdict.Active>()
            world.owner.update(
                "UPDATE public.oauth_system_origin_authorities SET state = 'ENDED', ended_at = now(), end_cause = 'pin_changed', " +
                    "revision = revision + 1 WHERE ceremony_id = ? AND action = ?",
                world.last.pin.ceremonyId,
                SystemOauthWorld.READ,
            )
            world.verify(bearer) shouldBe SystemGrantVerdict.Denied("originating_authority_ended")
            withClue("the projection approves the action, but not outside the credential's workspace") {
                world.verifier().verify(
                    world.memberBearer(),
                    SystemOauthWorld.RESOURCE,
                    world.target(world.otherWorkspace),
                    SystemOauthWorld.READ,
                ) shouldBe SystemGrantVerdict.Denied("target_outside_workspace")
            }
        }
    }

    @Test
    fun `a bearer is only what its row says, for its one audience`() {
        SystemOauthWorld().use { world ->
            val bearer = world.memberBearer()
            val target = world.target(world.workspace)
            val verifier = world.verifier()
            verifier.verify(bearer, SystemOauthWorld.ENDPOINTS.token, target, SystemOauthWorld.READ) shouldBe
                SystemGrantVerdict.Refused("token_for_another_resource")
            val signature = bearer.substringAfterLast('.')
            val flipped = (if (signature.first() == 'A') 'B' else 'A') + signature.drop(1)
            listOf("", "not-a-jwt", bearer.substringBeforeLast('.') + "." + flipped, world.assertion()).forEach {
                world.verify(it) shouldBe SystemGrantVerdict.Refused("token_not_proven")
            }
            world.owner.update("UPDATE public.oauth_grants SET role = 'viewer' WHERE id = ?", grantIdOf(bearer))
            world.verify(bearer) shouldBe SystemGrantVerdict.Refused("claims_mismatch")
        }
    }

    @Test
    fun `a source that cannot answer is an outage and never a yes`() {
        SystemOauthWorld().use { world ->
            val bearer = world.memberBearer()
            world.access.unavailable = true
            world.verify(bearer) shouldBe SystemGrantVerdict.Unavailable("projection_unavailable")
            world.access.unavailable = false
            world.ownerEpoch = null
            world.verify(bearer) shouldBe SystemGrantVerdict.Unavailable("owner_epoch_unreadable")
            world.ownerEpoch = 1
            listOf(ClientSideVerdict.Closed("closed"), ClientSideVerdict.Unavailable("unreadable")).forEach {
                world.side.verdict = it
                world.verify(bearer).shouldBeInstanceOf<SystemGrantVerdict.Unavailable>()
            }
            world.side.verdict = ClientSideVerdict.Open
            withClue("the side closes while the grant is judged") {
                world.access.onUse = { world.side.verdict = ClientSideVerdict.Closed("closed") }
                world.verify(bearer) shouldBe SystemGrantVerdict.Unavailable("closed")
                world.access.onUse = {}
                world.side.verdict = ClientSideVerdict.Open
            }
            world.verify(bearer).shouldBeInstanceOf<SystemGrantVerdict.Active>()
            SystemOauthFacade
                .grantVerifier(world.specOver(world.fixture.jdbc, world.fixture.txManager, active = false))
                .verify(bearer, SystemOauthWorld.RESOURCE, world.target(world.workspace), SystemOauthWorld.READ) shouldBe
                SystemGrantVerdict.Unavailable(SystemOauthParts.INACTIVE)
        }
    }

    private fun grantIdOf(bearer: String): UUID = UUID.fromString(SignedJWT.parse(bearer).jwtClaimsSet.jwtid)

    private companion object {
        fun SystemOauthWorld.target(workspaceId: UUID) = SystemUseTarget(workspaceId, "dashboard-1", 1, WriteChannel.REST, "dashboard.op")

        fun SystemOauthWorld.verifier() = SystemGrantVerification(replicaB.parts)

        fun SystemOauthWorld.verify(
            bearer: String,
            action: String = SystemOauthWorld.READ,
        ) = verifier().verify(bearer, SystemOauthWorld.RESOURCE, target(workspace), action)

        fun SystemOauthWorld.operation(
            action: String,
            workspaceId: UUID = workspace,
        ) = SystemOperation("dashboard.op", 1, action, "dashboard-1", 1, WriteChannel.REST, workspaceId, "warehouse", "policy", 1)

        /** Each fact a member's bearer stands on: the reason its end is refused with, and how it ends. */
        val ENDINGS: List<Pair<String, (SystemOauthWorld) -> Unit>> =
            listOf(
                "sign_in_not_live" to { w -> w.signOut(w.last) },
                "password_change_due" to
                    { w -> w.owner.update("UPDATE public.users SET must_change_password = TRUE WHERE id = ?", w.member) },
                "client_not_active" to { w ->
                    w.owner.update("UPDATE public.oauth_system_clients SET state = 'DISABLED' WHERE id = ?", w.browser)
                },
                "client_registration_replaced" to { w ->
                    w.owner.update("UPDATE public.oauth_system_clients SET incarnation = 2 WHERE id = ?", w.browser)
                },
                "client_owner_epoch_advanced" to { w -> w.ownerEpoch = 2 },
                "admission_moved" to { w ->
                    w.owner.update("UPDATE public.oauth_system_admissions SET revision = 2 WHERE client_id = ?", w.browser)
                },
                "workspace_membership_ended" to { w ->
                    w.owner.update("DELETE FROM public.workspace_members WHERE workspace_id = ?", w.workspace)
                },
                "workspace_not_active" to { w ->
                    w.owner.update("UPDATE public.workspaces SET deactivated_at = now() WHERE id = ?", w.workspace)
                },
                // A withdrawn key stops proving the signature before the row is even looked for.
                "token_not_proven" to { w ->
                    w.owner.update(
                        "UPDATE public.oauth_signing_keys SET state = 'QUARANTINED', retired_at = now(), retire_cause = 'revoked', " +
                            "private_key_sealed = NULL, encryption_key_version = NULL",
                    )
                },
                "grant_ended" to { w ->
                    w.owner.update("UPDATE public.oauth_grants SET state = 'REVOKED', revoked_at = now() WHERE client_id = ?", w.browser)
                },
            )
    }
}
