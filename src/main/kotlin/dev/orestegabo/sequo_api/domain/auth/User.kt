package dev.orestegabo.sequo_api.domain.auth

import jakarta.persistence.*
import java.time.Instant

@Entity
@Table(name = "users")
class User(
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    val id: String? = null,

    @Column(name = "phone_number", unique = true)
    var phoneNumber: String? = null,

    @Column(unique = true)
    var email: String? = null,

    @Column(name = "display_name")
    var name: String? = null,

    @Column(name = "avatar_url")
    var avatarUrl: String? = null,

    @Column(name = "is_active", nullable = false)
    var active: Boolean = true,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var provider: AuthProvider = AuthProvider.EMAIL,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: UserStatus = UserStatus.ACTIVE,

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "user_roles", joinColumns = [JoinColumn(name = "user_id")])
    @Enumerated(EnumType.STRING)
    @Column(name = "role_code", nullable = false)
    var roles: MutableSet<RoleCode> = mutableSetOf(RoleCode.CUSTOMER),

    @Column
    var createdAt: Instant = Instant.now(),

    @Column
    var updatedAt: Instant = Instant.now(),

    @Column(name = "authorization_version", length = 64, updatable = false)
    var authorizationVersion: String? = null,

    @Version
    @Column(name = "record_version", nullable = false)
    @org.hibernate.annotations.ColumnDefault("0")
    var recordVersion: Long = 0,

    @Transient
    var passwordHash: String? = null,

    @Transient
    var resetTokenHash: String? = null,

    @Transient
    var resetTokenExpiry: Instant? = null,

    @Column(name = "display_email", length = 254)
    var displayEmail: String? = null,

    @Column(name = "delivery_share_id", length = 19, unique = true)
    var deliveryShareId: String? = null,
) {
    @get:Transient
    var displayName: String?
        get() = name
        set(value) {
            name = value
        }

    @get:Transient
    val profileDisplayEmail: String? get() = DisplayEmailPolicy.retainedSpelling(email, displayEmail)

    @get:Transient
    val canEditDisplayEmail: Boolean get() = DisplayEmailPolicy.canEdit(email)

    @PrePersist
    fun beforePersist() {
        val now = Instant.now()
        if (createdAt == Instant.EPOCH) createdAt = now
        updatedAt = now.truncatedTo(java.time.temporal.ChronoUnit.MICROS)
    }

    @PreUpdate
    fun beforeUpdate() {
        val now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        updatedAt = if (now > updatedAt) now else updatedAt.plusNanos(1000)
    }
}
