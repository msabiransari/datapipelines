package co.datapipelines.mcp

import co.datapipelines.executor.ResultReader

/** Who is reading a stored result over MCP (#1288): the authenticated key's owner, in the key's workspace. */
internal fun McpToolContext.resultReader(): ResultReader =
    ResultReader(principal.userId, principal.requireWorkspace().id, ResultReader.MCP)
