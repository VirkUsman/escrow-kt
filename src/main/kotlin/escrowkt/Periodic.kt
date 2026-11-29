package escrowkt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Duration

object Periodic {
    private val log = LoggerFactory.getLogger(Periodic::class.java)

    /**
     * Runs [block] on the IO dispatcher every [every], forever, until the scope is cancelled. A
     * failure is logged and the loop carries on, so one bad run does not stop settlement.
     */
    fun launch(scope: CoroutineScope, every: Duration, name: String, block: () -> Unit): Job = scope.launch {
        while (true) {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("$name failed, will retry in $every", e)
            }
            delay(every.toMillis())
        }
    }
}
