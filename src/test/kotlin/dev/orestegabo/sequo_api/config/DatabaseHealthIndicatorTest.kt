package dev.orestegabo.sequo_api.config

import java.sql.Connection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.springframework.boot.health.contributor.Status

class DatabaseHealthIndicatorTest {
    @Test
    fun blockedPoolDoesNotHoldProbesOpenOrStartDuplicateConnectionChecks() {
        val dataSource = mock(DataSource::class.java)
        val connection = mock(Connection::class.java)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        doAnswer {
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            connection
        }.`when`(dataSource).connection

        DatabaseHealthIndicator(dataSource).use { indicator ->
            Executors.newFixedThreadPool(2).use { clients ->
                try {
                    val first = clients.submit<Status> { indicator.health().status }
                    assertTrue(started.await(2, TimeUnit.SECONDS))
                    val second = clients.submit<Status> { indicator.health().status }
                    assertEquals(Status.DOWN, first.get(4, TimeUnit.SECONDS))
                    assertEquals(Status.DOWN, second.get(4, TimeUnit.SECONDS))
                    verify(dataSource, times(1)).connection
                } finally {
                    release.countDown()
                }
            }
        }
    }
}
