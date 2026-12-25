package co.datapipelines.web.parity

import co.datapipelines.auth.ApiKeyService
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.templates.TemplatesConfiguration
import co.datapipelines.visualization.DashboardRuntimeConfig
import co.datapipelines.web.MetadataLogins
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.TestRepoFiles
import co.datapipelines.web.config.ChecksConfiguration
import co.datapipelines.web.config.DependencyGraphNonArtifactConfiguration
import co.datapipelines.web.config.DomainConfiguration
import co.datapipelines.web.config.EndpointsConfiguration
import co.datapipelines.web.config.EngineConfiguration
import co.datapipelines.web.config.OrgConfiguration
import co.datapipelines.web.config.ParametersConfiguration
import co.datapipelines.web.config.PromotionConfiguration
import co.datapipelines.web.config.ScriptConfiguration
import co.datapipelines.web.config.VisualizationConfiguration
import co.datapipelines.web.dashboards.LookupConfiguration
import co.datapipelines.web.lake.LakeReferenceConfiguration
import co.datapipelines.web.pipelines.PipelineLifecycleConfiguration
import co.datapipelines.web.release.ReleaseConfiguration
import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.mockkClass
import org.springframework.beans.factory.NoSuchBeanDefinitionException
import org.springframework.beans.factory.NoUniqueBeanDefinitionException
import org.springframework.beans.factory.config.DependencyDescriptor
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.context.Lifecycle
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import javax.sql.DataSource

/**
 * One server of a promotion pair for the base-against-candidate comparison (#1290 P01a A2): the application's OWN
 * configurations over a real, fully migrated PostgreSQL database of its own. Beans are built on first use, so only what a
 * promotion reaches exists; a collaborator no configuration here declares is a double, and [doubled] names each one.
 *
 * It names no type the base commit lacks: the same file runs on both sides of the comparison.
 */
internal class ParityDeployment(
    name: String,
    promotion: PromotionProperties,
    authoring: Boolean,
) : AutoCloseable {
    private val login = database(name)
    val dataSource = CountingDataSource(login)
    val jdbc = NamedParameterJdbcTemplate(dataSource)
    val doubled = TreeSet<String>()

    private val context =
        AnnotationConfigApplicationContext(Factory(doubled)).apply {
            environment.propertySources.addFirst(
                MapPropertySource(
                    "parity",
                    mapOf(
                        "datapipelines.deployment.name" to name,
                        "datapipelines.env" to name,
                        "datapipelines.deployment.authoring-enabled" to authoring.toString(),
                        "spring.datasource.url" to login.url.orEmpty(),
                        "spring.datasource.username" to login.username.orEmpty(),
                        "datapipelines.db.encryption-key" to "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=",
                    ),
                ),
            )
            registerBean("jdbc", NamedParameterJdbcTemplate::class.java, Supplier { jdbc })
            registerBean("metadataTransactionManager", PlatformTransactionManager::class.java, Supplier { manager() })
            registerBean("workspaceRepository", WorkspaceRepository::class.java, Supplier { WorkspaceRepository(jdbc) })
            registerBean("auditLogger", AuditLogger::class.java, Supplier { AuditLogger(jdbc, ObjectMapper()) })
            registerBean("objectMapper", ObjectMapper::class.java, Supplier { ObjectMapper() })
            registerBean("meterRegistry", MeterRegistry::class.java, Supplier { SimpleMeterRegistry() })
            registerBean("poolInvalidationInstanceId", String::class.java, Supplier { name })
            registerBean("dashboardRuntimeConfig", DashboardRuntimeConfig::class.java, Supplier { DashboardRuntimeConfig() })
            registerBean("promotionProperties", PromotionProperties::class.java, Supplier { promotion })
            registerBean("apiKeyService", ApiKeyService::class.java, Supplier { mockkClass(ApiKeyService::class, relaxed = true) })
            register(*CONFIGURATIONS)
            addBeanFactoryPostProcessor { factory ->
                factory.beanDefinitionNames.forEach { factory.getBeanDefinition(it).isLazyInit = true }
                // A container starts every lifecycle bean, lazy or not: the Redis listener and the engine's drain, no promotion's.
                factory.getBeanNamesForType(Lifecycle::class.java, true, false).forEach {
                    (factory as BeanDefinitionRegistry).removeBeanDefinition(it)
                }
            }
            refresh()
        }

    private fun manager() = DataSourceTransactionManager(dataSource)

    inline fun <reified T : Any> bean(): T = beanOf(T::class.java)

    fun <T : Any> beanOf(type: Class<T>): T = context.getBean(type)

    /** The rows of [sql], each as its JSON text. */
    fun rows(
        sql: String,
        parameters: Map<String, Any?> = emptyMap(),
    ): List<String> =
        jdbc
            .queryForList("SELECT row_to_json(r)::text FROM ($sql) r", parameters, String::class.java)
            .map { checkNotNull(it) { "row_to_json of a row is never NULL" } }

    override fun close() = context.close()

    /** Answers a dependency nothing declares with a relaxed double, and remembers its type. */
    private class Factory(
        private val doubled: MutableSet<String>,
    ) : DefaultListableBeanFactory() {
        private val doubles = HashMap<Class<*>, Any>()

        override fun doResolveDependency(
            descriptor: DependencyDescriptor,
            beanName: String?,
            autowiredBeanNames: MutableSet<String>?,
            typeConverter: org.springframework.beans.TypeConverter?,
        ): Any? =
            try {
                super.doResolveDependency(descriptor, beanName, autowiredBeanNames, typeConverter)
            } catch (e: NoUniqueBeanDefinitionException) {
                throw e
            } catch (e: NoSuchBeanDefinitionException) {
                val type = descriptor.dependencyType
                if (type.isPrimitive || type.name.startsWith("java.lang.")) throw e
                doubled += type.simpleName
                doubles.getOrPut(type) { mockkClass(type.kotlin, relaxed = true) }
            }
    }

    private companion object {
        val CONFIGURATIONS: Array<Class<*>> =
            arrayOf(
                TemplatesConfiguration::class.java,
                DomainConfiguration::class.java,
                PipelineLifecycleConfiguration::class.java,
                ParametersConfiguration::class.java,
                VisualizationConfiguration::class.java,
                EndpointsConfiguration::class.java,
                EngineConfiguration::class.java,
                ScriptConfiguration::class.java,
                ChecksConfiguration::class.java,
                OrgConfiguration::class.java,
                LakeReferenceConfiguration::class.java,
                LookupConfiguration::class.java,
                ReleaseConfiguration::class.java,
                DependencyGraphNonArtifactConfiguration::class.java,
                PromotionConfiguration::class.java,
            )

        fun database(name: String): DriverManagerDataSource {
            val scratch = SharedPostgres.scratchDatabase("parity_$name")
            MetadataLogins.provision(scratch.jdbcUrl, scratch.username, scratch.password)
            val migrator = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password))
            TestRepoFiles.migrationPaths().forEach { migrator.execute(MetadataLogins.migration(TestRepoFiles.read(it))) }
            return DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.RUNTIME, scratch.password)
        }
    }
}

/** The statement counter at the JDBC boundary: every prepared statement executed on [target]'s connections. */
internal class CountingDataSource(
    private val target: DataSource,
) : DelegatingDataSource(target) {
    val statements = AtomicInteger()

    override fun getConnection(): Connection = wrap(target.connection)

    private fun wrap(connection: Connection): Connection =
        proxy(Connection::class.java, connection) { _, result -> if (result is PreparedStatement) count(result) else result }

    private fun count(statement: PreparedStatement): PreparedStatement =
        proxy(PreparedStatement::class.java, statement) { method, result ->
            if (method in EXECUTIONS) statements.incrementAndGet()
            result
        }

    private fun <T : Any> proxy(
        type: Class<T>,
        real: T,
        after: (String, Any?) -> Any?,
    ): T =
        type.cast(
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(type)) { _, method, arguments ->
                try {
                    after(method.name, method.invoke(real, *(arguments ?: emptyArray())))
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw e.targetException
                }
            },
        )

    private companion object {
        val EXECUTIONS = setOf("execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "executeBatch", "executeLargeBatch")
    }
}
