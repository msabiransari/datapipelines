package co.datapipelines.application.authority

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.business.BusinessTransitionAdapters
import co.datapipelines.application.registry.BusinessReceiptBook
import co.datapipelines.application.registry.RegistryCommandJoin
import co.datapipelines.application.registry.RegistryReceiptBook
import co.datapipelines.application.registry.RegistryTransitionApplier
import co.datapipelines.application.registry.RegistryTransitionEligibility
import co.datapipelines.application.registry.RegistryTransitionTargetResolver
import co.datapipelines.application.registry.SystemReceiptBook
import co.datapipelines.application.transition.TransitionRepository
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosedAuthority
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionService
import co.datapipelines.authorization.VerifiedTransitionContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/** What a verified transition runtime is assembled around (#1293 round 2, R2-D3). */
class AuthorityTransitionSpec(
    /** The System registry repository; null keeps the System registry out of the runtime (a Business-only test bed). */
    val systemRepository: AuthProviderRepository?,
    /** The Business repositories when Business is on; null keeps every Business table out of the runtime. */
    val business: BusinessRegistryRepositories?,
    /** The metadata template used to recover the immutable command for a pending repeat. */
    val metadataJdbc: NamedParameterJdbcTemplate,
    val digests: WriteAdmissionDigests,
    /** Builds the one transition service and its admission store around the composite adapters. */
    val assemble: (AuthorityTransitionAdapters) -> AssembledAuthority,
)

class BusinessRegistryRepositories(
    val installation: BusinessInstallationRepository,
    val identity: BusinessIdentityRepository,
)

class AssembledAuthority(
    val transitions: TransitionService,
    val admissionStore: WriteAdmissionStore,
)

/** The transition service as the registry and `#1292` see it: absent in production until a lane registers it. */
internal sealed interface AuthorityTransitions {
    data object Inactive : AuthorityTransitions

    class Active(
        val service: TransitionService,
        private val rows: TransitionRepository,
    ) : AuthorityTransitions {
        /** Reconstructs the original begin request. Only the transition service decides its outcome. */
        fun repeatRegistryCommand(
            transitionId: UUID,
            retryId: String,
            targetRef: String,
            context: (UUID?) -> VerifiedTransitionContext,
        ): TransitionOutcome {
            val view =
                rows.findById(transitionId)?.view?.takeIf {
                    it.targetRef == targetRef && it.action == TransitionAction.AUTHORITY_INVALIDATION
                }
            val closure = view?.closedAuthority?.toClosure()
            if (view == null || closure == null) {
                return TransitionOutcome.Rejected(TransitionError.UNAVAILABLE, "transition_unavailable")
            }
            return service.begin(
                TransitionCommand(view.action, retryId, closure, view.expectedRevision, targetRef, view.pins),
                context(view.sid),
            )
        }
    }
}

private const val BINDING_ID_PARTS = 3

private fun ClosedAuthority.toClosure(): ClosureScope.Authority? {
    if (kind != AuthorityKind.BINDING) return ClosureScope.Authority(namespace, kind, id)
    val ids = mutableListOf<String>()
    var offset = 0
    repeat(BINDING_ID_PARTS) {
        val separator = id.indexOf(':', offset)
        val size = if (separator > offset) id.substring(offset, separator).toIntOrNull() else null
        val start = separator + 1
        if (size == null || size !in 1..(id.length - start)) return null
        val end = start + size
        ids.add(id.substring(start, end))
        offset = end + 1
    }
    return ClosureScope.Authority(namespace, kind, ids).takeIf { it.closed() == this }
}

/**
 * The ONE application-level façade over the transition service for the provider and client registries and for
 * `#1292`'s Business runtime (#1293 round 2, R2-D3; exemplars `WriteRecoveryRuntime.inactive()` and
 * `BusinessMetadataRuntime`). `modules/web` declares it by application and auth types only.
 *
 * Production declares [inactive]: every command that ends an authority, and every restore, is refused with
 * `transition_runtime_unavailable` and changes nothing. A test configuration, and later the lane that registers the verified
 * runtime, supplies [active] through the same bean, so the path the tests prove is the path production runs.
 */
class AuthorityTransitionRuntime private constructor(
    /** Fence locking and reopening for restores (#1325). */
    val fences: AuthorityFenceGate,
    internal val transitions: AuthorityTransitions,
    internal val join: RegistryCommandJoin,
    private val adapters: AuthorityTransitionAdapters?,
    private val digests: WriteAdmissionDigests,
) {
    val isActive: Boolean get() = transitions is AuthorityTransitions.Active

    internal fun fenceKey(target: FenceTarget) = digests.fenceKey(target)

    /**
     * For `BusinessMetadataSpec.transitions`: binds `#1292`'s adapters into the one composite and answers the one service.
     * Only the active form has a service to give.
     */
    fun businessTransitions(businessAdapters: BusinessTransitionAdapters): TransitionService {
        val active = checkNotNull(transitions as? AuthorityTransitions.Active) { "The transition runtime is inactive" }
        checkNotNull(adapters).bindBusiness(businessAdapters)
        return active.service
    }

    companion object {
        /** Production's form: no transition service; fences are read, never opened. */
        fun inactive(
            repository: WriteAdmissionRepository,
            digests: WriteAdmissionDigests,
        ): AuthorityTransitionRuntime =
            AuthorityTransitionRuntime(
                ReadOnlyFenceGate(repository, digests),
                AuthorityTransitions.Inactive,
                RegistryCommandJoin(),
                null,
                digests,
            )

        fun active(spec: AuthorityTransitionSpec): AuthorityTransitionRuntime {
            val join = RegistryCommandJoin()
            val books =
                buildMap<String, RegistryReceiptBook> {
                    spec.systemRepository?.let { put(SYSTEM_NAMESPACE, SystemReceiptBook(it)) }
                    spec.business?.let { put(BUSINESS_NAMESPACE, BusinessReceiptBook(it.installation, it.identity)) }
                }
            val adapters =
                AuthorityTransitionAdapters(
                    RegistryTransitionTargetResolver(join),
                    RegistryTransitionEligibility(books),
                    RegistryTransitionApplier(books),
                )
            val assembled = spec.assemble(adapters)
            return AuthorityTransitionRuntime(
                StoreFenceGate(assembled.admissionStore, spec.digests),
                AuthorityTransitions.Active(assembled.transitions, TransitionRepository(spec.metadataJdbc)),
                join,
                adapters,
                spec.digests,
            )
        }

        const val SYSTEM_NAMESPACE = "system"
        const val BUSINESS_NAMESPACE = "business"
    }
}
