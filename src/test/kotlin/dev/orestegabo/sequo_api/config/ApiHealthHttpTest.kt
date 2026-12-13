package dev.orestegabo.sequo_api.config

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.SQLTransientConnectionException
import java.time.Duration
import javax.sql.DataSource
import kotlin.test.assertEquals
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.reset
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "management.endpoint.health.probes.enabled=true",
    "management.endpoint.health.group.readiness.include=readinessState,db",
    "management.endpoint.health.show-details=never",
    "management.endpoint.health.show-components=never",
])
class ApiHealthHttpTest {
    @LocalServerPort private var port = 0
    @MockitoSpyBean(name = "dataSource") private lateinit var dataSource: DataSource
    private val http = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @Test
    fun databaseFailureAffectsReadinessWithoutExposingDiagnosticsOrChangingLiveness() {
        assertStatus("", 200, "UP")
        assertStatus("/readiness", 200, "UP")
        assertStatus("/liveness", 200, "UP")
        assertEquals(403, request("/db").statusCode())
        assertEquals(403, request("/readiness/db").statusCode())

        doThrow(SQLTransientConnectionException("private fixture connection details")).`when`(dataSource).connection
        try {
            await().atMost(Duration.ofSeconds(5)).untilAsserted { assertStatus("/readiness", 503, "DOWN") }
            assertStatus("", 503, "DOWN")
            assertStatus("/liveness", 200, "UP")
        } finally {
            reset(dataSource)
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted { assertStatus("/readiness", 200, "UP") }
    }

    private fun assertStatus(path: String, status: Int, state: String) {
        val response = request(path)
        assertEquals(status, response.statusCode())
        val body = json.readTree(response.body()) as ObjectNode
        if (path.isEmpty()) {
            assertEquals(listOf("liveness", "readiness"), body.path("groups").map { it.asText() })
            body.remove("groups")
        }
        assertEquals(json.readTree("""{"status":"$state"}"""), body)
    }

    private fun request(path: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/actuator/health$path")).timeout(Duration.ofSeconds(4)).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    )
}
