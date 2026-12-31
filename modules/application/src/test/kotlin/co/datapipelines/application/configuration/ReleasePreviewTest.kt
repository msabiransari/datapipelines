package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.BIND_FAILED
import co.datapipelines.application.configuration.ConfigurationReason.INVALID_VALUE
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** What the host preview prints for a state it is given, with the fixture's fake ports. */
class ReleasePreviewTest {
    @Test
    fun anImportRowKeepsAValidInputWhenOnlyTheBindingFails() {
        val fixture = EngineFixture()
        fixture.window.failBind = true
        val report = fixture.importReport(num(21))
        report.row(WINDOW) shouldBe listOf("21", null)
        report.errors shouldBe listOf(ReportedError(WINDOW, BIND_FAILED))
    }

    @Test
    fun anUpgradeRowKeepsTheSavedValueWhenTheBindingFails() {
        val fixture = EngineFixture()
        fixture.set(fixture.boot().id, 7).shouldBeSaved()
        fixture.window.failBind = true
        val report = fixture.report(fixture.load(replacingWindow), requireNotNull(fixture.store.state))
        report.changes.map { it.described() } shouldBe listOf(listOf(WINDOW, 2, SettingPolicy.BOTH, "7", null))
        report.errors shouldBe listOf(ReportedError(WINDOW, BIND_FAILED))
    }

    @Test
    fun everySavedValueOutsideItsLimitsIsReportedByKeyAndNoStepIsShown() {
        val (fixture, shipped) = twoInvalidValues()
        val report = fixture.report(shipped, requireNotNull(fixture.store.state))
        report.changes.map { it.described() } shouldBe emptyList()
        report.errors shouldBe listOf(ReportedError(LIMIT, INVALID_VALUE), ReportedError(WINDOW, INVALID_VALUE))
    }

    @Test
    fun anImportRowHidesAnInputItsOwnChecksRefuse() {
        val fixture = EngineFixture()
        val report = fixture.importReport(num(OUT_OF_RANGE))
        report.row(WINDOW) shouldBe listOf<String?>(null, null)
        report.errors shouldBe listOf(ReportedError(WINDOW, INVALID_VALUE))
    }

    private fun EngineFixture.report(
        catalog: SettingsCatalog,
        state: ConfigurationState,
        window: JsonNode? = null,
    ): ReleaseReport {
        val reader =
            DeploymentInputReader { definition ->
                if (definition.key == WINDOW && window != null) {
                    ConfigurationInputReading.Resolved(ResolvedConfigurationInput(window, ConfigurationInputKind.ENVIRONMENT))
                } else {
                    ConfigurationInputReading.Absent
                }
            }
        return requireNotNull(ReleasePreview(catalog, registry, emptyList(), reader).report(state))
    }

    /** The first import with [window] supplied: one row for each of the seven keys the database owns. */
    private fun EngineFixture.importReport(window: JsonNode): ReleaseReport {
        val report = report(catalog, ConfigurationState(firstRun = true), window)
        report.mode shouldBe ReleaseMode.IMPORT
        report.changes.size shouldBe catalog.managedSettings().size
        report.changes.size shouldBe 7
        return report
    }

    /** Input and proposed value of the one row of [key], as JSON text. */
    private fun ReleaseReport.row(key: String): List<String?> =
        changes
            .single { it.key == key }
            .described()
            .takeLast(2)
            .map { it as String? }

    private fun ReportedChange.described(): List<Any?> = listOf(key, version, policy, input?.toString(), proposed?.toString())
}
