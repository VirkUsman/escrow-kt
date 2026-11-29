package escrowkt

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

class HealthTest {
    @Test
    fun healthAnswersOk() = testApplication {
        application { module(testDeps()) }
        val r = client.get("/health")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals("""{"status":"ok"}""", r.bodyAsText())
    }
}

fun testDeps(): Deps = Deps(TestDb.db, EscrowService(), IdempotentExecutor(TestDb.db), SettlementSweeper(TestDb.db))
