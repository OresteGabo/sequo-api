package dev.orestegabo.sequo_api.domain.loyalty

import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.hasRole
import dev.orestegabo.sequo_api.domain.order.CustomerOrderDelivered
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.returns.ReturnStatus
import dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitApplicationRepository
import dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitApplicationStatus
import dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Clock
import java.time.Instant
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.event.EventListener
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@Component
class CustomerBenefitsProgram(
    @Value("\${sequo.customer-benefits.enabled:false}") val enabled: Boolean,
    @Value("\${sequo.customer-benefits.point-value-cfa:25}") internal val pointValueCfa: Int,
) {
    init {
        require(pointValueCfa > 0) { "Customer loyalty point value must be positive." }
    }
}

@Entity
@Table(name = "customer_loyalty_awards")
class CustomerLoyaltyAwardRecord(
    @Id @Column(name = "order_id") val orderId: String,
    @Column(name = "customer_id", nullable = false) val customerId: String,
    @Column(nullable = false) val points: Int,
    @Column(name = "earned_at", nullable = false) val earnedAt: Instant,
    @Column(name = "available_at", nullable = false) val availableAt: Instant,
)

interface CustomerLoyaltyAwardRepository : JpaRepository<CustomerLoyaltyAwardRecord, String> {
    @Query("""
        select coalesce(sum(a.points), 0)
        from CustomerLoyaltyAwardRecord a, CustomerOrderRecord o
        where a.customerId = :customerId and o.id = a.orderId and a.availableAt <= :now
        and o.orderStatus <> :refunded
        and not exists (
            select r.id from ReturnRequestRecord r where r.orderId = a.orderId and r.status <> :rejected
        )
    """)
    fun spendableAwards(
        customerId: String,
        now: Instant,
        refunded: CustomerOrderStatus,
        rejected: ReturnStatus,
    ): Long

    @Query("select coalesce(sum(a.points), 0) from CustomerLoyaltyAwardRecord a where a.customerId = :customerId and a.availableAt > :now")
    fun pendingAwards(customerId: String, now: Instant): Long
}

data class CustomerLoyaltyBalance(val enabled: Boolean, val availablePoints: Long, val pendingPoints: Long)

internal data class LoyaltyRedemption(val points: Int = 0, val discountCfa: Int = 0)

@Service
class CustomerLoyaltyService(
    private val program: CustomerBenefitsProgram,
    private val awards: CustomerLoyaltyAwardRepository,
    private val applications: DeliveryBenefitApplicationRepository,
    @Qualifier("benefitsClock") private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun balance(customerId: String): CustomerLoyaltyBalance {
        if (!program.enabled) return CustomerLoyaltyBalance(false, 0, 0)
        val now = clock.instant()
        return CustomerLoyaltyBalance(true, available(customerId, now), awards.pendingAwards(customerId, now))
    }

    internal fun redemption(customerId: String, deliveryFeeCfa: Int, now: Instant): LoyaltyRedemption {
        if (!program.enabled || deliveryFeeCfa < program.pointValueCfa) return LoyaltyRedemption()
        val points = minOf(available(customerId, now), (deliveryFeeCfa / program.pointValueCfa).toLong()).toInt()
        return LoyaltyRedemption(points, points * program.pointValueCfa)
    }

    private fun available(customerId: String, now: Instant): Long =
        (awards.spendableAwards(customerId, now, CustomerOrderStatus.REFUNDED, ReturnStatus.Rejected) - applications.usedCustomerLoyaltyPoints(
            customerId, DeliveryBenefitApplicationStatus.RELEASED, CustomerOrderStatus.CANCELLED,
        )).coerceAtLeast(0)

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    internal fun onOrderDelivered(event: CustomerOrderDelivered) {
        if (!program.enabled || isNoFundsTestOrder(event.paymentReference)) return
        val points = earnedLoyaltyPoints(event.itemSubtotalCfa)
        if (points == 0 || awards.existsById(event.orderId)) return
        awards.save(CustomerLoyaltyAwardRecord(event.orderId, event.customerId, points, event.deliveredAt, event.returnWindowEndsAt))
    }
}

internal fun earnedLoyaltyPoints(itemSubtotalCfa: Int): Int =
    if (itemSubtotalCfa < 5_000) 0 else maxOf(1, itemSubtotalCfa / 10_000)

@RestController
class CustomerLoyaltyController(private val loyalty: CustomerLoyaltyService) {
    @GetMapping("/api/customer/loyalty")
    fun balance(authentication: Authentication?): ResponseEntity<Any> = when {
        authentication == null -> ResponseEntity.status(401).build()
        !authentication.hasRole(RoleCode.CUSTOMER) -> ResponseEntity.status(403).build()
        else -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(loyalty.balance(authentication.name))
    }
}
