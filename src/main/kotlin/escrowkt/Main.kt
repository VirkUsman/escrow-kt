package escrowkt

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import java.time.Clock

fun main() {
    val url = System.getenv("DATABASE_URL") ?: "jdbc:postgresql://localhost:5432/escrow"
    val user = System.getenv("DB_USER") ?: "escrow"
    val password = System.getenv("DB_PASSWORD") ?: "escrow"
    val port = System.getenv("PORT")?.toInt() ?: 8080

    val db = Db.connect(url, user, password)
    Db.migrate(db.dataSource)
    val clock = Clock.systemUTC()
    val deps = Deps(db, EscrowService(clock), IdempotentExecutor(db, clock), SettlementSweeper(db, clock))
    embeddedServer(Netty, port = port) { module(deps) }.start(wait = true)
}
