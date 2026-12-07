package co.datapipelines.web.dashboards.runtime

import co.datapipelines.parameters.EndUserReading
import co.datapipelines.parameters.EndUserReadings
import co.datapipelines.parameters.SetPreflight
import io.mockk.every
import io.mockk.mockk

/** Shared doubles for the dashboard runtime's unit tests. */
internal object RuntimeFixtures {
    /** #1135 D3 — a set reading that never reads the end user: the runtime's earlier behaviour, for tests about other things. */
    fun nonReadingSets(): EndUserReadings =
        mockk {
            every { of(any(), any()) } returns EndUserReading.DOES_NOT_READ
            every { preflight(any(), any()) } returns preflight(EndUserReading.DOES_NOT_READ)
        }

    /** #1135 r3 F1 — a preflight with [reading]; its template read is never used by a test that mocks the evaluator. */
    fun preflight(reading: EndUserReading): SetPreflight = mockk { every { this@mockk.reading } returns reading }
}
