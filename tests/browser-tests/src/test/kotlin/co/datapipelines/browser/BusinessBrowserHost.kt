package co.datapipelines.browser

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Connection
import java.sql.DriverManager
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The Business types a browser case needs (#1293 r5 W4). They are on this module's runtime classpath only (it compiles
 * against `:modules:app` and `:modules:web`, which keep `authorization` and `application` as implementation
 * dependencies, and without `kotlin-reflect`), so they are reached by name through Java reflection. A constructor is
 * called with every parameter in declaration order (Kotlin defaults are not applied); a changed signature fails here.
 */
internal object BusinessTypes {
    private const val ROOT = "co.datapipelines."

    fun type(name: String): Class<*> = Class.forName(ROOT + name)

    fun make(
        name: String,
        vararg args: Any?,
    ): Any = type(name).constructors.single { !it.isSynthetic && it.parameterCount == args.size }.newInstance(*args)

    /** The constructor of [name] with its first parameters given and every later one left to its Kotlin default. */
    fun makeWithDefaults(
        name: String,
        vararg given: Any?,
    ): Any {
        val constructor =
            type(name).constructors.single { it.isSynthetic && it.parameterTypes.last().simpleName == "DefaultConstructorMarker" }
        val declared = constructor.parameterCount - 2
        val left = given.size until declared
        // An omitted parameter's own argument is ignored; its bit in the mask says so. A primitive one still needs a value.
        val omitted = left.map { if (constructor.parameterTypes[it].isPrimitive) error("$name: a primitive default") else null }
        return constructor.newInstance(*given, *omitted.toTypedArray(), left.fold(0) { mask, bit -> mask or (1 shl bit) }, null)
    }

    fun constant(
        name: String,
        constant: String,
    ): Any = type(name).enumConstants.single { (it as Enum<*>).name == constant }

    /** A Kotlin `object`'s instance. */
    fun objectOf(name: String): Any = type(name).getField("INSTANCE").get(null)

    /** Calls a public method that [declaring] declares; a Kotlin property is read through its getter (`getName`). */
    fun call(
        declaring: String,
        target: Any,
        method: String,
        vararg args: Any?,
    ): Any? = type(declaring).methods.single { it.name == method && it.parameterCount == args.size }.invoke(target, *args)

    /** Calls a function or getter of [name]'s companion object. */
    fun companion(
        name: String,
        method: String,
        vararg args: Any?,
    ): Any? {
        val companion = type(name).getField("Companion").get(null)
        return companion.javaClass.methods
            .single { it.name == method && it.parameterCount == args.size }
            .invoke(companion, *args)
    }

    fun digest(hex: String): Any = requireNotNull(companion("authorization.Digest32", "fromHex", hex))

    fun digestOf(text: String): Any = digest(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray())))
}

/** The string at [path] in a JSON [body], or an empty string when the body is not JSON or a step is missing. */
internal fun jsonText(
    body: String,
    vararg path: String,
): String {
    val root = runCatching { JsonParser.parseString(body) }.getOrNull()
    val leaf = path.fold<String, JsonElement?>(root) { node, key -> (node as? JsonObject)?.get(key) }
    return leaf?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
}

/** One Business person the stub port verifies for a bearer token; [pageContextHex] is the page proof it carries now. */
internal class StubCaller(
    val principalId: UUID,
    val clientId: UUID,
    val sessionId: UUID,
    @Volatile var pageContextHex: String,
)

/**
 * The test `BusinessBrowserCallerPort` (the exemplar is `BusinessRegistryInventoryE2eTest.TestBusinessCallerPortConfig`):
 * a bearer token names a [StubCaller]; any other request carries no Business credential.
 */
internal class BusinessCallerPortStub {
    private val callers = ConcurrentHashMap<String, StubCaller>()

    fun answer(
        token: String,
        caller: StubCaller,
    ) {
        callers[token] = caller
    }

    fun initializer(): ApplicationContextInitializer<ConfigurableApplicationContext> =
        ApplicationContextInitializer { context ->
            val port = Class.forName("co.datapipelines.authorization.BusinessBrowserCallerPort")
            val instance =
                Proxy.newProxyInstance(port.classLoader, arrayOf(port)) { proxy, method, args ->
                    when (method.name) {
                        "resolve" -> resolve(args?.firstOrNull() as String?)
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        else -> "BusinessCallerPortStub"
                    }
                }
            context.beanFactory.registerSingleton("testBusinessBrowserCallerPort", instance)
        }

    private fun resolve(authorization: String?): Any {
        val caller = authorization?.removePrefix("Bearer ")?.let(callers::get) ?: return BusinessTypes.objectOf("$OUTCOME\$Absent")
        // subject, client, audience, session, actor, scope, context and session revisions, page proof, correlation id
        val verified =
            BusinessTypes.make(
                "authorization.VerifiedBusinessBrowserCaller",
                caller.principalId,
                caller.clientId,
                AUDIENCE,
                caller.sessionId,
                null,
                BusinessTypes.companion("authorization.BusinessScope", "getBUSINESS"),
                1L,
                1L,
                BusinessTypes.digest(caller.pageContextHex),
                UUID.randomUUID(),
            )
        return BusinessTypes.make("$OUTCOME\$Verified", verified)
    }

    companion object {
        const val AUDIENCE = "w4-aud"
        private const val OUTCOME = "authorization.BusinessBrowserCallerOutcome"
    }
}

/**
 * The real application with Business on, over its own database on the shared server, with one OIDC provider imported
 * from configuration and the beans of a later lane from [beans] (the browser caller port, an active issuer).
 * [settings] add to the common ones or replace them. The suite's `MetadataLoginsInitializer` gives it the runtime and
 * migration logins an installation has.
 */
internal class BusinessBrowserApp(
    issuer: String,
    beans: ApplicationContextInitializer<ConfigurableApplicationContext>,
    settings: Map<String, String> = emptyMap(),
) : AutoCloseable {
    private val jdbcUrl: String = createDatabase()
    private val context: ConfigurableApplicationContext = boot(issuer, beans, settings)

    val port: Int = requireNotNull(context.environment.getProperty("local.server.port")).toInt()
    val baseUrl: String = "http://localhost:$port"

    /** A connection to this application's own database as the server's administrator; the caller closes it. */
    fun connection(): Connection = DriverManager.getConnection(jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password)

    fun query(
        sql: String,
        vararg args: Any,
    ): List<String?> =
        connection().use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { i, arg -> statement.setObject(i + 1, arg) }
                statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
            }
        }

    fun execute(
        sql: String,
        vararg args: Any,
    ): Int =
        connection().use { connection ->
            connection.prepareStatement(sql).use { statement ->
                args.forEachIndexed { i, arg -> statement.setObject(i + 1, arg) }
                statement.executeUpdate()
            }
        }

    fun bean(name: String): Any = context.getBean(Class.forName("co.datapipelines.$name"))

    override fun close() = context.close()

    private fun boot(
        issuer: String,
        beans: ApplicationContextInitializer<ConfigurableApplicationContext>,
        settings: Map<String, String>,
    ): ConfigurableApplicationContext {
        val secret = Base64.getEncoder().encodeToString(ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) })
        val provider = "datapipelines.auth.oidc.providers[0]"
        val properties =
            mapOf(
                "server.port" to "0",
                "management.server.port" to "0",
                "spring.datasource.url" to jdbcUrl,
                "spring.datasource.username" to SharedBrowserE2e.username,
                "spring.datasource.password" to SharedBrowserE2e.password,
                "datapipelines.redis.password" to "",
                "datapipelines.redis.host" to SharedBrowserE2e.redisHost,
                "datapipelines.redis.port" to SharedBrowserE2e.redisPort.toString(),
                "datapipelines.jwt.secret" to secret,
                "datapipelines.db.encryption-key" to secret,
                "datapipelines.auth.local.enabled" to "true",
                "datapipelines.auth.base-url" to "http://localhost:8080",
                "datapipelines.scheduler.enabled" to "false",
                "datapipelines.business.enabled" to "true",
                "$provider.name" to PROVIDER,
                "$provider.client-id" to "w4-client",
                "$provider.client-secret" to "w4-secret-${UUID.randomUUID()}",
                "$provider.issuer-uri" to issuer,
                "$provider.display-name" to "W4 IdP",
            )
        return SpringApplicationBuilder(Class.forName("co.datapipelines.DatapipelinesApplication"))
            .initializers(beans)
            .registerShutdownHook(false)
            .run(*(properties + settings).map { (k, v) -> "--$k=$v" }.toTypedArray())
    }

    private fun createDatabase(): String {
        val name = "w4_${UUID.randomUUID().toString().replace("-", "").take(NAME_CHARS)}"
        DriverManager.getConnection(SharedBrowserE2e.jdbcUrl, SharedBrowserE2e.username, SharedBrowserE2e.password).use { c ->
            c.createStatement().use { it.execute("""CREATE DATABASE "$name" OWNER "${SharedBrowserE2e.username}"""") }
        }
        return SharedBrowserE2e.jdbcUrl.substringBefore('?').substringBeforeLast('/') + "/$name"
    }

    companion object {
        const val PROVIDER = "w4"
        private const val KEY_BYTES = 32
        private const val NAME_CHARS = 12
    }
}
