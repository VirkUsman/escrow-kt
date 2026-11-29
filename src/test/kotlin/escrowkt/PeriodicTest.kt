package escrowkt

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertTrue

class PeriodicTest {
    @Test
    fun keepsRunningAfterAFailure() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runs = AtomicInteger()
        Periodic.launch(scope, Duration.ofMillis(10), "test") {
            if (runs.incrementAndGet() == 1) error("first run blows up")
        }
        delay(300)
        scope.cancel()
        assertTrue(runs.get() >= 3, "ran ${runs.get()} times")
    }
}
