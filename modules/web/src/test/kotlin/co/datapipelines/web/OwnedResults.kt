package co.datapipelines.web

import co.datapipelines.executor.ExecutionResults
import co.datapipelines.executor.ResultBindings
import co.datapipelines.executor.ResultConfig
import co.datapipelines.executor.ResultRetentionPolicy
import co.datapipelines.executor.ResultStore

/** The one result reader over [store], with every execution owning its content: no binding, so no access pins to judge. */
internal fun ownedResults(store: ResultStore): ExecutionResults =
    ExecutionResults(store, ResultBindings.EXECUTION_OWNED, ResultRetentionPolicy(ResultConfig()))
