package co.datapipelines.application.pages

import io.kotest.matchers.shouldBe
import java.sql.Connection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** Checkout seam: opens the real connection, then parks uninterruptibly until the test lets it return. */
internal class LateCheckout {
    private class Gate {
        val opened = LinkedBlockingQueue<Connection>()
        val proceed = CountDownLatch(1)
    }

    @Volatile
    private var gate: Gate? = null

    fun hold() {
        gate = Gate()
    }

    fun passThrough() {
        gate = null
    }

    fun open(source: DataSource): Connection {
        val current = gate
        val connection = source.connection
        if (current == null) return connection
        current.opened.add(connection)
        while (true) {
            try {
                current.proceed.await()
                return connection
            } catch (_: InterruptedException) {
                // A completed driver call ignores a late cancel; keep the flag clear as that call would.
            }
        }
    }

    fun awaitOpened() {
        val current = checkNotNull(gate)
        awaitTrue { current.opened.isNotEmpty() }
    }

    fun releaseAfterDeadline(): Connection {
        val current = checkNotNull(gate)
        val connection = checkNotNull(current.opened.poll(5, TimeUnit.SECONDS)) { "checkout never opened a connection" }
        current.proceed.countDown()
        return connection
    }
}

internal fun awaitTrue(condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
    condition() shouldBe true
}
