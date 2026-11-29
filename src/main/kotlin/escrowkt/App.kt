package escrowkt

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.util.UUID

class Deps(val db: Db, val service: EscrowService, val idempotency: IdempotentExecutor, val sweeper: SettlementSweeper)

@Serializable
data class ErrorBody(val error: String, val message: String)

@Serializable
data class CreateParty(val name: String)

@Serializable
data class AmountBody(val amount: Long? = null)

@Serializable
data class SweepBody(val paidItems: Int, val batches: Int, val amount: Long)

@Serializable
data class OpenDispute(val openedBy: String, val reason: String)

@Serializable
data class ResolveDispute(val toSeller: Long, val toBuyer: Long)

val wire = Json { ignoreUnknownKeys = false; encodeDefaults = true }

fun Application.module(deps: Deps) {
    install(ContentNegotiation) { json(wire) }
    install(StatusPages) {
        exception<InvalidRequest> { call, e -> call.respondError(HttpStatusCode.BadRequest, "INVALID_REQUEST", e) }
        exception<kotlinx.serialization.SerializationException> { call, e -> call.respondError(HttpStatusCode.BadRequest, "MALFORMED_BODY", e) }
        exception<NotFound> { call, e -> call.respondError(HttpStatusCode.NotFound, "NOT_FOUND", e) }
        exception<IllegalTransition> { call, e -> call.respondError(HttpStatusCode.Conflict, e.code, e) }
        exception<IdempotencyKeyReuse> { call, e -> call.respondError(HttpStatusCode.UnprocessableEntity, "IDEMPOTENCY_KEY_REUSE", e) }
    }
    routing {
        get("/health") { call.respondText("""{"status":"ok"}""", ContentType.Application.Json) }
        escrowRoutes(deps)
    }
}

private suspend fun ApplicationCall.respondError(status: HttpStatusCode, code: String, e: Throwable) =
    respondText(wire.encodeToString(ErrorBody(code, e.message ?: code)), ContentType.Application.Json, status)

/**
 * Runs a mutating request under its Idempotency-Key. The work and the key row share one
 * transaction. A replay carries the original status and body plus an Idempotent-Replay header.
 */
private suspend fun ApplicationCall.mutating(deps: Deps, work: (Connection, String) -> Pair<HttpStatusCode, String>) {
    val key = request.headers["Idempotency-Key"]?.trim()
    if (key.isNullOrEmpty() || key.length > 200) throw InvalidRequest("Idempotency-Key header is required (1 to 200 characters)")
    val body = receiveText()
    val fingerprint = "${request.httpMethod.value} ${request.path()}\n$body"
    val done = deps.idempotency.execute(key, fingerprint) { c ->
        val (status, json) = work(c, body)
        StoredResponse(status.value, json)
    }
    if (done.replayed) response.header("Idempotent-Replay", "true")
    respondText(done.response.body, ContentType.Application.Json, HttpStatusCode.fromValue(done.response.status))
}

private inline fun <reified T> parse(body: String): T =
    if (body.isBlank()) wire.decodeFromString("{}") else wire.decodeFromString(body)

private fun id(call: ApplicationCall, name: String): UUID = EscrowService.parseId(call.parameters[name] ?: "", name)

private fun Route.escrowRoutes(deps: Deps) {
    val svc = deps.service

    post("/parties") {
        call.mutating(deps) { c, body ->
            val req = parse<CreatePartyOrEmpty>(body)
            HttpStatusCode.Created to wire.encodeToString(svc.createParty(c, req.name))
        }
    }
    post("/escrows") {
        call.mutating(deps) { c, body ->
            HttpStatusCode.Created to wire.encodeToString(svc.createEscrow(c, wire.decodeFromString<CreateEscrow>(body)))
        }
    }
    get("/escrows/{id}") {
        val e = deps.db.tx { svc.getEscrow(it, id(call, "id")) }
        call.respondText(wire.encodeToString(e), ContentType.Application.Json)
    }
    get("/reconcile") {
        val report = deps.db.tx { Reconciliation.run(it) }
        call.respondText(wire.encodeToString(report), ContentType.Application.Json, if (report.ok) HttpStatusCode.OK else HttpStatusCode.InternalServerError)
    }
    post("/settlement/run") {
        call.mutating(deps) { _, _ ->
            val r = deps.sweeper.sweep()
            HttpStatusCode.OK to wire.encodeToString(SweepBody(r.items, r.batches, r.amount))
        }
    }
    route("/escrows/{id}/milestones/{mid}") {
        post("/fund") {
            call.mutating(deps) { c, _ ->
                HttpStatusCode.OK to wire.encodeToString(svc.fund(c, id(call, "id"), id(call, "mid")))
            }
        }
        post("/release") {
            call.mutating(deps) { c, body ->
                HttpStatusCode.OK to wire.encodeToString(svc.release(c, id(call, "id"), id(call, "mid"), parse<AmountBody>(body).amount))
            }
        }
        post("/refund") {
            call.mutating(deps) { c, body ->
                HttpStatusCode.OK to wire.encodeToString(svc.refund(c, id(call, "id"), id(call, "mid"), parse<AmountBody>(body).amount))
            }
        }
        post("/dispute") {
            call.mutating(deps) { c, body ->
                val req = wire.decodeFromString<OpenDispute>(body)
                HttpStatusCode.Created to wire.encodeToString(svc.openDispute(c, id(call, "id"), id(call, "mid"), req.openedBy, req.reason))
            }
        }
        post("/dispute/resolve") {
            call.mutating(deps) { c, body ->
                val req = wire.decodeFromString<ResolveDispute>(body)
                HttpStatusCode.OK to wire.encodeToString(svc.resolveDispute(c, id(call, "id"), id(call, "mid"), req.toSeller, req.toBuyer))
            }
        }
    }
}

@Serializable
private data class CreatePartyOrEmpty(val name: String = "")
