package dev.orestegabo.sequo_api.config

import jakarta.annotation.PreDestroy
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.sql.DataSource
import org.springframework.boot.health.autoconfigure.contributor.ConditionalOnEnabledHealthIndicator
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.stereotype.Component

@Component("dbHealthIndicator")
@ConditionalOnEnabledHealthIndicator("db")
internal class DatabaseHealthIndicator(private val dataSource: DataSource) : HealthIndicator, AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "sequo-database-health").apply { isDaemon = true }
    }
    private var currentProbe: Future<Health>? = null
    private var startedAt = 0L

    override fun health(): Health {
        return try {
            probe().get(2, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            // The pool or driver may still be busy. Other callers share the same probe.
            Health.down().build()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Health.down().build()
        } catch (_: ExecutionException) {
            Health.down().build()
        } catch (_: RejectedExecutionException) {
            Health.down().build()
        }
    }

    @Synchronized
    private fun probe(): Future<Health> {
        val now = System.nanoTime()
        val previous = currentProbe
        if (previous != null && (!previous.isDone || now - startedAt < TimeUnit.SECONDS.toNanos(1))) return previous

        val next = worker.submit(Callable {
            dataSource.connection.use { connection ->
                if (connection.isValid(1)) Health.up().build() else Health.down().build()
            }
        })
        startedAt = now
        currentProbe = next
        return next
    }

    @PreDestroy
    override fun close() {
        worker.shutdownNow()
    }
}
