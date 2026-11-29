package escrowkt

import java.security.MessageDigest
import java.sql.Connection

data class StoredResponse(val status: Int, val body: String)

data class Executed(val response: StoredResponse, val replayed: Boolean)

/** Same key, different request. Maps to HTTP 422. */
class IdempotencyKeyReuse(key: String) : RuntimeException("Idempotency-Key '$key' was already used with a different request")

/**
 * Idempotency for every mutating endpoint.
 *
 * The key row is inserted with ON CONFLICT DO NOTHING inside the transaction that does the work.
 * If another request holds the same key mid-flight, Postgres makes this insert wait until that
 * transaction ends, so a retry racing the original never runs the work twice: it waits, then
 * reads the stored answer. If the original rolled back (validation error, illegal transition) the
 * key row went with it and the retry runs fresh, so only successful responses are remembered.
 */
class IdempotentExecutor(private val db: Db, private val clock: java.time.Clock = java.time.Clock.systemUTC()) {

    suspend fun execute(key: String, requestFingerprint: String, work: (Connection) -> StoredResponse): Executed {
        val hash = sha256(requestFingerprint)
        return db.tx { c ->
            val inserted = c.prepareStatement(
                "INSERT INTO idempotency_keys (key, request_hash, created_at) VALUES (?, ?, ?) ON CONFLICT (key) DO NOTHING",
            ).use { ps ->
                ps.setString(1, key); ps.setString(2, hash)
                ps.setTimestamp(3, java.sql.Timestamp.from(clock.instant()))
                ps.executeUpdate()
            }
            if (inserted == 0) return@tx replay(c, key, hash)
            val response = work(c)
            c.prepareStatement("UPDATE idempotency_keys SET response_status = ?, response_body = ? WHERE key = ?").use { ps ->
                ps.setInt(1, response.status); ps.setString(2, response.body); ps.setString(3, key)
                ps.executeUpdate()
            }
            Executed(response, replayed = false)
        }
    }

    private fun replay(c: Connection, key: String, hash: String): Executed =
        c.prepareStatement("SELECT request_hash, response_status, response_body FROM idempotency_keys WHERE key = ?").use { ps ->
            ps.setString(1, key)
            ps.executeQuery().use { rs ->
                check(rs.next()) { "idempotency key vanished" }
                if (rs.getString(1) != hash) throw IdempotencyKeyReuse(key)
                Executed(StoredResponse(rs.getInt(2), rs.getString(3)), replayed = true)
            }
        }

    companion object {
        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
