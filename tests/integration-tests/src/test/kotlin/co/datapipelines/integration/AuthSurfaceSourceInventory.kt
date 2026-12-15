package co.datapipelines.integration

import com.lemonappdev.konsist.api.Konsist
import java.nio.file.Files
import java.nio.file.Path

internal object AuthSurfaceSourceInventory {
    private const val TEMPLATES = "modules/web/src/main/resources/templates"
    private val literalVerb = Regex("""data-verb="([a-z-]+)"""")
    private val htmlComments = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    private val sourceComments = Regex("""/\*.*?\*/|//[^\n]*""", RegexOption.DOT_MATCHES_ALL)
    private val endpoints =
        mapOf(
            "pre-role" to
                listOf(
                    "mfaService.beginPrimaryLogin",
                    "mfaService.changePasswordPreSession",
                    "mfaService.startEnrollment",
                    "mfaService.verifyEnrollment",
                    "mfaService.verifyChallenge",
                    "mfaService.cancelPreSession",
                    "loginCompletion.completeLogin",
                    "userService.provisionBootstrapActor",
                ),
            "internal" to
                listOf(
                    "ScopeMatrix.allowed",
                    "ScopeMatrix.allowedTool",
                    "SystemActorPrincipals.forWorkspace",
                    "SystemActorPrincipals.forInstance",
                    "capabilities.authorizeUpload",
                    "PermissionResolution.resolver.holdsAsSystemActor",
                    "userService.createLocalAccount",
                ),
        )

    fun discover(root: Path): List<SurfaceRow> = controls(root.resolve(TEMPLATES)) + callers()

    private fun controls(root: Path): List<SurfaceRow> =
        Files.walk(root).use { files ->
            files
                .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".html") }
                .filter { !root.relativize(it).startsWith("site") }
                .toList()
                .flatMap { file ->
                    val contents = htmlComments.replace(Files.readString(file), "")
                    val counts = literalVerb.findAll(contents).groupingBy { it.groupValues[1] }.eachCount()
                    counts.flatMap { (verb, count) -> rows("ui", "${root.relativize(file)}#$verb", count) }
                }
        }

    private fun callers(): List<SurfaceRow> =
        Konsist.scopeFromDirectory("modules").files.filter { "/src/main/kotlin/" in it.path }.flatMap { file ->
            val path = "modules/" + file.path.substringAfter("/modules/")
            val checkedCode = sourceComments.replace(file.text, "")
            endpoints.flatMap { (family, targets) ->
                targets.flatMap { callee ->
                    val call = Regex("(?<![\\w.])${Regex.escape(callee)}\\s*\\(")
                    rows(family, "$path#$callee", call.findAll(checkedCode).count())
                }
            }
        }

    private fun rows(
        family: String,
        name: String,
        count: Int,
    ): List<SurfaceRow> = (1..count).map { SurfaceRow(family, "$family|$name[$it]") }
}
