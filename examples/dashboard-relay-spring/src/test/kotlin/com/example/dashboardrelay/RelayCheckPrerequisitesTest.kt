package com.example.dashboardrelay

import com.example.dashboardrelay.RelayCheckPrerequisites.Decision
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Where the checking tool's rounds run, row by row ([RelayCheckPrerequisites.decide]); `CI` plays no part. */
class RelayCheckPrerequisitesTest {
    private fun decide(
        standalone: Boolean = false,
        tool: Boolean = true,
        node: Int? = 24,
        openssl: Boolean = true,
    ) = RelayCheckPrerequisites.decide(standalone, tool, node, openssl)

    @Test
    fun `no switch and everything present, both rounds run`() {
        assertThat(decide()).isEqualTo(Decision.Run)
    }

    @Test
    fun `no switch and one prerequisite missing is a failure naming it, never a skip`() {
        assertThat((decide(node = null) as Decision.Fail).message).contains("Node 18 or later (found none)")
        assertThat((decide(node = 16) as Decision.Fail).message).contains("Node 18 or later (found 16)")
        assertThat((decide(tool = false) as Decision.Fail).message).contains("the checking tool")
        assertThat((decide(openssl = false) as Decision.Fail).message).contains("openssl")
    }

    @Test
    fun `the switch in a copy outside the repository skips the rounds with its reason, and still needs openssl`() {
        assertThat(decide(standalone = true, tool = false, node = null)).isEqualTo(Decision.Skip(RelayCheckPrerequisites.STANDALONE_SKIP))
        assertThat((decide(standalone = true, tool = false, node = null, openssl = false) as Decision.Fail).message)
            .contains("openssl").doesNotContain("Node").doesNotContain("checking tool")
    }

    @Test
    fun `the switch in a repository checkout, where the tool is, is a failure`() {
        assertThat((decide(standalone = true, tool = true) as Decision.Fail).message).contains("the checking tool is here")
    }

    @Test
    fun `this build sets no switch`() {
        assertThat(RelayCheckPrerequisites.standalone).isFalse()
    }
}
