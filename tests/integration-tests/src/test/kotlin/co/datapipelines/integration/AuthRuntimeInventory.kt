package co.datapipelines.integration

import org.springframework.context.ApplicationContext

/** The independently observed part of one frozen inventory row. */
internal data class SurfaceRow(
    val family: String,
    val id: String,
    val permission: String? = null,
    val access: String? = null,
)

internal object AuthRuntimeInventory {
    fun handlers(context: ApplicationContext): List<SurfaceRow> =
        EntryDiscovery
            .handlerMethods(context)
            .flatMap { handler ->
                val template = EntryDiscovery.canonical(handler.pattern)
                if (handler.public) {
                    listOf(SurfaceRow("handler", "handler|public ${handler.method} $template ${handler.handler}", handler.permission))
                } else {
                    handler.verbs.map { SurfaceRow("handler", "handler|$it $template", handler.permission) }
                }
            }.distinct()

    fun entries(context: ApplicationContext): List<SurfaceRow> {
        val registered =
            EntryRuntime.servlets(context) + EntryRuntime.filters(context) + EntryRuntime.securityChain(context) +
                EntryRuntime.handlerMappings(context) + EntryRuntime.scheduledTasks(context) + EntryRuntime.schedulerTasks(context)
        val public = EntryDiscovery.publicEntries.keys.map { SurfaceRow("public-boundary", "public-boundary|$it") }
        val packaged =
            EntryContract
                .inventory(RoleMatrixDocE2e.read())
                .filter { it.family in setOf("port", "actuator") }
                .map { SurfaceRow(it.family, "${it.family}|${it.name} | ${it.type} | ${it.pattern}") }
        return registered.map { SurfaceRow(it.family, "${it.family}|${it.name} | ${it.type} | ${it.pattern}") } +
            public + streams(context) + packaged
    }

    private fun streams(context: ApplicationContext): List<SurfaceRow> {
        val mapping = context.getBean("requestMappingHandlerMapping")
        val registered = mapping.javaClass.getMethod("getHandlerMethods").invoke(mapping) as Map<*, *>
        val handlers =
            registered.values
                .filterNotNull()
                .mapNotNull { handler ->
                    val method = handler.javaClass.getMethod("getMethod").invoke(handler) as java.lang.reflect.Method
                    if (method.returnType.simpleName != "SseEmitter") return@mapNotNull null
                    val type = handler.javaClass.getMethod("getBeanType").invoke(handler) as Class<*>
                    "${type.simpleName}#${method.name}"
                }.toSet()
        return EntryDiscovery.handlerMethods(context).filter { it.handler in handlers }.map {
            SurfaceRow("stream", "stream|${it.method} ${EntryDiscovery.canonical(it.pattern)}", it.permission)
        }
    }

    fun keys(context: ApplicationContext): List<SurfaceRow> {
        val header = auth("PromotionServerKeyFilter").getField("HEADER").get(null) as String
        val properties = bean(context, "PromotionProperties")
        val keys =
            listOf(
                "datapipelines.deployment.promotion.server-key" to (properties.javaClass.methods.any { it.name == "getServerKey" }),
                "datapipelines.deployment.promotion.target.base-url" to targetGetter(properties, "getBaseUrl"),
                "datapipelines.deployment.promotion.target.server-key" to targetGetter(properties, "getServerKey"),
                header to true,
            ).filter { (_, present) -> present }.map { (key, _) -> SurfaceRow("promotion-config", "promotion-config|$key") }
        val permissionByKind =
            mapOf(
                "MCP" to "mcp_key.create",
                "ENDPOINT" to "api_key.create",
                "SERVER" to "server_key.create",
                "DASHBOARD" to "api_key.create",
            )
        return auth("ApiKeyKind").enumConstants.map {
            val key = (it as Enum<*>).name
            SurfaceRow("key", "key|$key", permissionByKind[key])
        } + keys
    }

    private fun targetGetter(
        properties: Any,
        getter: String,
    ): Boolean =
        properties.javaClass
            .getMethod("getTarget")
            .returnType.methods
            .any { it.name == getter }

    fun tools(listed: List<String>): List<SurfaceRow> {
        val type = Class.forName("co.datapipelines.mcp.McpToolCatalog")
        val instance = type.getField("INSTANCE").get(null)
        val entries = type.getMethod("getENTRIES").invoke(instance) as List<*>
        val catalog =
            entries.filterNotNull().associate { entry ->
                val name = entry.javaClass.getMethod("getName").invoke(entry) as String
                val permission = entry.javaClass.getMethod("getPermission").invoke(entry)
                val access = if (entry.javaClass.getMethod("getMutating").invoke(entry) == true) "write" else "read"
                name to SurfaceRow("tool", "tool|$name", wire(permission), access)
            }
        check(listed.size == listed.toSet().size) { "duplicate tools in tools/list" }
        check(catalog.keys == listed.toSet()) {
            "tools/list missing ${catalog.keys - listed.toSet()}, unclassified ${listed.toSet() - catalog.keys}"
        }
        return listed.map(catalog::getValue)
    }

    fun permissions(): Map<String, Map<String, Boolean>> {
        val rolePermissions = auth("RolePermissions")
        val table = rolePermissions.getField("INSTANCE").get(null)
        val workspace = byRole("WorkspaceRole", table) { it }
        val key =
            byRole("KeyRole", table) { role ->
                when (role) {
                    "author", "promoter" -> "mcp:$role"
                    "workspace_admin" -> "mcp:ws_admin"
                    else -> role
                }
            }
        val admin = setOf("super_admin" to wires(rolePermissions.getMethod("getSUPER_ADMIN").invoke(table)))
        val columns = workspace + key + admin
        return auth("Permission").enumConstants.associate { item ->
            val permission = wire(item)
            permission to columns.associate { (role, granted) -> role to (permission in granted) }
        }
    }

    private fun byRole(
        typeName: String,
        table: Any,
        column: (String) -> String,
    ): List<Pair<String, Set<String>>> {
        val type = auth(typeName)
        val lookup = table.javaClass.getMethod("of", type)
        return type.enumConstants.map { role -> column(wire(role)) to wires(lookup.invoke(table, role)) }
    }

    private fun wires(set: Any): Set<String> = (set as Set<*>).filterNotNull().map(::wire).toSet()

    private fun wire(value: Any): String = value.javaClass.getMethod("getWire").invoke(value) as String

    fun bean(
        context: ApplicationContext,
        typeName: String,
    ): Any = context.getBean(auth(typeName))

    private fun auth(name: String): Class<*> = Class.forName("co.datapipelines.auth.$name")
}
