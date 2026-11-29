package escrowkt

import org.junit.jupiter.api.Tag
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Throughput numbers for the README. Excluded from `test`, run with `./gradlew benchmark`.
 * Postgres is a Testcontainers postgres:16-alpine, so the figures include a Docker network hop
 * and say nothing about a tuned production database.
 */
@Tag("benchmark")
class BenchmarkTest {
    private val fx = Fixtures()
    private val threads = 16
    private val report = StringBuilder()

    @BeforeTest fun clean() = TestDb.reset()

    private fun say(line: String) { println("BENCH $line"); report.appendLine(line) }

    private fun scalar(sql: String): Long = fx.db.txBlocking { c -> c.createStatement().use { st -> st.executeQuery(sql).use { it.next(); it.getLong(1) } } }

    private fun parallel(n: Int, work: (Int) -> Unit): Double {
        val pool = Executors.newFixedThreadPool(n)
        val ready = CountDownLatch(n); val go = CountDownLatch(1)
        val futures = (0 until n).map { i -> pool.submit { ready.countDown(); go.await(); work(i) } }
        ready.await()
        val t0 = System.nanoTime()
        go.countDown()
        futures.forEach { it.get() }
        val seconds = (System.nanoTime() - t0) / 1e9
        pool.shutdown()
        return seconds
    }

    private fun milestones(count: Int, amount: Long = 10_000, feeBps: Int = 250): List<Pair<UUID, UUID>> =
        (0 until count).chunked(40).flatMap { chunk ->
            val e = fx.escrow(List(chunk.size) { amount }, feeBps)
            val id = fx.escrowId(e)
            e.milestones.map { id to UUID.fromString(it.id) }
        }

    @Test
    fun throughput() {
        say("machine: ${Runtime.getRuntime().availableProcessors()} cores, JVM ${System.getProperty("java.version")}, postgres:16-alpine in Docker, Hikari pool 30")

        // Warm up the JIT and the connection pool, then clear the data.
        milestones(80).forEach { (e, m) -> fx.db.txBlocking { fx.service.fund(it, e, m) }; fx.db.txBlocking { fx.service.release(it, e, m, null) } }
        SettlementSweeper(fx.db).sweep()
        TestDb.reset()

        // 1. Funded-and-released milestones per second: fund and release are two transactions each.
        val n = 2_000
        val ms = milestones(n)
        val before = scalar("SELECT count(*) FROM journal_entries")
        val linesBefore = scalar("SELECT count(*) FROM ledger_lines")
        val next = AtomicInteger()
        val secs = parallel(threads) {
            while (true) {
                val i = next.getAndIncrement(); if (i >= n) break
                val (e, m) = ms[i]
                fx.db.txBlocking { c -> fx.service.fund(c, e, m) }
                fx.db.txBlocking { c -> fx.service.release(c, e, m, null) }
            }
        }
        val entries = scalar("SELECT count(*) FROM journal_entries") - before
        val lines = scalar("SELECT count(*) FROM ledger_lines") - linesBefore
        say("lifecycle: $n milestones funded and fully released by $threads threads in %.2f s = %.0f milestones/s".format(secs, n / secs))
        say("ledger: $entries journal entries and $lines lines in the same run = %.0f entries/s, %.0f lines/s".format(entries / secs, lines / secs))
        assertEquals(2L * n, entries)

        // 2. Settlement: pay out the backlog with 1 sweeper, then the same shape with 2 and 4.
        for (sweepers in listOf(1, 2, 4)) {
            if (sweepers > 1) { TestDb.reset(); val again = milestones(n); releaseAll(again) }
            val pending = scalar("SELECT count(*) FROM payout_items WHERE status = 'PENDING'")
            val s = parallel(sweepers) { SettlementSweeper(fx.db, batchSize = 500).sweep() }
            say("sweep: $pending payout items with $sweepers sweeper(s), batch 500 in %.2f s = %.0f items/s".format(s, pending / s))
            assertEquals(0, scalar("SELECT count(*) FROM payout_items WHERE status = 'PENDING'"))
            assertEquals(pending, scalar("SELECT count(settled_entry_id) FROM payout_items"))
        }

        // 3. Worst case: every thread hits the same milestone, so the row lock serialises them.
        TestDb.reset()
        val (e, m) = milestones(1, amount = 1_000_000, feeBps = 0).single()
        fx.db.txBlocking { fx.service.fund(it, e, m) }
        val per = 150
        val hot = parallel(threads) { repeat(per) { fx.db.txBlocking { c -> fx.service.release(c, e, m, 1) } } }
        val ops = threads * per
        say("contended: $ops one-unit releases on ONE milestone from $threads threads in %.2f s = %.0f releases/s".format(hot, ops / hot))
        val ms1 = fx.db.txBlocking { fx.service.milestone(it, m) }
        assertEquals(ops.toLong(), ms1.releasedAmount)
        assertTrue(fx.db.txBlocking { Reconciliation.run(it) }.ok)

        File("build").mkdirs()
        File("build/benchmark.txt").writeText(report.toString())
    }

    private fun releaseAll(ms: List<Pair<UUID, UUID>>) {
        val next = AtomicInteger()
        parallel(threads) {
            while (true) {
                val i = next.getAndIncrement(); if (i >= ms.size) break
                val (e, m) = ms[i]
                fx.db.txBlocking { c -> fx.service.fund(c, e, m) }
                fx.db.txBlocking { c -> fx.service.release(c, e, m, null) }
            }
        }
    }
}
