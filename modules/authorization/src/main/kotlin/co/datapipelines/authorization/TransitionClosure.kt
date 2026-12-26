package co.datapipelines.authorization

import java.util.UUID

/** The authority kinds an [ClosureScope.Authority] invalidates across every matching device. */
enum class AuthorityKind(
    val wire: String,
) {
    PRINCIPAL("principal"),
    GRANT("grant"),
    CLIENT("client"),
    BINDING("binding"),

    /** An upstream identity provider: every write whose authority was learned from it, whoever the principal is. */
    UPSTREAM("upstream"),

    /** One shared System approval of an exact origin and return (#1338); closed only by a System super admin. */
    ENTRY_APPROVAL("entry_approval"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(AuthorityKind::wire)

        fun fromWire(value: String): AuthorityKind = requireNotNull(BY_WIRE[value]) { "Unsupported authority kind: $value" }
    }
}

/**
 * One exact affected binding of a reduction: a grant's use of an operation on a resource, at the pinned revision.
 * The optional [scope], [tenantId] and [workspaceId] pins (#1286 D2, #1298) bind the declared owning scope into the
 * command digest and structural pre-check before [TransitionTargetResolver.resolveReduction] verifies it on primary.
 */
data class ReductionBinding(
    val grantId: String,
    val operationId: String,
    val resourceId: String,
    val revision: Long = 1L,
    val roleId: String? = null,
    val policyId: String? = null,
    val scope: WriteScopeKind? = null,
    val tenantId: String? = null,
    val workspaceId: String? = null,
) {
    init {
        require(grantId.isNotBlank() && operationId.isNotBlank() && resourceId.isNotBlank()) { "Reduction binding ids must not be blank" }
        require(listOfNotNull(roleId, policyId).all { it.isNotBlank() }) { "Reduction binding pins must not be blank" }
        require(revision >= 1L) { "Reduction binding revision must be positive" }
        require(scopeTargetsValid()) { "Invalid reduction binding scope targets" }
    }

    private fun scopeTargetsValid(): Boolean =
        when (scope) {
            null, WriteScopeKind.BUSINESS, WriteScopeKind.SYSTEM -> tenantId == null && workspaceId == null
            WriteScopeKind.TENANT -> !tenantId.isNullOrBlank() && workspaceId == null
            WriteScopeKind.WORKSPACE -> !workspaceId.isNullOrBlank() && tenantId == null
        }

    fun fenceTarget(namespace: String): FenceTarget = WriteFenceTargets.operationBinding(namespace, grantId, operationId, resourceId)
}

/** The authority an administrator's transition closed, as persisted on its row. */
data class ClosedAuthority(
    val namespace: String,
    val kind: AuthorityKind,
    val id: String,
)

/**
 * What a transition closes. A session closes one device; an authority closes every device of that principal, grant,
 * client, binding or upstream provider, including the subject, caller, delegator and actor roles of a principal; a reduction closes the
 * exact affected bindings. Unaffected sessions, tenants, principals and System access keep working.
 */
sealed interface ClosureScope {
    fun fenceTargets(namespace: String): Set<FenceTarget>

    data class Session(
        val sid: UUID,
    ) : ClosureScope {
        override fun fenceTargets(namespace: String): Set<FenceTarget> = setOf(WriteFenceTargets.session(namespace, sid))
    }

    /** [ids] is one id, or grant, operation and resource for a [AuthorityKind.BINDING]. */
    data class Authority(
        val namespace: String,
        val kind: AuthorityKind,
        val ids: List<String>,
    ) : ClosureScope {
        /** A single-id authority; a binding has three ids and is refused here. */
        constructor(namespace: String, kind: AuthorityKind, id: String) : this(namespace, kind, listOf(id))

        init {
            require(namespace.isNotBlank() && ids.all { it.isNotBlank() }) { "Authority scope requires namespace and id" }
            require(ids.size == if (kind == AuthorityKind.BINDING) BINDING_PARTS else 1) { "Wrong number of ids for ${kind.wire}" }
            require(namespace.encodeToByteArray().size <= MAX_NAMESPACE_BYTES) { "Authority namespace is too long" }
            require(closed().id.encodeToByteArray().size <= MAX_ID_BYTES) { "Authority id is too long" }
        }

        /** The persisted identity; a binding's parts are length-prefixed so that no two bindings share one text. */
        fun closed(): ClosedAuthority =
            ClosedAuthority(
                namespace,
                kind,
                if (kind == AuthorityKind.BINDING) ids.joinToString("|") { "${it.length}:$it" } else ids.single(),
            )

        /** The authority names its own namespace; the caller's namespace is checked before this is ever asked. */
        override fun fenceTargets(namespace: String): Set<FenceTarget> {
            val id = ids.first()
            return when (kind) {
                AuthorityKind.PRINCIPAL -> {
                    setOf(
                        WriteFenceTargets.principal(this.namespace, id),
                        WriteFenceTargets.actor(this.namespace, id),
                        WriteFenceTargets.delegation(this.namespace, id),
                    )
                }

                AuthorityKind.GRANT -> {
                    setOf(WriteFenceTargets.grant(this.namespace, id))
                }

                AuthorityKind.CLIENT -> {
                    setOf(WriteFenceTargets.client(this.namespace, id))
                }

                AuthorityKind.BINDING -> {
                    setOf(WriteFenceTargets.operationBinding(this.namespace, id, ids[1], ids[2]))
                }

                AuthorityKind.UPSTREAM -> {
                    setOf(WriteFenceTargets.upstreamAuthority(this.namespace, id))
                }

                AuthorityKind.ENTRY_APPROVAL -> {
                    setOf(WriteFenceTargets.entryApproval(id))
                }
            }
        }

        companion object {
            const val MAX_NAMESPACE_BYTES = 256
            const val MAX_ID_BYTES = 512
            private const val BINDING_PARTS = 3

            fun binding(
                namespace: String,
                grantId: String,
                operationId: String,
                resourceId: String,
            ): Authority = Authority(namespace, AuthorityKind.BINDING, listOf(grantId, operationId, resourceId))

            fun providerBinding(
                namespace: String,
                providerId: UUID,
                clientId: UUID,
                audience: String,
            ): Authority = binding(namespace, "provider_binding:$providerId", clientId.toString(), audience)

            /** The closure of one exact identity link; the counterpart of [WriteFenceTargets.identityLink]. */
            fun identityLink(
                namespace: String,
                providerId: UUID,
                linkId: UUID,
            ): Authority =
                binding(
                    namespace,
                    "${WriteFenceTargets.IDENTITY_LINK_OPERATION}:$providerId",
                    linkId.toString(),
                    WriteFenceTargets.SIGN_IN_RESOURCE,
                )

            fun serviceKey(
                namespace: String,
                clientId: UUID,
                kid: String,
            ): Authority = binding(namespace, "service_key", clientId.toString(), kid)

            /** The closure of one approved backend operation; the counterpart of [WriteFenceTargets.delegatedOperation]. */
            fun delegatedOperation(
                namespace: String,
                delegationClientId: UUID,
                operationGrantId: UUID,
            ): Authority =
                binding(namespace, WriteFenceTargets.DELEGATED_OPERATION, delegationClientId.toString(), operationGrantId.toString())

            fun clientAdmission(
                namespace: String,
                clientId: UUID,
                principalId: UUID,
                audience: String,
            ): Authority = binding(namespace, "client_admission:$clientId", principalId.toString(), audience)

            fun admissionScope(
                namespace: String,
                admissionId: UUID,
                scope: BusinessScope,
            ): Authority = binding(namespace, "admission_scope", admissionId.toString(), WriteFenceTargets.scopeKey(scope))

            fun clientAudience(
                namespace: String,
                clientId: UUID,
                audience: String,
            ): Authority = binding(namespace, "client_audience:$clientId", clientId.toString(), audience)

            fun clientRedirect(
                namespace: String,
                clientId: UUID,
                uriSha256Hex: String,
            ): Authority = binding(namespace, "client_redirect:$clientId", clientId.toString(), uriSha256Hex)

            fun membership(
                namespace: String,
                principalId: UUID,
                tenantId: UUID,
            ): Authority = binding(namespace, "membership", principalId.toString(), tenantId.toString())

            /** One shared System entry approval (#1338); the namespace is always `"shared"`. */
            fun entryApproval(approvalId: UUID): Authority =
                Authority(WriteFenceTargets.SHARED_NAMESPACE, AuthorityKind.ENTRY_APPROVAL, approvalId.toString())

            /** One side-local entry binding (#1338), encoded as [WriteFenceTargets.entryBinding] encodes its fence. */
            fun entryBinding(
                namespace: String,
                entryId: UUID,
            ): Authority =
                binding(namespace, WriteFenceTargets.ENTRY_BINDING_OPERATION, entryId.toString(), WriteFenceTargets.ENTRY_RESOURCE)
        }
    }

    data class Reduction(
        val bindings: Set<ReductionBinding>,
    ) : ClosureScope {
        init {
            require(bindings.isNotEmpty()) { "Reduction scope requires at least one binding" }
        }

        override fun fenceTargets(namespace: String): Set<FenceTarget> = bindings.map { it.fenceTarget(namespace) }.toSet()
    }
}
