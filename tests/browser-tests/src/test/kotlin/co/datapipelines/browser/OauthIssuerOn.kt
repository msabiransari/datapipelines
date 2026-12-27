package co.datapipelines.browser

import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.time.Clock
import java.util.UUID
import java.util.function.Supplier

/**
 * What turns the issuers of a running application on for a browser case (#1239): the assembly #1327 will install, with the
 * parts of #1333, #1254 and Recovery answered here. The integration suite's `OauthLiveApp` is the exemplar; this module compiles
 * against neither `application` nor `authorization`, so it goes through [BusinessTypes].
 *
 * Every person may use every System client in [workspace], for one action. With [business], every Business application takes
 * people nobody has linked yet. Which client, person, attempt, code and key a request belongs to stays the application's own
 * work.
 */
internal class OauthIssuerOn(
    private val workspace: UUID,
    private val business: Boolean = false,
) {
    /** The one façade of a start-up and the assembly behind it. */
    private class Assembled(
        val authority: Any,
        val recovery: Any,
    )

    /** The one admission every grant names; its row is the case's to insert. */
    val admission: UUID = UUID.randomUUID()

    private val policy = UUID.randomUUID()
    private val installation = UUID.randomUUID()

    fun initializer(): ApplicationContextInitializer<ConfigurableApplicationContext> =
        ApplicationContextInitializer { started ->
            val context = started as GenericApplicationContext
            val assembled = lazy { assembly(context) }
            register(context, "testSystemOauthActivation", BusinessTypes.type(ACTIVATION)) { activation(assembled.value) }
            if (business) registerBusiness(context, assembled)
        }

    private fun <T : Any> register(
        context: GenericApplicationContext,
        name: String,
        type: Class<T>,
        bean: () -> Any,
    ) = context.registerBean(name, type, Supplier { type.cast(bean()) })

    /** What the packaged Business runtime takes from later lanes: the façade of its transitions, a caller port and the policies. */
    private fun registerBusiness(
        context: GenericApplicationContext,
        assembled: Lazy<Assembled>,
    ) {
        register(context, "testAuthorityTransitions", BusinessTypes.type(RUNTIME)) { assembled.value.authority }
        register(context, "testBusinessCallers", BusinessTypes.type("authorization.BusinessBrowserCallerPort")) {
            port("BusinessBrowserCallerPort") { _, _ -> BusinessTypes.objectOf("authorization.BusinessBrowserCallerOutcome\$Absent") }
        }
        register(context, "testBusinessOauthActivation", BusinessTypes.type("application.oauth.BusinessOauthActivation")) {
            // The packaged runtime binds its half of the façade when it is made; the activation is over both halves.
            context.getBean(BusinessTypes.type("application.business.BusinessMetadataRuntime"))
            businessActivation(assembled.value)
        }
    }

    private fun businessActivation(assembled: Assembled): Any {
        val people =
            BusinessTypes.makeWithDefaults(
                "application.oauth.BusinessHumanPolicies",
                port("EligibilityHook") { method, _ -> error("$method: nobody here is linked, so nobody has an assignment to judge") },
                port("ManagedOnboardingRegistration") { _, _ -> true },
            )
        val spec =
            BusinessTypes.makeWithDefaults(
                "application.transition.BusinessOauthActivationSpec",
                sideAccess(),
                clearance(),
                port("TenantAccessState") { method, _ -> error("$method: no tenant is chosen here") },
                people,
            )
        return requireNotNull(BusinessTypes.call(ASSEMBLY, assembled.recovery, "businessOauthActivation", spec))
    }

    private fun sideAccess(): Any = port("ClientSideAccess") { _, _ -> BusinessTypes.objectOf("authorization.ClientSideVerdict\$Open") }

    private fun clearance(): Any =
        port("SideClearanceSource") { _, _ -> BusinessTypes.make("authorization.SideClearance", installation, "browser", 1L) }

    private fun activation(assembled: Assembled): Any {
        val spec =
            BusinessTypes.makeWithDefaults(
                "application.transition.SystemOauthActivationSpec",
                port("SystemClientAccess") { method, args -> if (method == "resolveForMint") mint(args) else error("no use in a browser") },
                sideAccess(),
                clearance(),
                port("OwnerEpochReader") { _, _ -> 1L },
            )
        return requireNotNull(BusinessTypes.call(ASSEMBLY, assembled.recovery, "systemOauthActivation", spec))
    }

    /** The transitions a revocation would settle through. Nothing here writes, so its writer is never asked. */
    private fun assembly(context: GenericApplicationContext): Assembled {
        val factory = context.getBean(BusinessTypes.type("application.admission.WriteAdmissionRuntimeFactory"))
        val digests = context.getBean(BusinessTypes.type("application.admission.WriteAdmissionDigests"))
        val jdbc = context.getBean("namedParameterJdbcTemplate")
        val mapper =
            BusinessTypes
                .type("auth.AuthProviderRepository")
                .constructors
                .first()
                .parameterTypes[1]
        val providers =
            BusinessTypes.make(
                "auth.AuthProviderRepository",
                context.getBean("jdbcTemplate"),
                mapper.getDeclaredConstructor().newInstance(),
            )
        lateinit var assembled: Any
        val assemble = { adapters: Any ->
            val store =
                BusinessTypes.make(
                    "application.admission.WriteAdmissionStore",
                    context.getBean(BusinessTypes.type("application.admission.WriteAdmissionRepository")),
                    digests,
                    adapter(adapters, "getLiveAuthority"),
                    Clock.systemUTC(),
                    BusinessTypes.companion(ASSEMBLY, "enqueueHook", factory),
                )
            assembled = requireNotNull(BusinessTypes.companion(ASSEMBLY, "create", recovery(context, factory, store, adapters)))
            val transitions = BusinessTypes.call(ASSEMBLY, assembled, "getTransitions")
            BusinessTypes.make("application.authority.AssembledAuthority", transitions, store)
        }
        val spec =
            BusinessTypes.make(
                "application.authority.AuthorityTransitionSpec",
                providers,
                registries(context),
                jdbc,
                digests,
                assemble,
            )
        return Assembled(requireNotNull(BusinessTypes.companion(RUNTIME, "active", spec)), assembled)
    }

    /** The Business half of the façade's registry; an installation without Business has none. */
    private fun registries(context: GenericApplicationContext): Any? {
        if (!business) return null
        return BusinessTypes.make(
            "application.authority.BusinessRegistryRepositories",
            context.getBean(BusinessTypes.type("auth.business.BusinessInstallationRepository")),
            context.getBean(BusinessTypes.type("auth.business.BusinessIdentityRepository")),
        )
    }

    private fun recovery(
        context: GenericApplicationContext,
        factory: Any,
        store: Any,
        adapters: Any,
    ): Any =
        BusinessTypes.makeWithDefaults(
            "application.transition.WriteRecoverySpec",
            factory,
            store,
            context.getBean("metadataTransactionManager"),
            port("WriterSettlement") { method, _ -> error("$method: nothing writes here") },
            adapter(adapters, "getEligibility"),
            adapter(adapters, "getTargetResolver"),
            adapter(adapters, "getApplier"),
            port("CredentialIssuance") { method, _ -> error("$method: no transition issues here") },
        )

    private fun adapter(
        adapters: Any,
        getter: String,
    ): Any? = BusinessTypes.call("application.authority.AuthorityTransitionAdapters", adapters, getter)

    private fun mint(args: Array<Any?>): Any {
        val client = requireNotNull(args[0])
        val clientId = BusinessTypes.call("authorization.SystemClientPins", client, "getClientId")
        val fences = BusinessTypes.objectOf(FENCES)
        val authority =
            BusinessTypes.make(
                "authorization.SystemMintAuthority",
                client,
                args[1],
                BusinessTypes.constant("authorization.SystemGrantScope", "WORKSPACE"),
                workspace,
                "author",
                admission,
                1L,
                listOf(BusinessTypes.make("authorization.SystemActionPin", "dashboard.read", policy, 1L, null, "policy:1")),
                null,
                setOf(BusinessTypes.call(FENCES, fences, "client", "system", clientId.toString())),
            )
        return BusinessTypes.make("authorization.SystemMintDecision\$Allowed", authority)
    }

    private fun port(
        name: String,
        answer: (String, Array<Any?>) -> Any?,
    ): Any {
        val type = BusinessTypes.type("authorization.$name")
        val handler =
            InvocationHandler { proxy, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "toString" -> "test $name"
                    else -> answer(method.name, args.orEmpty().map<Any?, Any?> { it }.toTypedArray())
                }
            }
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type), handler)
    }

    companion object {
        private const val ACTIVATION = "application.oauth.SystemOauthActivation"
        private const val RUNTIME = "application.authority.AuthorityTransitionRuntime"
        private const val ASSEMBLY = "application.transition.WriteRecoveryAssembly"
        private const val FENCES = "authorization.WriteFenceTargets"
    }
}
