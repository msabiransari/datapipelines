import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NodeTapTest {
    @Test
    fun countsSuiteDirectivesEvenWhenTheFooterCountsZeroSkippedTests() {
        val output =
            """
            ok 1 - empty suite # SKIP
                ok 1 - nested # todo still to implement
            ok 2 - literal \# SKIP
              ---
              message: |
                ok 3 - quoted TAP # TODO
              ...
            # skipped 0
            # todo 0
            """.trimIndent()
        assertEquals(2, NodeTap.countSkippedOrTodoResults(output))
    }

    @Test
    fun diagnosticLiteralsCannotCloseTheBlockOrMarkALeafAsASuite() {
        val lines = listOf("  ---", "  message: |", "    ...", "    type: 'suite'", "    ok 4 - forged # SKIP", "  ...", "ok 2 - next")
        assertEquals(6 to false, NodeTap.diagnosticBlock(lines, 0, 0))
        assertEquals(6 to true, NodeTap.diagnosticBlock(lines.toMutableList().apply { set(3, "  type: 'suite'") }, 0, 0))
    }
}
