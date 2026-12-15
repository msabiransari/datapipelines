package co.datapipelines.authorization

/** Semantic checks over a decoded, inert catalog. A valid descriptor confers no live authority. */
object CatalogChecks {
    /** Checks identity uniqueness, reserved routes, policy classification and private parent pins. */
    fun validate(
        mode: String,
        operations: List<OperationContract>,
    ): List<ContractViolation> {
        val bindings = operations.mapTo(mutableSetOf(), OperationContract::pin)
        val seenIds = mutableSetOf<VersionPin>()
        val seenRoutes = mutableSetOf<String>()
        val policies = mutableMapOf<VersionPin, PolicyContract>()
        val unbound = operationsWithoutPolicy(operations.map { OperationRegistration(it.pin.id, it.policy.pin.id) }).toSet()
        return buildList {
            operations.forEachIndexed { index, operation ->
                val at = "/operations/$index"
                if (!seenIds.add(operation.pin)) add(ContractViolation("$at/operation_id", "duplicate"))
                if (operation.pin.id in unbound) add(ContractViolation("$at/policy_id", "policy"))
                if (operation.route.method == "INTERNAL" && operation.route.template != operation.pin.id) {
                    add(ContractViolation("$at/route", "pin"))
                }
                val prior = policies.putIfAbsent(operation.policy.pin, operation.policy)
                if (prior != null && prior != operation.policy) add(ContractViolation("$at/policy_id", "policy"))
                addAll(checkPolicy(at, mode, operation))
                addAll(checkParent(at, operation, bindings))
                addAll(checkRoutes(at, operation, seenRoutes))
            }
        }
    }

    private fun checkPolicy(
        at: String,
        mode: String,
        operation: OperationContract,
    ): List<ContractViolation> =
        buildList {
            val policy = operation.policy
            val purpose = operation.purpose
            if (policy.kind !in policyKinds[purpose.name].orEmpty()) add(ContractViolation("$at/policy_kind", "policy"))
            if (policy.scope !in scopes[policy.kind].orEmpty()) add(ContractViolation("$at/scope", "scope"))
            if ((policy.scope == "workspace") != !policy.workspaceId.isNullOrBlank()) {
                add(ContractViolation("$at/workspace_id", "scope"))
            }
            if (purpose.preRole != "none" && policy.kind != "setup") add(ContractViolation("$at/pre_role", "purpose"))
            if (policy.kind == "setup" && purpose.name in preRolePurposes && purpose.preRole == "none") {
                add(ContractViolation("$at/pre_role", "purpose"))
            }
            if (mode == "standalone" && operation.isBusiness()) add(ContractViolation("$at/purpose", "purpose"))
            addAll(checkChannels(at, operation))
        }

    private fun checkChannels(
        at: String,
        operation: OperationContract,
    ): List<ContractViolation> =
        buildList {
            val policy = operation.policy
            val purpose = operation.purpose
            if (purpose.internalEdge != "none" && policy.channels != setOf("internal")) {
                add(ContractViolation("$at/channels", "channel"))
            }
            if (purpose.name == "promotion_peer" && (policy.callerKinds != setOf("promotion_peer") || policy.channels != setOf("peer"))) {
                add(ContractViolation("$at/channels", "channel"))
            }
            if (policy.kind == "business" && policy.callerKinds.any { it in excludedBusinessCallers }) {
                add(ContractViolation("$at/caller_kinds", "channel"))
            }
        }

    private fun checkParent(
        at: String,
        operation: OperationContract,
        bindings: Set<VersionPin>,
    ): List<ContractViolation> =
        buildList {
            val purpose = operation.purpose
            if ((purpose.internalEdge == "none") != (purpose.parent == null)) add(ContractViolation("$at/parent_id", "pin"))
            val parent = purpose.parent?.takeIf { it.version > 0 }
            if (parent != null && (parent == operation.pin || parent !in bindings)) {
                add(ContractViolation("$at/parent_id", "pin"))
            }
            if (purpose.internalEdge == "none" && (operation.policy.kind == "internal" || operation.route.method == "INTERNAL")) {
                add(ContractViolation("$at/internal_edge", "purpose"))
            }
        }

    private fun checkRoutes(
        at: String,
        operation: OperationContract,
        seen: MutableSet<String>,
    ): List<ContractViolation> =
        buildList {
            val route = operation.route
            (listOf(route.template) + route.aliases).forEachIndexed { index, template ->
                val pointer = if (index == 0) "$at/route" else "$at/aliases/${index - 1}"
                val key = RouteTemplate.key(route.method, template)
                when {
                    key == null -> add(ContractViolation(pointer, "purpose"))
                    !seen.add(key) -> add(ContractViolation(pointer, "duplicate"))
                    else -> addAll(ReservedRoutes.check(pointer, key, operation))
                }
            }
        }

    private fun OperationContract.isBusiness(): Boolean =
        policy.kind == "business" || policy.scope in businessScopes || route.template.startsWith("/api/business/") ||
            ReservedRoutes.isBusiness(route.method, route.template) || purpose.internalEdge in businessEdges

    private val businessScopes = setOf("tenant", "business")
    private val businessEdges =
        setOf("decision", "eligibility", "identity_link", "domain_event", "revocation", "composite_read", "role_reader")
    private val excludedBusinessCallers = setOf("anonymous", "promotion_peer", "scheduler", "maintenance")
    private val preRolePurposes = setOf("protocol", "onboarding", "rehearsal")
    private val scopes =
        mapOf(
            "system" to setOf("system", "workspace"),
            "business" to businessScopes,
            "internal" to setOf("system", "workspace", "business", "tenant", "none"),
            "setup" to setOf("none", "business"),
        )
    private val policyKinds =
        mapOf(
            "system_operation" to setOf("system"),
            "business_action" to setOf("business"),
            "public_content" to setOf("setup"),
            "health" to setOf("setup"),
            "protocol" to setOf("setup"),
            "onboarding" to setOf("setup"),
            "operator_setup" to setOf("setup"),
            "rehearsal" to setOf("setup"),
            "internal_dependency" to setOf("internal"),
            "promotion_peer" to setOf("system"),
            "maintenance" to setOf("system", "business"),
        )
}
