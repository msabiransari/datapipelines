package co.datapipelines.mcp

import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.KeyRole
import io.kotest.matchers.shouldBe
import io.modelcontextprotocol.spec.McpError
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class DashboardTestCancellationRegistryTest {
    private val registry = DashboardTestCancellationRegistry()
    private val requestId = "a0ed4f39-e518-4878-8d61-e41434ca4631"
    private val owner = context(McpFixtures.KEY_ID)

    @Test
    fun `only the same independently authorized credential and exact wire spelling can cancel`() {
        val sibling = context(McpFixtures.OTHER_KEY_ID)
        val foreign = context(McpFixtures.KEY_ID, workspace = UUID.randomUUID())
        registry.register(owner, requestId).use { target ->
            registry.register(sibling, requestId).use { other ->
                registry.register(foreign, requestId).use { outside ->
                    registry.cancel(owner, requestId.uppercase())
                    registry.cancel(owner.copy(principal = owner.principal.copy(keyRole = KeyRole.PROMOTER)), requestId)
                    DashboardTestCancellationRegistry().cancel(owner, requestId)
                    target.cancelled.isCompleted shouldBe false
                    registry.cancel(owner, requestId)
                    target.cancelled.isCompleted shouldBe true
                    other.cancelled.isCompleted shouldBe false
                    outside.cancelled.isCompleted shouldBe false
                }
            }
        }
        registry.activeHandles shouldBe 0
    }

    @Test
    fun `duplicate ids leave the original generation and respect the JSON type`() {
        registry.register(owner, 42).use { original ->
            registry.register(owner, "42").use { text ->
                val error = assertThrows<McpError> { registry.register(owner, 42L) }
                error.jsonRpcError.code() shouldBe -32600
                registry.cancel(owner, 42L)
                registry.cancel(owner, "42")
                original.cancelled.isCompleted shouldBe false
                text.cancelled.isCompleted shouldBe false
                registry.activeHandles shouldBe 2
            }
        }
        registry.activeHandles shouldBe 0
    }

    @Test
    fun `closing an old generation cannot remove the next handle`() {
        val original = registry.register(owner, requestId)
        original.close()
        registry.cancel(owner, requestId)
        original.cancelled.isCompleted shouldBe false
        registry.register(owner, requestId).use { next ->
            original.close()
            registry.cancel(owner, requestId)
            next.cancelled.isCompleted shouldBe true
        }
    }

    private fun context(
        key: String,
        workspace: UUID = McpFixtures.WORKSPACE_ID,
    ): McpToolContext {
        val fixture = McpFixtures.ctx(keyId = key, workspace = McpFixtures.WORKSPACE.copy(id = workspace))
        return fixture.copy(principal = fixture.principal.copy(keyKind = ApiKeyKind.MCP, keyRole = KeyRole.AUTHOR))
    }
}
