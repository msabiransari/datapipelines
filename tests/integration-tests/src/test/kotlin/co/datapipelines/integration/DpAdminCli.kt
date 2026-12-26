package co.datapipelines.integration

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets

/**
 * Runs `dp-admin` in process, the way its shipped entry point does, against a database migrated
 * with the installation's two logins (#1236): the command signs in as [MetadataLogins.RUNTIME], the
 * restricted runtime login, never as the owner. Shared by the CLI suite and the key-removal suite
 * (#1237 r8 Part B); moved here from `DpAdminCliE2eTest`, not copied.
 */
internal object DpAdminCli {
    data class Result(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    )

    fun run(
        args: Array<String>,
        db: SharedE2e.SharedPostgresRef,
        extraProps: Map<String, Any>,
        out: PrintStream? = null,
        closeContext: (Any) -> Unit = { (it as AutoCloseable).close() },
        extraInitializers: List<Any> = emptyList(),
        stdin: InputStream = InputStream.nullInputStream(),
        beforeIssue: () -> Unit = {},
    ): Result {
        val outBuf = ByteArrayOutputStream()
        val errBuf = ByteArrayOutputStream()
        val props =
            buildMap<String, Any> {
                put("spring.datasource.url", db.jdbcUrl)
                put("spring.datasource.username", MetadataLogins.RUNTIME)
                put("spring.datasource.password", db.password)
                // dp-admin never runs Flyway; prevent test MetadataLoginsInitializer from trying to provision roles as dp_runtime.
                put("spring.flyway.user", MetadataLogins.MIGRATOR)
                putAll(extraProps)
            }
        val mainType = Class.forName("co.datapipelines.web.admin.DpAdminMain")
        val instance = mainType.getField("INSTANCE").get(null)
        val method =
            mainType.getMethod(
                "executeWithSeams",
                Array<String>::class.java,
                PrintStream::class.java,
                PrintStream::class.java,
                Map::class.java,
                Function0::class.java,
                Function1::class.java,
                List::class.java,
                Function0::class.java,
                InputStream::class.java,
            )
        val code =
            method.invoke(
                instance,
                args,
                out ?: PrintStream(outBuf, true, StandardCharsets.UTF_8),
                PrintStream(errBuf, true, StandardCharsets.UTF_8),
                props,
                { java.time.Instant.now() },
                closeContext,
                extraInitializers,
                beforeIssue,
                stdin,
            ) as Int
        return Result(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8))
    }

    fun migrateWithSplitLogins(db: SharedE2e.SharedPostgresRef) {
        synchronized(MetadataLogins) { MetadataLogins.provision(db.jdbcUrl, db.username, db.password) }
        val flywayClass = Class.forName("org.flywaydb.core.Flyway")
        val cfg = flywayClass.getMethod("configure").invoke(null)
        cfg.javaClass
            .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(cfg, db.jdbcUrl, MetadataLogins.MIGRATOR, db.password)
        cfg.javaClass
            .getMethod("locations", Array<String>::class.java)
            .invoke(cfg, arrayOf("classpath:db/migration"))
        cfg.javaClass
            .getMethod("placeholders", Map::class.java)
            .invoke(cfg, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
        val flyway = cfg.javaClass.getMethod("load").invoke(cfg)
        flyway.javaClass.getMethod("migrate").invoke(flyway)
    }
}
