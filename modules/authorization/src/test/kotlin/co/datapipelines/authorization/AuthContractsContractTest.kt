package co.datapipelines.authorization

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AuthContractsContractTest {
    @Test
    fun `registration refuses a manifest missing a tool policy and identifies the tool`() {
        val registrations =
            listOf(
                OperationRegistration(id = "record.read", policyId = "record-reader"),
                OperationRegistration(id = "record_inspect_tool", policyId = null),
            )

        assertEquals(listOf("record_inspect_tool"), operationsWithoutPolicy(registrations))
    }
}
