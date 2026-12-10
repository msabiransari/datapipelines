package co.datapipelines.web.api

import co.datapipelines.pipeline.PipelineErrorCodes
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll

/**
 * The 502 logging partition (R6), pinned as a coupling: a code mapped to HTTP 502 is EITHER
 * "the caller's own downstream is down" (logs WARN without a stack, because it is not an
 * operator incident) or "possibly OUR bug" (logs ERROR with the stack, like
 * `query_execution_failed` — the rendered SQL may be the defect).
 *
 * Both sets are named exactly, so a future code added to [ApiErrorCatalog] at 502 fails here
 * until its WARN-vs-ERROR decision is made consciously — a gateway code cannot silently log
 * ERROR+stack (invisible incident-noise regression) or silently WARN (hidden defect).
 */
class ApiErrorCatalogGatewayCodesTest {
    @Test
    fun `gateway codes are exactly the deliberate eight`() {
        ApiErrorCatalog.GATEWAY_CODES shouldContainExactly
            setOf(
                PipelineErrorCodes.Execution.DATASOURCE_UNREACHABLE,
                PipelineErrorCodes.Node.DATASOURCE_CONNECTION_FAILED,
                PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED,
                PipelineErrorCodes.Dashboard.LOOKUP_QUERY_FAILED,
                // #336: the streamed read's finalizing commit was refused — the source
                // connection's failure, not the SQL's and not this process's bug. WARN
                // without a stack, like its connection sibling.
                PipelineErrorCodes.Node.COMMIT_FAILED,
                // #1033: the root's settle of the family's shared local write transaction —
                // the customer database refused the finalize. ERROR with the stack, like node
                // commit_failed: a deferred constraint the pipeline's writes violated can
                // surface only at commit, so the rendered writes can still be the defect.
                PipelineErrorCodes.Execution.LOCAL_WRITE_COMMIT_FAILED,
                // 055: the promotion target did not answer. WARN without a stack — the
                // operator's own peer deployment being down is not a defect in this one.
                PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE,
                // 109 §A: a registered lake table's view creation is recorded as failed — the
                // caller's own object store served unreadable content, which is not a defect
                // in this process either. WARN without a stack.
                PipelineErrorCodes.Datasource.LAKE_TABLE_UNAVAILABLE,
            )
    }

    @Test
    fun `the WARN-demotion set is the caller-downstream subset of gateway codes`() {
        assertAll(
            {
                ApiErrorCatalog.CALLER_DOWNSTREAM_DOWN shouldContainExactly
                    setOf(
                        PipelineErrorCodes.Execution.DATASOURCE_UNREACHABLE,
                        PipelineErrorCodes.Node.DATASOURCE_CONNECTION_FAILED,
                        PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE,
                        PipelineErrorCodes.Datasource.LAKE_TABLE_UNAVAILABLE,
                    )
            },
            { ApiErrorCatalog.CALLER_DOWNSTREAM_DOWN.all { it in ApiErrorCatalog.GATEWAY_CODES } shouldBe true },
        )
    }

    @Test
    fun `every gateway code is classified - the ERROR-with-stack remainder is exactly the our-bug set`() {
        ApiErrorCatalog.GATEWAY_CODES - ApiErrorCatalog.CALLER_DOWNSTREAM_DOWN shouldContainExactly
            setOf(
                PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED,
                PipelineErrorCodes.Dashboard.LOOKUP_QUERY_FAILED,
                // #336: the rendered SQL's batch may be the reason the transaction cannot
                // finalize — like query_execution_failed, possibly our bug, ERROR with stack.
                PipelineErrorCodes.Node.COMMIT_FAILED,
                // #1033: the same shape at the run's own settle — a deferred constraint the
                // pipeline's writes violated can surface only at commit, so the rendered
                // writes can be the defect. ERROR with stack.
                PipelineErrorCodes.Execution.LOCAL_WRITE_COMMIT_FAILED,
            )
    }
}
