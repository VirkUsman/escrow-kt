package escrowkt

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class HttpDisputeTest {
    @BeforeTest fun clean() = TestDb.reset()

    private suspend fun HttpClient.send(path: String, key: String, body: String = ""): HttpResponse = post(path) {
        contentType(ContentType.Application.Json); header("Idempotency-Key", key); setBody(body)
    }

    private suspend fun HttpResponse.field(name: String) = Json.parseToJsonElement(bodyAsText()).jsonObject[name]!!.jsonPrimitive.content

    @Test
    fun disputeFreezesResolveSplitsAndSweepPays() = testApplication {
        application { module(testDeps()) }
        val buyer = client.send("/parties", "b", """{"name":"Buyer"}""").field("id")
        val seller = client.send("/parties", "s", """{"name":"Seller"}""").field("id")
        val platform = client.send("/parties", "p", """{"name":"Platform"}""").field("id")
        val created = client.send(
            "/escrows", "e",
            """{"buyerId":"$buyer","sellerId":"$seller","feePartyId":"$platform","feeBps":500,"currency":"USD","milestones":[{"title":"all","amount":20000}]}""",
        )
        val eid = created.field("id")
        val mid = Json.parseToJsonElement(created.bodyAsText()).jsonObject["milestones"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content
        val base = "/escrows/$eid/milestones/$mid"

        assertEquals(HttpStatusCode.OK, client.send("$base/fund", "f").status)
        assertEquals(HttpStatusCode.Created, client.send("$base/dispute", "d", """{"openedBy":"$buyer","reason":"incomplete"}""").status)

        val held = client.send("$base/release", "r1", "{}")
        assertEquals(HttpStatusCode.Conflict, held.status)
        assertEquals("DISPUTE_HOLD", held.field("error"))
        assertEquals(HttpStatusCode.Conflict, client.send("$base/refund", "r2", "{}").status)

        assertEquals(HttpStatusCode.BadRequest, client.send("$base/dispute/resolve", "x1", """{"toSeller":1,"toBuyer":1}""").status)
        val resolved = client.send("$base/dispute/resolve", "x2", """{"toSeller":15000,"toBuyer":5000}""")
        assertEquals(HttpStatusCode.OK, resolved.status)
        assertEquals("RESOLVED", resolved.field("status"))

        val swept = client.send("/settlement/run", "run1")
        assertEquals(HttpStatusCode.OK, swept.status)
        assertEquals("3", swept.field("paidItems"))
        assertEquals("20000", swept.field("amount"))

        val rec = client.get("/reconcile")
        assertEquals(HttpStatusCode.OK, rec.status)
        assertEquals("true", rec.field("ok"))
    }

    @Test
    fun retriedReleaseDoesNotReleaseTwice() = testApplication {
        application { module(testDeps()) }
        val buyer = client.send("/parties", "b", """{"name":"Buyer"}""").field("id")
        val seller = client.send("/parties", "s", """{"name":"Seller"}""").field("id")
        val created = client.send("/escrows", "e", """{"buyerId":"$buyer","sellerId":"$seller","currency":"GBP","milestones":[{"title":"x","amount":10000}]}""")
        val eid = created.field("id")
        val mid = Json.parseToJsonElement(created.bodyAsText()).jsonObject["milestones"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content
        val base = "/escrows/$eid/milestones/$mid"
        client.send("$base/fund", "f")

        val a = client.send("$base/release", "rel-1", """{"amount":4000}""")
        val b = client.send("$base/release", "rel-1", """{"amount":4000}""")
        assertEquals(a.bodyAsText(), b.bodyAsText())
        assertEquals("true", b.headers["Idempotent-Replay"])
        val state = Json.parseToJsonElement(client.get("/escrows/$eid").bodyAsText()).jsonObject["milestones"]!!.jsonArray[0].jsonObject
        assertEquals("4000", state["releasedAmount"]!!.jsonPrimitive.content)

        assertEquals(HttpStatusCode.UnprocessableEntity, client.send("$base/release", "rel-1", """{"amount":5000}""").status)
        assertEquals(HttpStatusCode.OK, client.send("$base/release", "rel-2", """{"amount":5000}""").status)
    }
}
