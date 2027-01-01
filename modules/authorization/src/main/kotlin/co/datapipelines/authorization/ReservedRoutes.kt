package co.datapipelines.authorization

/** The fixed platform templates which a published binding cannot claim. */
internal object ReservedRoutes {
    private data class Binding(
        val purpose: String,
        val preRole: String,
        val action: String,
        val resource: String,
        val business: Boolean,
        val edge: String = "none",
    ) {
        val policy: VersionPin get() = VersionPin("dp.purpose.$resource.$action", ContractVersion.CATALOG)
    }

    private const val BUSINESS = "/api/business/v1"
    private const val SYSTEM = "/api/system/v1"
    private const val BUSINESS_SESSION = "dp.business.session"
    private const val BUSINESS_RESOURCE = "dp.business.api"
    private const val SYSTEM_RESOURCE = "dp.system.api"
    private const val OAUTH = "dp.oauth.issuer"
    private const val PRIVATE = "dp.business.private"

    private val bindings =
        mapOf(
            "GET $BUSINESS/" to session("session.bootstrap", "bootstrap"),
            "GET $BUSINESS/providers" to session("provider.list", "discovery"),
            "POST $BUSINESS/open" to session("session.open", "session_open"),
            "POST $BUSINESS/enrollment/{action}" to session("session.enroll", "enrollment", "onboarding"),
            "GET $BUSINESS/contexts" to session("context.list", "choice"),
            "POST $BUSINESS/context" to session("context.select", "choice"),
            "POST $BUSINESS/token" to session("session.token", "bootstrap"),
            "POST $BUSINESS/acting" to businessAction("principal.impersonate", BUSINESS_SESSION),
            "POST $BUSINESS/acting/end" to session("acting.end", "logout"),
            "POST $BUSINESS/logout" to session("session.logout", "logout"),
            "GET $BUSINESS/transitions/{id}" to session("transition.status", "bootstrap"),
            "POST $BUSINESS/transitions/{id}/complete" to session("transition.complete", "bootstrap"),
            "GET $SYSTEM/transitions/{id}" to systemAction("transition.status"),
            "GET /oauth2/business/callback/{provider}" to session("provider.callback", "callback"),
            "GET /oauth2/authorize" to oauth("oauth.authorize", "login"),
            "POST /oauth2/token" to oauth("oauth.token", "session_open"),
            "POST /oauth2/revoke" to oauth("oauth.revoke", "logout"),
            "GET /.well-known/oauth-authorization-server" to oauth("oauth.discovery", "discovery"),
            "GET /.well-known/oauth-protected-resource$SYSTEM/" to systemDiscovery("system.resource.metadata"),
            "GET /.well-known/system-jwks.json" to systemDiscovery("system.resource.keys"),
            "GET /.well-known/oauth-protected-resource$BUSINESS/" to session("resource.metadata", "discovery"),
            "GET /.well-known/business-jwks.json" to session("resource.keys", "discovery"),
            "POST /internal/business/authorize" to privateBinding("service.authorize", "decision"),
            "GET /internal/business/manifest" to privateBinding("service.manifest", "parent"),
            "POST /internal/business/execute" to privateBinding("service.execute", "parent"),
            "POST $BUSINESS/caches/{binding}/resolve" to businessAction("cache.resolve"),
            "GET $BUSINESS/me/permissions" to businessAction("permission.read_self"),
            "GET $BUSINESS/roles/{id}/permissions" to businessAction("role.read"),
            "POST $BUSINESS/roles/{id}/permissions/cache/invalidate" to businessAction("role.cache.invalidate", purpose = "maintenance"),
            "GET $SYSTEM/pipelines/{id}/cache" to systemAction("pipeline.cache.inspect", "maintenance"),
            "POST $SYSTEM/pipelines/{id}/cache/invalidate" to systemAction("pipeline.cache.invalidate", "maintenance"),
            "GET $SYSTEM/admin/auth/providers" to systemAction("auth.providers.manage"),
            "GET $SYSTEM/admin/auth/providers/{id}" to systemAction("auth.providers.manage"),
            "POST $SYSTEM/admin/auth/providers" to systemAction("auth.providers.manage"),
            "PUT $SYSTEM/admin/auth/providers/{id}" to systemAction("auth.providers.manage"),
            "DELETE $SYSTEM/admin/auth/providers/{id}" to systemAction("auth.providers.manage"),
            "GET $SYSTEM/admin/configuration/catalog" to systemAction("configuration.manage"),
            "GET $SYSTEM/admin/configuration/values" to systemAction("configuration.manage"),
            "GET $SYSTEM/admin/configuration/status" to systemAction("configuration.manage"),
            "POST $SYSTEM/admin/configuration/preview" to systemAction("configuration.manage"),
            "PUT $SYSTEM/admin/configuration/values" to systemAction("configuration.manage"),
            "GET $SYSTEM/admin/configuration/history" to systemAction("configuration.manage"),
            "GET $SYSTEM/admin/configuration/history/{revision}" to systemAction("configuration.manage"),
            "GET $BUSINESS/admin/auth/provider-bindings" to businessAction("providers.configure"),
            "GET $BUSINESS/admin/auth/provider-bindings/{id}" to businessAction("providers.configure"),
            "POST $BUSINESS/admin/auth/provider-bindings" to businessAction("providers.configure"),
            "PUT $BUSINESS/admin/auth/provider-bindings/{id}" to businessAction("providers.configure"),
            "DELETE $BUSINESS/admin/auth/provider-bindings/{id}" to businessAction("providers.configure"),
            "GET $BUSINESS/admin/auth/clients" to businessAction("clients.manage"),
            "GET $BUSINESS/admin/auth/clients/{id}" to businessAction("clients.manage"),
            "POST $BUSINESS/admin/auth/clients" to businessAction("clients.manage"),
            "PUT $BUSINESS/admin/auth/clients/{id}" to businessAction("clients.manage"),
            "DELETE $BUSINESS/admin/auth/clients/{id}" to businessAction("clients.manage"),
            "GET $BUSINESS/admin/auth/services" to businessAction("services.manage"),
            "GET $BUSINESS/admin/auth/services/{id}" to businessAction("services.manage"),
            "POST $BUSINESS/admin/auth/services" to businessAction("services.manage"),
            "PUT $BUSINESS/admin/auth/services/{id}" to businessAction("services.manage"),
            "DELETE $BUSINESS/admin/auth/services/{id}" to businessAction("services.manage"),
            "GET $BUSINESS/admin/auth/admissions" to businessAction("principals.manage"),
            "GET $BUSINESS/admin/auth/admissions/{id}" to businessAction("principals.manage"),
            "POST $BUSINESS/admin/auth/admissions" to businessAction("principals.manage"),
            "PUT $BUSINESS/admin/auth/admissions/{id}" to businessAction("principals.manage"),
            "DELETE $BUSINESS/admin/auth/admissions/{id}" to businessAction("principals.manage"),
            "GET $BUSINESS/admin/auth/tenant-bindings" to businessAction("tenants.manage"),
            "GET $BUSINESS/admin/auth/tenant-bindings/{id}" to businessAction("tenants.manage"),
            "POST $BUSINESS/admin/auth/tenant-bindings" to businessAction("tenants.manage"),
            "PUT $BUSINESS/admin/auth/tenant-bindings/{id}" to businessAction("tenants.manage"),
            "DELETE $BUSINESS/admin/auth/tenant-bindings/{id}" to businessAction("tenants.manage"),
            "INTERNAL business_auth/read_role_permissions" to privateBinding("role.permissions.read_internal", "role_reader"),
        ).mapKeys { (route, _) ->
            requireNotNull(RouteTemplate.key(route.substringBefore(' '), route.substringAfter(' ')))
        }

    /** The HTTP path templates of the reserved bindings, canonical (`{}` per parameter), without methods. */
    val httpPaths: Set<String> by lazy {
        bindings.keys
            .filterNot { it.startsWith("INTERNAL ") }
            .map { it.substringAfter(' ') }
            .toSortedSet()
    }

    /** The restricted namespace roots, each without its terminal slash. */
    val restrictedNamespaces: List<String> get() = restrictedPrefixes.map { it.trimEnd('/') }

    fun isBusiness(
        method: String,
        template: String,
    ): Boolean = bindings[RouteTemplate.key(method, template)]?.business == true

    fun check(
        pointer: String,
        key: String,
        operation: OperationContract,
    ): List<ContractViolation> {
        val binding = bindings[key]
        if (binding != null) return checkBinding(pointer, binding, operation)
        val path = key.substringAfter(' ')
        val reserved = bindings.keys.any { reservedKey -> RouteTemplate.overlaps(reservedKey, key) }
        val invalid = reserved || restrictedPrefixes.any(path::startsWith) || invalidBusinessPublication(path, operation)
        return if (invalid) listOf(ContractViolation(pointer, "purpose")) else emptyList()
    }

    private fun invalidBusinessPublication(
        path: String,
        operation: OperationContract,
    ): Boolean {
        if (operation.policy.kind != "business") return false
        val parts = publishedBusiness.matchEntire(path) ?: return true
        val (category, version) = parts.destructured
        return category in businessPlatformFragments || version.toIntOrNull() != operation.pin.version
    }

    private fun checkBinding(
        pointer: String,
        binding: Binding,
        operation: OperationContract,
    ): List<ContractViolation> =
        buildList {
            val at = pointer.substringBefore("/route").substringBefore("/aliases")
            if (operation.purpose.name != binding.purpose || operation.purpose.internalEdge != binding.edge) {
                add(ContractViolation(pointer, "purpose"))
            }
            if (operation.purpose.preRole != binding.preRole) add(ContractViolation("$at/pre_role", "purpose"))
            if (operation.policy.action != binding.action) add(ContractViolation("$at/action", "policy"))
            if (operation.policy.pin != binding.policy) add(ContractViolation("$at/policy_id", "pin"))
            if (operation.resource.pin != VersionPin(binding.resource, ContractVersion.CATALOG)) {
                add(ContractViolation("$at/resource_id", "pin"))
            }
        }

    private fun session(
        action: String,
        preRole: String,
        purpose: String = "protocol",
    ) = Binding(purpose, preRole, action, BUSINESS_SESSION, business = true)

    private fun oauth(
        action: String,
        preRole: String,
    ) = Binding("protocol", preRole, action, OAUTH, business = false)

    /** Public System protocol documents; they name the System resource and carry no member permission. */
    private fun systemDiscovery(action: String) = Binding("protocol", "discovery", action, SYSTEM_RESOURCE, business = false)

    private fun privateBinding(
        action: String,
        edge: String,
    ) = Binding("internal_dependency", "none", action, PRIVATE, business = true, edge = edge)

    private fun businessAction(
        action: String,
        resource: String = BUSINESS_RESOURCE,
        purpose: String = "business_action",
    ) = Binding(purpose, "none", action, resource, business = true)

    private fun systemAction(
        action: String,
        purpose: String = "system_operation",
    ) = Binding(purpose, "none", action, SYSTEM_RESOURCE, business = false)

    private val restrictedPrefixes = listOf("/application/session", "/application/api", "/internal/business/", "/oauth2/business/")
    private val publishedBusiness = Regex("$BUSINESS/([A-Za-z0-9_-]+)/v([1-9][0-9]*)/.+")
    private val businessPlatformFragments =
        setOf(
            "admin",
            "providers",
            "open",
            "enrollment",
            "contexts",
            "context",
            "token",
            "acting",
            "logout",
            "transitions",
            "caches",
            "me",
            "roles",
        )
}

/**
 * A read-only snapshot of what a published binding cannot claim, for assembly parity (#1347): the HTTP path
 * templates of the reserved bindings and the restricted namespace roots. Non-HTTP entries are not paths and are left
 * out. The checks above stay the authority; this view only lets another module compare its own inventory.
 */
object ReservedRouteSnapshot {
    /** Canonical HTTP path templates, a parameter segment spelled `{}`. */
    val httpPaths: Set<String> get() = ReservedRoutes.httpPaths

    /** Namespace roots whose root and every descendant segment are restricted. */
    val restrictedNamespaces: List<String> get() = ReservedRoutes.restrictedNamespaces
}
