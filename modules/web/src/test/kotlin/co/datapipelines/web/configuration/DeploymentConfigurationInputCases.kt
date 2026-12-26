package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationInputKind
import co.datapipelines.application.configuration.ConfigurationInputKind.ENVIRONMENT
import co.datapipelines.application.configuration.ConfigurationInputKind.FILE
import co.datapipelines.application.configuration.ConfigurationInputKind.PROFILE
import co.datapipelines.application.configuration.ConfigurationInputKind.UNKNOWN

internal const val WINDOW_KEY = "datapipelines.fixture.window-days"
internal const val WINDOW_ALIAS = "DP_TEST_WINDOW"
internal const val WINDOW_ENV = "DATAPIPELINES_FIXTURE_WINDOW_DAYS"
internal const val MODE_KEY = "datapipelines.fixture.mode"
internal const val MODE_ALIAS = "DP_TEST_MODE"
internal const val WINDOW_ENTRY = "$WINDOW_KEY: '\${DP_TEST_WINDOW:11}'"

internal data class ExpectedDeploymentInput(
    val text: String,
    val kind: ConfigurationInputKind,
    val alias: String? = null,
)

internal data class DeploymentInputCase(
    val name: String,
    val expected: ExpectedDeploymentInput,
    val file: String = WINDOW_ENTRY,
    val variables: Map<String, String> = emptyMap(),
    val key: String = WINDOW_KEY,
    val aliases: List<String> = listOf(if (key == MODE_KEY) MODE_ALIAS else WINDOW_ALIAS),
    val profile: String? = null,
    val properties: Map<String, Any> = emptyMap(),
    val plainAndBootEnvironment: Boolean = false,
    val escapeCharacter: Char? = null,
)

internal fun deploymentInputCases(): List<DeploymentInputCase> = winningEntryCases() + nestedPlaceholderCases() + sourceAttributionCases()

private fun winningEntryCases(): List<DeploymentInputCase> =
    listOf(
        DeploymentInputCase("M1 file default", ExpectedDeploymentInput("11", FILE)),
        DeploymentInputCase(
            "M2 environment answer, declared",
            ExpectedDeploymentInput("21", ENVIRONMENT, WINDOW_ALIAS),
            variables = mapOf(WINDOW_ALIAS to "21"),
            plainAndBootEnvironment = true,
        ),
        DeploymentInputCase(
            "M2 environment answer, undeclared",
            ExpectedDeploymentInput("21", ENVIRONMENT),
            variables = mapOf(WINDOW_ALIAS to "21"),
            aliases = emptyList(),
            plainAndBootEnvironment = true,
        ),
        DeploymentInputCase("M3 camel-case file key", ExpectedDeploymentInput("30", FILE), "datapipelines.fixture.windowDays: 30"),
        DeploymentInputCase(
            "M3 file literal with unwired alias",
            ExpectedDeploymentInput("30", FILE),
            "$WINDOW_KEY: 30",
            variables = mapOf(WINDOW_ALIAS to "21"),
        ),
        DeploymentInputCase(
            "M4 dash-free environment entry",
            ExpectedDeploymentInput("23", ENVIRONMENT),
            file = "",
            variables = mapOf("DATAPIPELINES_FIXTURE_WINDOWDAYS" to "23"),
            plainAndBootEnvironment = true,
        ),
        DeploymentInputCase(
            "M4 exact environment entry alias",
            ExpectedDeploymentInput("21", ENVIRONMENT, WINDOW_ENV),
            "$WINDOW_KEY: 30",
            variables = mapOf(WINDOW_ENV to "21"),
            aliases = listOf(WINDOW_ENV),
            plainAndBootEnvironment = true,
        ),
        DeploymentInputCase(
            "M4 lower case environment entry",
            ExpectedDeploymentInput("21", ENVIRONMENT),
            file = "",
            variables = mapOf(WINDOW_ENV.lowercase() to "21"),
            aliases = listOf(WINDOW_ENV),
            plainAndBootEnvironment = true,
        ),
        DeploymentInputCase(
            "M5 active profile default",
            ExpectedDeploymentInput("9", PROFILE),
            profile = "$WINDOW_KEY: '\${DP_TEST_WINDOW:9}'",
        ),
    )

private fun nestedPlaceholderCases(): List<DeploymentInputCase> {
    val sourceVariable = "DATAPIPELINES_FIXTURE_SOURCEVALUE"
    val other = "datapipelines.fixture.other"
    val otherEntry = "$WINDOW_KEY: '\${datapipelines.fixture.other:11}'"
    val nestedDefault = "$WINDOW_KEY: '\${DP_TEST_WINDOW:\${DP_OTHER:11}}'"
    val relayed =
        DeploymentInputCase(
            "M7 attached source supplies a relaxed name",
            ExpectedDeploymentInput("21", UNKNOWN),
            "$WINDOW_KEY: '\${datapipelines.fixture.source-value:11}'",
            variables = mapOf(sourceVariable to "21"),
        )
    return listOf(
        relayed,
        relayed.copy(name = "M7 declared relaxed name still has unknown origin", aliases = listOf(sourceVariable)),
        DeploymentInputCase(
            "M8 environment answers a relaxed spelling",
            ExpectedDeploymentInput("21", ENVIRONMENT),
            "$WINDOW_KEY: '\${Dp_Test.Window:11}'",
            variables = mapOf(WINDOW_ALIAS to "21"),
            plainAndBootEnvironment = true,
        ),
        DeploymentInputCase(
            "M9 literal colon in lookup name",
            ExpectedDeploymentInput("37", UNKNOWN),
            "$WINDOW_ENTRY\n'DP_TEST_WINDOW:11': 37",
            variables = mapOf(WINDOW_ALIAS to "21"),
        ),
        DeploymentInputCase(
            "M10 outer variable takes precedence",
            ExpectedDeploymentInput("21", ENVIRONMENT, WINDOW_ALIAS),
            nestedDefault,
            variables = mapOf(WINDOW_ALIAS to "21", "DP_OTHER" to "37"),
        ),
        DeploymentInputCase(
            "M11 nested default looks up a variable",
            ExpectedDeploymentInput("37", ENVIRONMENT),
            nestedDefault,
            variables = mapOf("DP_OTHER" to "37"),
        ),
        DeploymentInputCase("M12 all names unanswered", ExpectedDeploymentInput("11", FILE), nestedDefault),
        DeploymentInputCase(
            "M13 file reference resolves to a whole environment answer",
            ExpectedDeploymentInput("21", ENVIRONMENT, WINDOW_ALIAS),
            "$otherEntry\n$other: '\${DP_TEST_WINDOW:5}'",
            variables = mapOf(WINDOW_ALIAS to "21"),
        ),
        DeploymentInputCase(
            "M13 file reference falls back after an answer",
            ExpectedDeploymentInput("5", UNKNOWN),
            "$otherEntry\n$other: '\${DP_TEST_WINDOW:5}'",
        ),
        DeploymentInputCase("M14 file reference", ExpectedDeploymentInput("37", UNKNOWN), "$otherEntry\n$other: 37"),
        DeploymentInputCase("M14 profile reference", ExpectedDeploymentInput("37", UNKNOWN), otherEntry, profile = "$other: 37"),
    )
}

private fun sourceAttributionCases(): List<DeploymentInputCase> = lastLookupCases() + entrySourceCases() + openerCases()

private fun lastLookupCases(): List<DeploymentInputCase> {
    val unanswered =
        DeploymentInputCase(
            "M15 last lookup unanswered, earlier answer equals result",
            ExpectedDeploymentInput("21", UNKNOWN),
            "$WINDOW_KEY: '\${\${DP_TEST_WINDOW}:21}'",
            variables = mapOf(WINDOW_ALIAS to "21"),
        )
    val mode =
        DeploymentInputCase(
            "M16 prefix contributes to the result",
            ExpectedDeploymentInput("pre-compact", UNKNOWN),
            "$MODE_KEY: 'pre-\${DP_TEST_MODE:x}'",
            variables = mapOf(MODE_ALIAS to "compact"),
            key = MODE_KEY,
        )
    return listOf(
        unanswered,
        unanswered.copy(name = "M15 earlier answer differs from result", variables = mapOf(WINDOW_ALIAS to "22")),
        unanswered.copy(
            name = "M15 direct environment answer",
            expected = ExpectedDeploymentInput("21", ENVIRONMENT, WINDOW_ALIAS),
            file = "$WINDOW_KEY: '\${DP_TEST_WINDOW:21}'",
        ),
        mode,
        mode.copy(
            name = "M16 an empty prefix leaves the whole environment answer",
            expected = ExpectedDeploymentInput("compact", ENVIRONMENT, MODE_ALIAS),
            file = "$MODE_KEY: '\${DP_OTHER:}\${DP_TEST_MODE}'",
        ),
        mode.copy(
            name = "M17 Binder uses its own escape character",
            expected = ExpectedDeploymentInput("^compact", UNKNOWN),
            file = "$MODE_KEY: '^\${DP_TEST_MODE}'",
            escapeCharacter = '^',
        ),
        mode.copy(
            name = "M18 an escaped opener is literal",
            expected = ExpectedDeploymentInput("\${DP_TEST_MODE}", FILE),
            file = "$MODE_KEY: '\\\${DP_TEST_MODE}'",
        ),
    )
}

private fun entrySourceCases(): List<DeploymentInputCase> =
    listOf(
        DeploymentInputCase("M19 map entry", ExpectedDeploymentInput("21", UNKNOWN), file = "", properties = mapOf(WINDOW_KEY to 21)),
        DeploymentInputCase(
            "M19 map answers placeholder",
            ExpectedDeploymentInput("21", UNKNOWN),
            "$WINDOW_KEY: '\${dp.probe.sysprop:11}'",
            properties = mapOf("dp.probe.sysprop" to 21),
        ),
        DeploymentInputCase(
            "M19 map answer precedes environment",
            ExpectedDeploymentInput("5", UNKNOWN),
            variables = mapOf(WINDOW_ALIAS to "21"),
            properties = mapOf(WINDOW_ALIAS to 5),
        ),
        DeploymentInputCase(
            "M20 environment entry resolves a file reference",
            ExpectedDeploymentInput("37", UNKNOWN),
            "datapipelines.fixture.other: 37",
            variables = mapOf(WINDOW_ENV to "\${datapipelines.fixture.other}"),
            aliases = listOf(WINDOW_ENV),
        ),
        DeploymentInputCase(
            "M20 environment entry uses its own literal default",
            ExpectedDeploymentInput("7", ENVIRONMENT, WINDOW_ENV),
            file = "",
            variables = mapOf(WINDOW_ENV to "\${DP_INNER:7}"),
            aliases = listOf(WINDOW_ENV),
        ),
        DeploymentInputCase(
            "M21 environment selects the final environment name",
            ExpectedDeploymentInput("21", ENVIRONMENT, WINDOW_ALIAS),
            "$WINDOW_KEY: '\${\${DP_SEL}}'",
            variables = mapOf("DP_SEL" to WINDOW_ALIAS, WINDOW_ALIAS to "21"),
        ),
    )

private fun openerCases(): List<DeploymentInputCase> {
    val combined = "$MODE_KEY: '\${fixture.prefix}\${DP_TEST_MODE}'"
    val escaped = "\\\${LITERAL}"
    val case =
        DeploymentInputCase(
            "M26 file restores the backslash removed from the answer",
            ExpectedDeploymentInput(escaped, UNKNOWN),
            "$combined\nfixture.prefix: '\\'",
            variables = mapOf(MODE_ALIAS to escaped),
            key = MODE_KEY,
        )
    return listOf(
        case,
        case.copy(
            name = "M26 file contributes a different prefix",
            expected = ExpectedDeploymentInput("!\${LITERAL}", UNKNOWN),
            file = "$combined\nfixture.prefix: '!'",
        ),
        case.copy(
            name = "M26 ordinary answer with empty file prefix",
            expected = ExpectedDeploymentInput("compact", ENVIRONMENT, MODE_ALIAS),
            file = "$combined\nfixture.prefix: ''",
            variables = mapOf(MODE_ALIAS to "compact"),
        ),
        case.copy(
            name = "M26 unterminated opener in the answer",
            expected = ExpectedDeploymentInput("x\${y", UNKNOWN),
            file = "$MODE_KEY: '\${DP_TEST_MODE}'",
            variables = mapOf(MODE_ALIAS to "x\${y"),
        ),
    )
}
