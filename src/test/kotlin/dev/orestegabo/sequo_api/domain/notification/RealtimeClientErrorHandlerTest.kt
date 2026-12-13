package dev.orestegabo.sequo_api.domain.notification

import dev.orestegabo.sequo_api.config.ApiRequestContext
import java.util.UUID
import org.springframework.messaging.Message
import org.springframework.messaging.simp.stomp.StompCommand
import org.springframework.messaging.simp.stomp.StompHeaderAccessor
import org.springframework.messaging.support.MessageBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RealtimeClientErrorHandlerTest {
    private val handler = RealtimeClientErrorHandler()

    @Test
    fun clientProcessingFailurePreservesReceiptWithoutDisclosingExceptionDetails() {
        val request = StompHeaderAccessor.create(StompCommand.SUBSCRIBE).apply { receipt = "fixture-receipt" }
        val error = handler.handleClientMessageProcessingError(
            MessageBuilder.createMessage(ByteArray(0), request.messageHeaders),
            IllegalStateException("Data access failure at /private/test/runtime.properties"),
        )

        assertSafeFrame(error)
    }

    @Test
    fun brokerErrorDiscardsItsOriginalMessageAndPayload() {
        val brokerError = StompHeaderAccessor.create(StompCommand.ERROR).apply {
            receiptId = "fixture-receipt"
            message = "Filesystem or SQL error"
            setNativeHeader("debug-info", "/private/test/")
        }
        val error = handler.handleErrorMessageToClient(
            MessageBuilder.createMessage("Internal broker error payload".encodeToByteArray(), brokerError.messageHeaders),
        )

        assertSafeFrame(error)
    }

    private fun assertSafeFrame(error: Message<ByteArray>) {
        val headers = StompHeaderAccessor.wrap(error)
        assertEquals(StompCommand.ERROR, headers.command)
        assertEquals("fixture-receipt", headers.receiptId)
        assertEquals("Live updates were interrupted. Reconnect to try again.", headers.message)
        assertEquals(null, headers.getFirstNativeHeader("debug-info"))
        assertTrue(error.payload.isEmpty())
        val requestId = requireNotNull(headers.getFirstNativeHeader(ApiRequestContext.HEADER))
        assertEquals(requestId, UUID.fromString(requestId).toString())
    }
}
