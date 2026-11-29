package escrowkt

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

fun main() {
    val url = System.getenv("DATABASE_URL") ?: "jdbc:postgresql://localhost:5432/escrow"
    val user = System.getenv("DB_USER") ?: "escrow"
    val password = System.getenv("DB_PASSWORD") ?: "escrow"
    val port = System.getenv("PORT")?.toInt() ?: 8080

    val db = Db.connect(url, user, password)
    Db.migrate(db.dataSource)
    val clock = Clock.systemUTC()
    val deps = Deps(db, EscrowService(clock), IdempotentExecutor(db, clock), SettlementSweeper(db, clock))
    // Several instances can run this loop at once: the sweeper claims rows with SKIP LOCKED.
    val sweepSeconds = System.getenv("SWEEP_SECONDS")?.toLong() ?: 10L
    val log = LoggerFactory.getLogger("escrowkt.Main")
    val background = CoroutineScope(SupervisorJob())
    Periodic.launch(background, Duration.ofSeconds(sweepSeconds), "settlement sweep") {
        val r = deps.sweeper.sweep()
        if (r.items > 0) log.info("paid {} payouts ({} minor units) in {} batches", r.items, r.amount, r.batches)
    }
    Runtime.getRuntime().addShutdownHook(Thread { background.cancel() })
    embeddedServer(Netty, port = port) { module(deps) }.start(wait = true)
}
