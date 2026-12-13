package dev.orestegabo.sequo_api.domain.delivery

import jakarta.persistence.LockModeType
import java.time.Instant
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query

interface AutomaticDispatchCandidate {
    val id: String
    val orderId: String
    val updatedAt: Instant
}

interface MerchantSubOrderRepository : JpaRepository<MerchantSubOrder, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from MerchantSubOrder s where s.id = :id")
    fun lockForAction(id: String): MerchantSubOrder?

    @Query("select s.orderId from MerchantSubOrder s where s.id = :id")
    fun findOrderIdForAction(id: String): String?

    @Query("select s.merchantId from MerchantSubOrder s where s.id = :id")
    fun findMerchantIdForAction(id: String): String?

    @Query("select s.id from MerchantSubOrder s where s.orderId = :orderId order by s.id")
    fun findIdsForOrder(orderId: String): List<String>

    @Query("select s.id from MerchantSubOrder s join s.order parent where s.status = dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderStatus.MERCHANT_PENDING and s.responseDeadlineAt <= :at and s.responseExpiredAt is null and parent.paymentStatus = dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus.Validated and parent.orderStatus = dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT order by s.responseDeadlineAt, s.id")
    fun findDueResponseIds(at: Instant, pageable: Pageable): List<String>

    @Query("""
        select s.id as id, s.orderId as orderId, s.updatedAt as updatedAt
        from MerchantSubOrder s join s.order parent
        where s.status = dev.orestegabo.sequo_api.domain.delivery.MerchantSubOrderStatus.PACKED_READY
          and s.handedToCourierAt is null
          and s.packageCount > 0
          and parent.paymentStatus = dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus.Validated
          and parent.orderStatus = dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus.ACCEPTED_FOR_FULFILLMENT
          and parent.route <> dev.orestegabo.sequo_api.domain.order.OrderRoute.Pickup
          and (s.updatedAt > :afterUpdatedAt or (s.updatedAt = :afterUpdatedAt and s.id > :afterId))
          and not exists (
              select m.id from DeliveryMission m
              where m.merchantSubOrderId = s.id
                and (m.status <> dev.orestegabo.sequo_api.domain.delivery.DeliveryMissionRecordStatus.CREATED
                     or m.courierId is not null or m.assignedAt is not null or m.offerAttempt <> 0)
          )
        order by s.updatedAt, s.id
    """)
    fun findAutomaticDispatchCandidates(
        afterUpdatedAt: Instant,
        afterId: String,
        pageable: Pageable,
    ): List<AutomaticDispatchCandidate>

    fun existsByOrderIdAndResponseDisposition(orderId: String, responseDisposition: String): Boolean

    fun findBySubOrderCode(subOrderCode: String): MerchantSubOrder?

    fun findByOrderId(orderId: String): List<MerchantSubOrder>

    fun countByStatusIn(statuses: Collection<MerchantSubOrderStatus>): Long

    fun findTop20ByStatusInOrderByUpdatedAtAsc(statuses: Collection<MerchantSubOrderStatus>): List<MerchantSubOrder>

    fun findTop200ByStatusInOrderByUpdatedAtAsc(statuses: Collection<MerchantSubOrderStatus>): List<MerchantSubOrder>

    fun findTop200ByStatusOrderByUpdatedAtAsc(status: MerchantSubOrderStatus): List<MerchantSubOrder>

    fun findByMerchantIdAndStatusInOrderByUpdatedAtDesc(
        merchantId: String,
        statuses: Collection<MerchantSubOrderStatus>,
    ): List<MerchantSubOrder>
}
