package dev.orestegabo.sequo_api.domain.referral

import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.domain.auth.RoleCode
import dev.orestegabo.sequo_api.domain.auth.UserRepository
import dev.orestegabo.sequo_api.domain.auth.hasRole
import dev.orestegabo.sequo_api.domain.loyalty.CustomerBenefitsProgram
import dev.orestegabo.sequo_api.domain.order.CustomerOrderDelivered
import dev.orestegabo.sequo_api.domain.order.CustomerOrderRecordRepository
import dev.orestegabo.sequo_api.domain.order.CustomerOrderStatus
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutRepository
import dev.orestegabo.sequo_api.domain.order.PendingPaymentCheckoutStatus
import dev.orestegabo.sequo_api.domain.payment.KKIAPAY_SANDBOX_REFERENCE
import dev.orestegabo.sequo_api.domain.payment.PaymentValidationStatus
import dev.orestegabo.sequo_api.domain.platform.ReferralCreditStatus
import dev.orestegabo.sequo_api.domain.platform.ReferralDeliveryCreditRecord
import dev.orestegabo.sequo_api.domain.platform.ReferralDeliveryCreditRepository
import dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitApplicationRepository
import dev.orestegabo.sequo_api.domain.subscription.DeliveryBenefitApplicationStatus
import dev.orestegabo.sequo_api.domain.testaccess.TEST_ORDER_REFERENCE
import dev.orestegabo.sequo_api.domain.testaccess.isNoFundsTestOrder
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Clock
import java.util.Base64
import java.security.SecureRandom
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.event.EventListener
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@Entity
@Table(name = "customer_referral_codes")
class CustomerReferralCodeRecord(
    @Id @Column(name = "customer_id") val customerId: String,
    @Column(nullable = false, unique = true, length = 24) val code: String,
)

interface CustomerReferralCodeRepository : JpaRepository<CustomerReferralCodeRecord, String> {
    fun findByCode(code: String): CustomerReferralCodeRecord?
}

internal data class WelcomeCreditReview(
    val amountCfa: Int = 0,
    val pendingCheckoutId: String? = null,
    val lastFailedCheckoutId: String? = null,
)

data class CustomerReferralCode(val code: String)

data class CustomerReferralClaim(val status: ReferralCreditStatus)

internal fun customerSignupReferralId(customerId: String) = "signup-referral-$customerId"

@Service
class CustomerCreditService(
    private val program: CustomerBenefitsProgram,
    private val codes: CustomerReferralCodeRepository,
    private val credits: ReferralDeliveryCreditRepository,
    private val applications: DeliveryBenefitApplicationRepository,
    private val users: UserRepository,
    private val orders: CustomerOrderRecordRepository,
    private val checkouts: PendingPaymentCheckoutRepository,
    @Qualifier("benefitsClock") private val clock: Clock,
) {
    private val random = SecureRandom()

    @Transactional
    fun code(customerId: String): CustomerReferralCode? {
        if (!program.enabled) return null
        val customer = users.lockCheckoutOwner(customerId)
        require(customer?.active == true && RoleCode.CUSTOMER in customer.roles) { "An active customer account is required." }
        val record = codes.findById(customerId).orElseGet {
            val code = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(12).also(random::nextBytes))
            codes.save(CustomerReferralCodeRecord(customerId, code))
        }
        return CustomerReferralCode(record.code)
    }

    @Transactional(propagation = Propagation.MANDATORY)
    fun recordSignupReferral(customerId: String, rawCode: String?) {
        if (!program.enabled) return
        val code = ApiInputPolicy.optionalShortText(rawCode, "referralCode", 24) ?: return
        saveReferral(customerId, code)
    }

    @Transactional
    fun claim(customerId: String, rawCode: String): CustomerReferralClaim? {
        if (!program.enabled) return null
        val customer = users.lockCheckoutOwner(customerId)
        require(customer?.active == true && RoleCode.CUSTOMER in customer.roles) { "An active customer account is required." }
        val code = ApiInputPolicy.requiredShortText(rawCode, "code", 24)
        val existing = credits.findById(customerSignupReferralId(customerId)).orElse(null)
        if (existing != null) {
            require(existing.sourceCode == code) { "A referral code has already been submitted for this account." }
            return CustomerReferralClaim(existing.status)
        }
        require(!hasPaidOrder(customerId, 0) &&
            !checkouts.hasPendingRealPayment(
                customerId, PendingPaymentCheckoutStatus.AWAITING_WEBHOOK, TEST_ORDER_REFERENCE, KKIAPAY_SANDBOX_REFERENCE,
            )) { "Enter a referral code before making your first purchase." }
        return CustomerReferralClaim(saveReferral(customerId, code).status)
    }

    private fun saveReferral(customerId: String, code: String): ReferralDeliveryCreditRecord {
        val referrer = codes.findByCode(code)?.let { users.findById(it.customerId).orElse(null) }
        require(referrer?.active == true && RoleCode.CUSTOMER in referrer.roles && referrer.id != customerId) {
            "The referral code is unavailable."
        }
        val referralId = customerSignupReferralId(customerId)
        val prior = credits.lockCurrentForReferredCustomer(customerId, INACTIVE_REFERRAL_STATUSES)
        if (prior.isNotEmpty()) {
            require(prior.all {
                it.id != referralId && it.status == ReferralCreditStatus.RESERVED && it.approvalReference.isNullOrBlank() &&
                    it.qualifyingOrderId == null && it.remainingCfa == it.creditCfa
            } && !applications.existsByCreditIdInAndStatusNot(prior.map { it.id }, DeliveryBenefitApplicationStatus.RELEASED)) {
                "The referred account already has an attributed referral."
            }
            prior.forEach {
                it.status = ReferralCreditStatus.CANCELLED
                it.remainingCfa = 0
            }
        }
        return credits.save(ReferralDeliveryCreditRecord(
            id = referralId,
            referrerUserId = requireNotNull(referrer.id),
            referredUserId = customerId,
            creditCfa = REFERRAL_CREDIT_CFA,
            status = ReferralCreditStatus.RESERVED,
            sourceCode = code,
            createdAt = clock.instant(),
        ))
    }

    @Transactional(readOnly = true)
    internal fun reviewWelcomeCredit(customerId: String, itemSubtotalCfa: Int): WelcomeCreditReview {
        if (!program.enabled || itemSubtotalCfa < MINIMUM_ORDER_CFA) return WelcomeCreditReview()
        val customer = users.findById(customerId).orElse(null)
        if (customer?.active != true || RoleCode.CUSTOMER !in customer.roles) return WelcomeCreditReview()
        if (hasPaidOrder(customerId, MINIMUM_ORDER_CFA)) return WelcomeCreditReview()
        val pending = checkouts.findFirstByCustomerIdAndWelcomeCreditAppliedCfaGreaterThanAndStatusOrderByCreatedAtDesc(
            customerId, 0, PendingPaymentCheckoutStatus.AWAITING_WEBHOOK,
        )
        if (pending != null) return WelcomeCreditReview(pendingCheckoutId = pending.checkoutId)
        val failed = checkouts.findFirstByCustomerIdAndWelcomeCreditAppliedCfaGreaterThanAndStatusInOrderByCreatedAtDesc(
            customerId, 0, FAILED_PAYMENT_STATUSES,
        )
        return WelcomeCreditReview(WELCOME_CREDIT_CFA, lastFailedCheckoutId = failed?.checkoutId)
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    internal fun awardReferralOnDelivery(event: CustomerOrderDelivered) {
        if (!program.enabled || event.itemSubtotalCfa < MINIMUM_ORDER_CFA || isNoFundsTestOrder(event.paymentReference)) return
        val credit = credits.lockForUpdate(customerSignupReferralId(event.customerId)) ?: return
        if (credit.status != ReferralCreditStatus.RESERVED || credit.qualifyingOrderId != null) return
        credit.qualifyingOrderId = event.orderId
        credit.approvalReference = "customer-benefits-program"
        credit.status = ReferralCreditStatus.AVAILABLE
    }

    private fun hasPaidOrder(customerId: String, minimumSubtotalCfa: Int) =
        orders.hasQualifyingPaidOrder(
            customerId, minimumSubtotalCfa, CustomerOrderStatus.CANCELLED, PaymentValidationStatus.Validated,
            TEST_ORDER_REFERENCE, KKIAPAY_SANDBOX_REFERENCE,
        )

    private companion object {
        const val WELCOME_CREDIT_CFA = 500
        const val REFERRAL_CREDIT_CFA = 200
        const val MINIMUM_ORDER_CFA = 5_000
        val FAILED_PAYMENT_STATUSES = setOf(PendingPaymentCheckoutStatus.FAILED, PendingPaymentCheckoutStatus.CANCELLED)
        val INACTIVE_REFERRAL_STATUSES = setOf(ReferralCreditStatus.CANCELLED, ReferralCreditStatus.EXPIRED)
    }
}

@RestController
class CustomerReferralCodeController(private val credits: CustomerCreditService) {

    data class ClaimRequest(val code: String)

    @GetMapping("/api/referrals/code")
    fun code(authentication: Authentication?): ResponseEntity<Any> {
        if (authentication == null) return ResponseEntity.status(401).build()
        if (!authentication.hasRole(RoleCode.CUSTOMER)) return ResponseEntity.status(403).build()
        val code = credits.code(authentication.name) ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(code)
    }

    @PostMapping("/api/referrals/claim")
    fun claim(authentication: Authentication?, @RequestBody request: ClaimRequest): ResponseEntity<Any> {
        if (authentication == null) return ResponseEntity.status(401).build()
        if (!authentication.hasRole(RoleCode.CUSTOMER)) return ResponseEntity.status(403).build()
        val claim = credits.claim(authentication.name, request.code) ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(claim)
    }
}
