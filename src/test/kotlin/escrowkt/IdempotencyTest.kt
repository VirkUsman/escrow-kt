package escrowkt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IdempotencyTest {
    private val exec = IdempotentExecutor(TestDb.db)
    @BeforeTest fun clean() = TestDb.reset()

    @Test
    fun replayReturnsTheStoredAnswerWithoutRunningTheWorkAgain() = runBlocking {
        val runs = AtomicInteger()
        val work = { _: java.sql.Connection -> StoredResponse(201, """{"n":${runs.incrementAndGet()}}""") }
        val first = exec.execute("k1", "POST /x {}", work)
        val second = exec.execute("k1", "POST /x {}", work)
        assertEquals(1, runs.get())
        assertEquals(false, first.replayed)
        assertEquals(true, second.replayed)
        assertEquals(first.response, second.response)
    }

    @Test
    fun sameKeyWithADifferentRequestIsRefused() = runBlocking {
        exec.execute("k2", "POST /x {\"a\":1}") { StoredResponse(200, "{}") }
        assertFailsWith<IdempotencyKeyReuse> { exec.execute("k2", "POST /x {\"a\":2}") { StoredResponse(200, "{}") } }
        assertFailsWith<IdempotencyKeyReuse> { exec.execute("k2", "POST /y {\"a\":1}") { StoredResponse(200, "{}") } }
    }

    @Test
    fun aFailedAttemptDoesNotBurnTheKey() = runBlocking {
        assertFailsWith<InvalidRequest> { exec.execute("k3", "POST /x {}") { throw InvalidRequest("nope") } }
        val ok = exec.execute("k3", "POST /x {}") { StoredResponse(200, "{}") }
        assertEquals(false, ok.replayed)
    }

    @Test
    fun parallelRetriesOfOneKeyRunTheWorkOnce() = runBlocking {
        val runs = AtomicInteger()
        val results = (1..24).map {
            async(Dispatchers.Default) {
                exec.execute("k4", "POST /x {}") {
                    Thread.sleep(20)
                    StoredResponse(200, """{"n":${runs.incrementAndGet()}}""")
                }
            }
        }.awaitAll()
        assertEquals(1, runs.get())
        assertEquals(1, results.count { !it.replayed })
        assertTrue(results.all { it.response.body == """{"n":1}""" })
    }
}
