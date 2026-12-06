package co.datapipelines.datasources

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** #1135 r4 F3 — the H2 trace levels the lease reads from a registered URL ([H2TraceLevels]). */
class H2TraceLevelsTest {
    @Test
    fun `the trace levels read from the registered URL - defaults, case, the last key and an unreadable value`() {
        H2TraceLevels.of("jdbc:h2:mem:a") shouldBe H2TraceLevels(1, 0)
        H2TraceLevels.of("jdbc:h2:file:/x;trace_level_file=0;Trace_Level_System_Out=2") shouldBe H2TraceLevels(0, 2)
        H2TraceLevels.of("jdbc:h2:file:/x;TRACE_LEVEL_FILE=3;TRACE_LEVEL_FILE=0") shouldBe H2TraceLevels(0, 0)
        H2TraceLevels.of("jdbc:h2:file:/x;TRACE_LEVEL_FILE=off") shouldBe H2TraceLevels(H2TraceLevels.UNREADABLE, 0)
    }
}
