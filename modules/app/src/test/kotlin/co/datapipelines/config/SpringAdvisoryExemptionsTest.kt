package co.datapipelines.config

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Keeps true the source conditions the three Spring advisory exemptions of `osv-scanner.toml` stood on (#461). #834
 * retired the exemptions with Spring Framework 7; the guards stay as standing source policy. WebFlux: every product lock
 * file refuses any WebFlux row; the Kotlin example relay's own lock file alone may lock spring-webflux at 7.0.9 or later,
 * where all three advisories are fixed (owner ruling 2026-12-02, #1125), and must hold such a row.
 */
class SpringAdvisoryExemptionsTest {
    private val mainSources by lazy { trackedFiles().filter { "/src/main/" in it.path } }
    private val lockfiles by lazy { trackedFiles().filter { it.path.endsWith(".lockfile") } }

    @Test
    fun `main sources and resources configure no XSLT views`() {
        withClue("main-source inventory must not be vacuous") { (mainSources.size >= MAIN_SOURCE_FLOOR) shouldBe true }
        withClue("#461 XSLT exemption no longer applies") {
            SpringAdvisoryPolicy.xsltViolations(mainSources).shouldBeEmpty()
        }
    }

    @Test
    fun `main sources and resources name no field-error accessor, escaped Errors type or form-binding tag`() {
        val audit = SpringAdvisoryPolicy.fieldErrorAudit(mainSources)
        println("#834 GHSA-549f-4rpc-3rw9 main=${mainSources.size} code=${audit.code} templates=${audit.templates}")
        withClue("the inventory must include the product's code") { (audit.code >= FIELD_ERROR_CODE_FLOOR) shouldBe true }
        withClue("the inventory must include the product's templates") { (audit.templates >= FIELD_ERROR_TEMPLATE_FLOOR) shouldBe true }
        withClue("GHSA-549f-4rpc-3rw9 exemption no longer applies") { audit.violations.shouldBeEmpty() }
    }

    @Test
    fun `SSE sends carry only serialized JSON or constant comments and no WebFlux is locked`() {
        val audit = SpringAdvisoryPolicy.sseAudit(mainSources)
        println("#461 main=${mainSources.size} lockfiles=${lockfiles.size} SSE sends=${audit.sends} JSON data=${audit.data}")
        withClue("the inventory must include every existing emitter send") { (audit.sends >= SSE_SEND_FLOOR) shouldBe true }
        withClue("the inventory must include all four existing data sinks") { (audit.data >= SSE_DATA_FLOOR) shouldBe true }
        withClue("lockfile inventory must not be vacuous") { (lockfiles.size >= LOCKFILE_FLOOR) shouldBe true }
        withClue("#461 SSE exemption no longer applies") { audit.violations.shouldBeEmpty() }
        withClue("#461 WebFlux exemption no longer applies") { SpringAdvisoryPolicy.webfluxViolations(lockfiles).shouldBeEmpty() }
        withClue("${SpringAdvisoryPolicy.EXAMPLE_LOCKFILE} is tracked and locks spring-webflux at 7.0.9 or later") {
            SpringAdvisoryPolicy.exampleLocksAdmittedWebflux(lockfiles) shouldBe true
        }
    }

    @Test
    fun `XSLT detection includes qualified types and resource configuration`() {
        listOf(
            "org.springframework.web.servlet.view.xslt.XsltView()",
            "org.springframework.web.servlet.view.xslt.XsltViewResolver()",
            "spring.mvc.view.type=xslt",
            "<xsl:stylesheet version=\"1.0\"/>",
        ).forEach { text ->
            withClue(text) { SpringAdvisoryPolicy.xsltViolations(listOf(AdvisorySource("config.xml", text))).size shouldBe 1 }
        }
        SpringAdvisoryPolicy.xsltViolations(listOf(AdvisorySource("view.xsl", ""))).size shouldBe 1
        SpringAdvisoryPolicy.xsltViolations(listOf(AdvisorySource("view.xslt", ""))).size shouldBe 1
    }

    @Test
    fun `field-error detection covers calls, Kotlin properties, references, escaped Errors types and tags`() {
        listOf(
            "val all = errors.getFieldErrors()",
            "val first = errors.getFieldError()",
            "val named = errors.getFieldErrors(\"name\")",
            "val all = bindingResult.fieldErrors",
            "val first = bindingResult?.fieldError",
            "val read = Errors::getFieldErrors",
            "import org.springframework.validation.FieldError",
            "val failures = errors.allErrors.filterIsInstance<FieldError>()",
            "import org.springframework.web.bind.EscapedErrors",
            "import org.springframework.web.servlet.support.BindStatus",
            "import org.springframework.web.servlet.support.RequestContext",
            "import org.springframework.web.servlet.support.*",
            "import org.springframework.web.reactive.result.view.*",
            "import org.springframework.web . servlet.support . RequestContext as SpringContext",
            "import org.springframework.web.reactive.result.view . /* Spring view types */ *",
            "import org.springframework.web.`servlet`.support.`RequestContext`",
            "val context = org.springframework.web.servlet.support.RequestContext(request)",
            "val context = org.springframework.web.reactive.result.view.RequestContext(exchange, model, context)",
        ).forEach { code ->
            val found = SpringAdvisoryPolicy.fieldErrorAudit(listOf(AdvisorySource("new/Form.kt", code))).violations
            withClue(code) { found.size shouldBe 1 }
        }
        listOf(
            "<p th:errors=\"*{name}\"></p>",
            "<input th:errorclass=\"bad\"/>",
            "<input th:field=\"*{name}\"/>",
            "<form th:object=\"\${form}\"></form>",
            "<p data-th-errors=\"*{name}\"></p>",
            "<input data-th-field=\"*{name}\"/>",
            "<p th:if=\"\${#fields.hasErrors('name')}\"></p>",
            "<spring:bind path=\"form.name\"></spring:bind>",
            "<spring:hasBindErrors name=\"form\"></spring:hasBindErrors>",
            "<spring:nestedPath path=\"form\"></spring:nestedPath>",
            "<form:errors path=\"name\"/>",
            "<@spring.bind \"form.name\"/>",
        ).forEach { markup ->
            val found = SpringAdvisoryPolicy.fieldErrorAudit(listOf(AdvisorySource("new/form.html", markup))).violations
            withClue(markup) { found.size shouldBe 1 }
        }
        val inKotlin = AdvisorySource("new/Page.kt", "val page = \"<input th:field='*{name}'/>\"")
        SpringAdvisoryPolicy.fieldErrorAudit(listOf(inKotlin)).violations.size shouldBe 1
        val inJava = AdvisorySource("new/Form.java", "import org.springframework.web.servlet.support . RequestContext;")
        SpringAdvisoryPolicy.fieldErrorAudit(listOf(inJava)).violations.size shouldBe 1
    }

    @Test
    fun `field-error detection ignores comments, literals, other identifiers and ordinary template attributes`() {
        val code =
            """
            // errors.getFieldErrors() is what GHSA-549f-4rpc-3rw9 needs
            /* bindingResult.fieldErrors */
            val text = "errors.getFieldError()"
            val fieldErrorCount = failures.size
            val status = FIELD_ERROR_STATUS
            val requestContext = RequestContext(request)
            fun onUnbindableRequest(error: BindException) = error.message
            """.trimIndent()
        val audit =
            SpringAdvisoryPolicy.fieldErrorAudit(
                listOf(
                    AdvisorySource("Handler.kt", code),
                    AdvisorySource("page.html", "<p data-th-text = \"\${name}\" class=\"field-error\" id=\"fields\">x</p>"),
                    AdvisorySource("page.css", "#fields .row { width: 1px; } .month-field { color: inherit; }"),
                ),
            )
        audit.code shouldBe 1
        audit.templates shouldBe 1
        audit.violations.shouldBeEmpty()
    }

    @Test
    fun `SSE policy rejects view objects and opaque sends including aliases and new sender paths`() {
        listOf("ModelAndView(\"view\")", "org.springframework.web.servlet.view.FragmentsRendering.fragment(\"view\").build()")
            .forEach { value ->
                val code =
                    "import org.springframework.web.servlet.mvc.method.annotation.SseEmitter\n" +
                        "fun emit() { emitter.send(SseEmitter.event().data($value)) }"
                SpringAdvisoryPolicy.sseAudit(listOf(AdvisorySource("new/Sender.kt", code))).violations.isNotEmpty() shouldBe true
            }
        listOf("emitter.send(opaque)", "emitter.send(SseEmitter.event().data(payload))").forEach { send ->
            val code = "import org.springframework.web.servlet.mvc.method.annotation.SseEmitter as Events\nfun emit() { $send }"
            SpringAdvisoryPolicy.sseAudit(listOf(AdvisorySource("new/Sender.kt", code))).violations.size shouldBe 1
        }
        val alias = AdvisorySource("Alias.kt", "typealias Events = org.springframework.web.servlet.mvc.method.annotation.SseEmitter")
        val caller = AdvisorySource("new/Sender.kt", "val emitter: Events\nfun emit() { emitter.send(view) }")
        SpringAdvisoryPolicy.sseAudit(listOf(alias, caller)).violations.size shouldBe 1
    }

    @Test
    fun `SSE policy accepts JSON with nested calls and constant comments without confusing strings or comments for calls`() {
        val code =
            """
            import org.springframework.web.servlet.mvc.method.annotation.SseEmitter as Events
            fun emit() {
                emitter.send(Events.event().data(mapper.writeValueAsString(project(a, b)), MediaType.APPLICATION_JSON))
                emitter.send(Events.event().comment(ApiErrors.REVOKED))
                // emitter.send(ModelAndView("not code"))
                val text = "emitter.send(ModelAndView())"
            }
            """.trimIndent()
        val audit = SpringAdvisoryPolicy.sseAudit(listOf(AdvisorySource("Sender.kt", code)))
        audit.sends shouldBe 2
        audit.data shouldBe 1
        audit.violations.shouldBeEmpty()
        SpringAdvisoryPolicy
            .sseAudit(listOf(AdvisorySource("Page.kt", "fun page() = ModelAndView(\"page\")")))
            .violations
            .shouldBeEmpty()
    }

    @Test
    fun `WebFlux detection covers both framework and starter coordinates`() {
        listOf(
            "org.springframework:spring-webflux:7.0.9=runtimeClasspath",
            "org.springframework.boot:spring-boot-starter-webflux:4.1.0=testRuntimeClasspath",
            "io.modelcontextprotocol.sdk:mcp-spring-webflux:0.18.3=runtimeClasspath",
        ).forEach { text ->
            SpringAdvisoryPolicy.webfluxViolations(listOf(AdvisorySource("gradle.lockfile", text))).size shouldBe 1
        }
        SpringAdvisoryPolicy
            .webfluxViolations(
                listOf(AdvisorySource("gradle.lockfile", "org.springframework:spring-webmvc:6.2.19=runtimeClasspath")),
            ).shouldBeEmpty()
    }

    @Test
    fun `every lock file but the example relay's refuses WebFlux in any version`() {
        val paths =
            listOf(
                "gradle.lockfile",
                "modules/web/gradle.lockfile",
                "examples/dashboard-relay-spring/settings-gradle.lockfile",
                "examples/another/gradle.lockfile",
                "examples/dashboard-relay-spring/gradle.lockfile.bak",
                "./examples/dashboard-relay-spring/gradle.lockfile",
            )
        val rows =
            listOf(
                "org.springframework:spring-webflux:7.0.9=runtimeClasspath",
                "org.springframework:spring-webflux:7.0.11=runtimeClasspath",
                "org.springframework.boot:spring-boot-starter-webflux:4.1.3=runtimeClasspath",
            )
        for (path in paths) {
            withClue(path) {
                val text = rows.joinToString("\n")
                SpringAdvisoryPolicy.webfluxViolations(listOf(AdvisorySource(path, text))).size shouldBe rows.size
            }
        }
    }

    @Test
    fun `the example relay's lock file admits spring-webflux at 7_0_9 or later in three plain numbers only`() {
        for (version in listOf("7.0.9", "7.0.11", "7.1.0", "8.0.0", "7.0.10", "10.0.0")) {
            withClue(version) { exampleViolations("org.springframework:spring-webflux:$version=runtimeClasspath").shouldBeEmpty() }
        }
        for (version in listOf("7.0.8", "6.2.19", "6.2.20", "7.0.9-SNAPSHOT", "7.0.9-RC1", "7.0", "7.0.9.1", "6.99.99")) {
            withClue(version) {
                val violations = exampleViolations("org.springframework:spring-webflux:$version=runtimeClasspath")
                violations.size shouldBe 1
                val message = violations.single()
                (SpringAdvisoryPolicy.WEBFLUX_FLOOR in message && SpringAdvisoryPolicy.EXAMPLE_LOCKFILE in message) shouldBe true
            }
        }
    }

    @Test
    fun `the example relay's lock file admits Spring Boot's WebFlux modules only beside an admitted spring-webflux row`() {
        val boot =
            listOf(
                "org.springframework.boot:spring-boot-starter-webflux:4.1.3=compileClasspath,runtimeClasspath",
                "org.springframework.boot:spring-boot-webflux:4.1.3=compileClasspath,runtimeClasspath",
                "org.springframework.boot:spring-boot-webflux-test:4.1.3=testCompileClasspath",
            )
        exampleViolations(*(boot + "org.springframework:spring-webflux:7.0.11=runtimeClasspath").toTypedArray()).shouldBeEmpty()
        exampleViolations(*boot.toTypedArray()).size shouldBe boot.size
        exampleViolations(*(boot + "org.springframework:spring-webflux:7.0.8=runtimeClasspath").toTypedArray()).size shouldBe boot.size + 1
    }

    @Test
    fun `the example relay's lock file refuses WebFlux from any other group`() {
        listOf(
            "io.modelcontextprotocol.sdk:mcp-spring-webflux:0.18.3=runtimeClasspath",
            "org.springframework.cloud:spring-cloud-gateway-server-webflux:5.0.0=runtimeClasspath",
            "org.springframework:spring-webflux-extra:7.0.11=runtimeClasspath",
            "org.springframework:Spring-WebFlux:7.0.11=runtimeClasspath",
        ).forEach { row ->
            withClue(row) { exampleViolations(row, "org.springframework:spring-webflux:7.0.11=runtimeClasspath").size shouldBe 1 }
        }
    }

    @Test
    fun `the allowance needs the example's lock file with an admitted row`() {
        val admitted = "org.springframework:spring-webflux:7.0.11=runtimeClasspath"
        val example = SpringAdvisoryPolicy.EXAMPLE_LOCKFILE
        SpringAdvisoryPolicy.exampleLocksAdmittedWebflux(listOf(AdvisorySource(example, admitted))) shouldBe true
        SpringAdvisoryPolicy.exampleLocksAdmittedWebflux(listOf(AdvisorySource("gradle.lockfile", admitted))) shouldBe false
        SpringAdvisoryPolicy
            .exampleLocksAdmittedWebflux(listOf(AdvisorySource(example, admitted.replace("7.0.11", "7.0.8"))))
            .shouldBe(false)
    }

    private fun exampleViolations(vararg rows: String): List<String> =
        SpringAdvisoryPolicy.webfluxViolations(listOf(AdvisorySource(SpringAdvisoryPolicy.EXAMPLE_LOCKFILE, rows.joinToString("\n"))))

    private fun trackedFiles(): List<AdvisorySource> {
        var root = File(".").absoluteFile
        while (!File(root, "settings.gradle.kts").isFile) root = root.parentFile ?: error("Repository root not found")
        val process = ProcessBuilder("git", "ls-files", "-z").directory(root).redirectErrorStream(true).start()
        val paths =
            process.inputStream
                .readBytes()
                .decodeToString()
                .split('\u0000')
                .filter { it.isNotBlank() }
        check(process.waitFor() == 0) { "git ls-files failed in $root" }
        return paths.filter { "/src/main/" in it || it.endsWith(".lockfile") }.mapNotNull { path ->
            val bytes = File(root, path).readBytes()
            if (bytes.contains(0.toByte())) null else AdvisorySource(path, bytes.decodeToString())
        }
    }

    private companion object {
        const val MAIN_SOURCE_FLOOR = 1_000
        const val LOCKFILE_FLOOR = 23
        const val SSE_SEND_FLOOR = 12
        const val SSE_DATA_FLOOR = 4
        const val FIELD_ERROR_CODE_FLOOR = 1_000
        const val FIELD_ERROR_TEMPLATE_FLOOR = 150
    }
}
