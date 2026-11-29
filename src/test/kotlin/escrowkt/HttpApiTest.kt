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
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HttpApiTest {
    @BeforeTest fun clean() = TestDb.reset()

    private suspend fun HttpClient.send(path: String, key: String?, body: String = ""): HttpResponse = post(path) {
        contentType(ContentType.Application.Json)
        if (key != null) header("Idempotency-Key", key)
        setBody(body)
    }

    private fun ApplicationTestBuilder.app() = application { module(testDeps()) }

    @Test
    fun fullLifecycleOverHttp() = testApplication {
        app()
        val b = Json.parseToJsonElement(client.send("/parties", "p-b", """{"name":"Buyer"}""").bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
        val s = Json.parseToJsonElement(client.send("/parties", "p-s", """{"name":"Seller"}""").bodyAsText()).jsonObject["id"]!!.jsonPrimitive.content
        val create = client.send(
            "/escrows", "e1",
            """{"buyerId":"$b","sellerId":"$s","currency":"EUR","milestones":[{"title":"design","amount":12000},{"title":"build","amount":30000}]}""",
        )
        assertEquals(HttpStatusCode.Created, create.status)
        val escrow = Json.parseToJsonElement(create.bodyAsText()).jsonObject
        val eid = escrow["id"]!!.jsonPrimitive.content
        val m1 = escrow["milestones"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content
        val base = "/escrows/$eid/milestones/$m1"

        assertEquals(HttpStatusCode.OK, client.send("$base/fund", "f1").status)
        val part = client.send("$base/release", "r1", """{"amount":5000}""")
        assertEquals(HttpStatusCode.OK, part.status)
        assertEquals("PART_SETTLED", Json.parseToJsonElement(part.bodyAsText()).jsonObject["state"]!!.jsonPrimitive.content)

        val over = client.send("$base/release", "r2", """{"amount":9000}""")
        assertEquals(HttpStatusCode.Conflict, over.status)
        assertEquals("EXCEEDS_REMAINING", Json.parseToJsonElement(over.bodyAsText()).jsonObject["error"]!!.jsonPrimitive.content)

        val fetched = Json.parseToJsonElement(client.get("/escrows/$eid").bodyAsText()).jsonObject
        assertEquals(7000, fetched["milestones"]!!.jsonArray[0].jsonObject["remaining"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun mutatingEndpointsNeedAnIdempotencyKey() = testApplication {
        app()
        val r = client.send("/parties", null, """{"name":"x"}""")
        assertEquals(HttpStatusCode.BadRequest, r.status)
    }

    @Test
    fun replayReturnsTheSameBodyAndMarksIt() = testApplication {
        app()
        val first = client.send("/parties", "same", """{"name":"Zed"}""")
        val second = client.send("/parties", "same", """{"name":"Zed"}""")
        assertEquals(HttpStatusCode.Created, second.status)
        assertEquals(first.bodyAsText(), second.bodyAsText())
        assertNull(first.headers["Idempotent-Replay"])
        assertEquals("true", second.headers["Idempotent-Replay"])
        val count = TestDb.db.txBlocking { c -> c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM parties").use { it.next(); it.getInt(1) } } }
        assertEquals(1, count)
    }

    @Test
    fun sameKeyDifferentBodyIs422() = testApplication {
        app()
        client.send("/parties", "k", """{"name":"A"}""")
        assertEquals(HttpStatusCode.UnprocessableEntity, client.send("/parties", "k", """{"name":"B"}""").status)
    }

    @Test
    fun badInputAndUnknownIdsGetClearStatuses() = testApplication {
        app()
        assertEquals(HttpStatusCode.BadRequest, client.send("/parties", "a", """{"name":"  "}""").status)
        assertEquals(HttpStatusCode.BadRequest, client.send("/escrows", "b", "{not json").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/escrows/${java.util.UUID.randomUUID()}").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/escrows/not-a-uuid").status)
    }
}
