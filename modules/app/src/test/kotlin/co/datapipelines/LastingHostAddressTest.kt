package co.datapipelines

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** #1389 — which of a machine's addresses a whole test run can rely on. The addresses are examples, not this machine's. */
class LastingHostAddressTest {
    private val firstBridge = HostAddress("br-434f3a59bd21", "172.21.0.1")
    private val secondBridge = HostAddress("br-9191efae7d92", "172.22.0.1")
    private val containerEnd = HostAddress("veth1a2b3c4", "172.23.0.1")
    private val dockerDefault = HostAddress("docker0", "172.17.0.1")
    private val physical = HostAddress("eth0", "192.168.1.10")

    @Test
    fun `a physical interface listed after two network bridges is chosen`() {
        LastingHostAddress.choose(listOf(firstBridge, secondBridge, physical)) shouldBe physical
    }

    @Test
    fun `a physical interface is preferred to the default bridge listed before it`() {
        LastingHostAddress.choose(listOf(dockerDefault, physical)) shouldBe physical
    }

    @Test
    fun `the default bridge is chosen when only network bridges stand beside it`() {
        LastingHostAddress.choose(listOf(firstBridge, dockerDefault, secondBridge)) shouldBe dockerDefault
    }

    @Test
    fun `network bridges and container ends alone give no address`() {
        LastingHostAddress.choose(listOf(firstBridge, containerEnd, secondBridge)) shouldBe null
    }

    @Test
    fun `a machine with no candidate gives no address`() {
        LastingHostAddress.choose(emptyList()) shouldBe null
    }
}
