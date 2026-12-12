package dev.orestegabo.sequo_api.domain.delivery

import dev.orestegabo.sequo_api.domain.order.OrderDeliveryLifecycleService
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.interceptor.TransactionAspectSupport

@Service
class DirectDeliveryProofService(
    private val delivery: DeliveryMissionService,
    private val pins: DeliveryPinService,
    private val lifecycle: OrderDeliveryLifecycleService,
) {
    @Transactional(isolation = Isolation.READ_COMMITTED)
    fun complete(
        missionId: String,
        actorId: String,
        rawPin: String?,
        proofMetadata: String?,
        idempotencyKey: String?,
    ): DeliveryMissionServiceResult {
        val lock = delivery.lockDelivery(missionId, actorId)
        if (lock is DeliveryMissionServiceResult.Rejected) return lock
        val mission = (lock as DeliveryMissionServiceResult.Success).mission
        if (mission.destinationType != DeliveryMissionRecordDestination.CUSTOMER_ADDRESS) {
            return reject("unsupported_delivery_destination", "Only customer-address missions can be delivered directly.")
        }

        val event = DeliveryMissionEvent.CourierDeliversToCustomer
        val pin = rawPin?.trim()?.takeUnless(String::isBlank)
        val proof = proofMetadata?.takeUnless(String::isBlank)
        delivery.replayIdempotentOperation(missionId, actorId, event, idempotencyKey)?.let { replay ->
            if (replay is DeliveryMissionServiceResult.Success) {
                val deliveredAt = replay.mission.deliveredAt
                if (deliveredAt == null || replay.mission.dropoffProofMetadata?.takeUnless(String::isBlank) != proof ||
                    !pins.matchesCompletionReplay(missionId, deliveredAt, pin)
                ) return reject("idempotency_key_conflict", "This retry differs from the recorded delivery proof.")
                lifecycle.markDeliveredFromMission(replay.mission, actorId)
            }
            return replay
        }

        if (mission.status != DeliveryMissionRecordStatus.PICKED_UP_FROM_SELLER) {
            return reject("invalid_mission_transition", "Only a picked-up mission can be delivered directly.")
        }
        if (mission.deliveryPinRequired == true && pin == null) {
            return reject("delivery_pin_required", "Confirm the recipient's delivery PIN before handing over the parcel.")
        }
        if (pin != null && pin.length == 6 && pin.all { it in '0'..'9' } && proof?.contains(pin) == true) {
            return reject("delivery_proof_contains_pin", "Enter the delivery PIN only in the PIN field.")
        }

        val at = Instant.now().truncatedTo(ChronoUnit.MICROS)
        if (pin != null) {
            val verification = pins.verify(missionId, pin, at)
            if (verification is DeliveryPinResult.Rejected) return reject(verification.code, verification.message)
        }
        val result = delivery.transitionIdempotent(
            missionId = missionId,
            actorId = actorId,
            event = event,
            idempotencyKey = idempotencyKey,
            proof = proof,
            deliveryPinValidated = pin != null,
            at = at,
        )
        if (result is DeliveryMissionServiceResult.Success) {
            lifecycle.markDeliveredFromMission(result.mission, actorId)
        } else if (pin != null) {
            // Any unexpected rejection after verification must preserve the unused credential.
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
        }
        return result
    }

    private fun reject(code: String, message: String) = DeliveryMissionServiceResult.Rejected(code, message)
}
