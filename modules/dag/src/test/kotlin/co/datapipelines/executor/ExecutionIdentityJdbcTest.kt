package co.datapipelines.executor

import co.datapipelines.datasources.IdentityBind
import co.datapipelines.datasources.IdentityStatementScope
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import java.sql.Statement
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ExecutionIdentityJdbcTest {
    @Test
    fun `resumption restores the scope on the performing thread and leaves that worker clean`() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            runBlocking {
                val identity = IdentityBind("IDENTITY-RESUMPTION-f26")
                withContext(ExecutionIdentityJdbc.forIdentity(identity)) {
                    withContext(worker) {
                        IdentityStatementScope.boundIdentity shouldBe identity
                        IdentityStatementScope.strict shouldBe true
                    }
                }
                withContext(worker) { IdentityStatementScope.strict shouldBe false }
            }
        }
    }

    @Test
    fun `first cancel and watcher reissue enter protection on their own threads`() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
            runBlocking {
                val handle = InMemoryCancellationRegistry().register(UUID.randomUUID())
                val registered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val cancels = LinkedBlockingQueue<Pair<Thread, Boolean>>()
                val statement = mockk<Statement>()
                every { statement.cancel() } answers {
                    cancels.add(Thread.currentThread() to IdentityStatementScope.strict)
                }
                val identity = IdentityBind("IDENTITY-CANCEL-c32")
                val running =
                    launch(worker + ExecutionIdentityJdbc.forIdentity(identity)) {
                        handle.withStatement("node", statement) {
                            registered.complete(Unit)
                            release.await()
                        }
                    }
                try {
                    registered.await()
                    IdentityStatementScope.strict shouldBe false
                    handle.cancelStatements()
                    cancels.poll(2, TimeUnit.SECONDS) shouldBe (Thread.currentThread() to true)
                    val reissued = requireNotNull(cancels.poll(2, TimeUnit.SECONDS))
                    (reissued.first == Thread.currentThread()) shouldBe false
                    reissued.second shouldBe true
                } finally {
                    release.complete(Unit)
                    running.join()
                }
            }
        }
    }
}
