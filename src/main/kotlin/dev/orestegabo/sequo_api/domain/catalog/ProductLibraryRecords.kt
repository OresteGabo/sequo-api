package dev.orestegabo.sequo_api.domain.catalog

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Slice
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.math.BigDecimal
import java.time.Instant

enum class ProductLibraryStatus { DRAFT, PUBLISHED, RETIRED }
enum class ProductLibraryImageStatus { PENDING, APPROVED, REMOVED }
enum class PackRequestStatus { PENDING, NEEDS_DETAILS, RESOLVED }
enum class ProductPackType(val searchTerms: String) {
    BOTTLE("bottle bottles bouteille bouteilles"),
    CAN("can cans canette canettes"),
    BAG("bag bags sac sacs"),
    BOX("box boxes boîte boîtes"),
    JAR("jar jars bocal bocaux"),
    POUCH("pouch pouches poche poches"),
    CARTON("carton cartons"),
    TUB("tub tubs pot pots"),
    SACHET("sachet sachets"),
    PACK("pack packs lot lots"),
    TIN("tin tins conserve conserves"),
    TUBE("tube tubes"),
    OTHER("other autre"),
}
enum class ProductPackUnit { ML, L, G, KG, UNIT }

@Entity
@Table(name = "product_library_brands")
class ProductLibraryBrand(
    @Id @Column(length = 36) val id: String,
    @Column(length = 120, nullable = false) var name: String,
    @Column(columnDefinition = "text", nullable = false) var aliases: String = "",
    @Column(columnDefinition = "text", nullable = false) var searchText: String = "",
    @Column(nullable = false) var revision: Long = 1,
)

@Entity
@Table(name = "product_library_brand_names")
class ProductLibraryBrandName(
    @Id @Column(length = 180) val normalizedName: String,
    @Column(length = 36, nullable = false) val brandId: String,
)

@Entity
@Table(name = "product_library_items")
class ProductLibraryItem(
    @Id @Column(length = 36) val id: String,
    @Column(length = 128) var familyId: String?,
    @Column(length = 128) var category: String?,
    @Column(length = 100) var subcategory: String?,
    @Column(length = 120, nullable = false) var name: String,
    @Column(length = 120) var nameFr: String?,
    @Column(length = 36) var brandId: String?,
    @Column(nullable = false) var unbranded: Boolean,
    @Column(length = 100) var variant: String?,
    @Enumerated(EnumType.STRING) @Column(length = 24) var packType: ProductPackType?,
    @Column(precision = 18, scale = 6) var netQuantity: BigDecimal?,
    @Enumerated(EnumType.STRING) @Column(length = 8) var netUnit: ProductPackUnit?,
    var packCount: Int?,
    @Column(length = 14) var barcode: String?,
    @Column(length = 14, unique = true) var barcodeKey: String?,
    @Column(length = 64, unique = true) var identityKey: String?,
    @Column(columnDefinition = "text") var description: String?,
    @Column(columnDefinition = "text") var descriptionFr: String?,
    @Column(columnDefinition = "text", nullable = false) var aliases: String,
    var grossWeightGrams: Int?,
    @Column(columnDefinition = "text", nullable = false) var searchText: String,
    @Column(length = 36) var coverImageId: String? = null,
    @Enumerated(EnumType.STRING) @Column(length = 12, nullable = false) var status: ProductLibraryStatus = ProductLibraryStatus.DRAFT,
    @Column(nullable = false) var revision: Long = 1,
    @Column(length = 36) var replacementItemId: String? = null,
)

@Entity
@Table(name = "product_library_images")
class ProductLibraryImage(
    @Id @Column(length = 36) val id: String,
    @Column(length = 36, nullable = false) val itemId: String,
    @Enumerated(EnumType.STRING) @Column(length = 12, nullable = false) var status: ProductLibraryImageStatus,
    @Column(nullable = false) var position: Int,
    @Column(length = 300, nullable = false) val source: String,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
    @Column(nullable = false, columnDefinition = "bytea") val jpeg: ByteArray,
)

data class ProductLibraryImageRecord(
    val id: String, val itemId: String, val status: ProductLibraryImageStatus,
    val position: Int, val source: String, val createdAt: Instant,
)

@Entity
@Table(name = "product_library_requests")
class ProductLibraryRequest(
    @Id @Column(length = 36) val id: String,
    @Column(length = 128, nullable = false) val merchantId: String,
    @Column(length = 120, nullable = false) val name: String,
    @Column(length = 128) val category: String?,
    @Column(length = 120) val brand: String?,
    val unbranded: Boolean?,
    @Column(length = 100) val variant: String?,
    @Enumerated(EnumType.STRING) @Column(length = 24) val packType: ProductPackType?,
    @Column(precision = 18, scale = 6) val netQuantity: BigDecimal?,
    @Enumerated(EnumType.STRING) @Column(length = 8) val netUnit: ProductPackUnit?,
    val packCount: Int?,
    @Column(length = 14) val barcode: String?,
    @Enumerated(EnumType.STRING) @Column(length = 16, nullable = false) var status: PackRequestStatus = PackRequestStatus.PENDING,
    @Column(length = 36) var linkedItemId: String? = null,
    @Column(columnDefinition = "text") var message: String? = null,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
    @Column(nullable = false) var revision: Long = 1,
)

@Entity
@Table(name = "product_library_changes")
class ProductLibraryChange(
    @Id @Column(length = 64) val id: String,
    @Column(length = 36, nullable = false) val targetId: String,
    @Column(length = 128, nullable = false) val actorId: String,
    @Column(length = 40, nullable = false) val action: String,
    @Column(columnDefinition = "text", nullable = false) val reason: String,
    @Column(length = 64, nullable = false) val fingerprint: String,
    val revisionBefore: Long?,
    @Column(nullable = false) val revisionAfter: Long,
    @Column(columnDefinition = "text") val beforeState: String?,
    @Column(columnDefinition = "text", nullable = false) val afterState: String,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
)

interface ProductLibraryBrandRepository : JpaRepository<ProductLibraryBrand, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from ProductLibraryBrand b where b.id = :id")
    fun lock(id: String): ProductLibraryBrand?

    @Query("select b from ProductLibraryBrand b where b.searchText like :pattern order by b.name, b.id")
    fun matching(pattern: String, pageable: Pageable): Slice<ProductLibraryBrand>

    @Query("""
        select b from ProductLibraryBrand b where exists (
            select n.brandId from ProductLibraryBrandName n
            where n.brandId = b.id and n.normalizedName in :names
        )
    """)
    fun matchingExactNames(names: Collection<String>): List<ProductLibraryBrand>

    @Query("""
        select b from ProductLibraryBrand b where exists (
            select n.brandId from ProductLibraryBrandName n
            where n.brandId = b.id and (
                n.normalizedName like :contains
                or (length(n.normalizedName) >= 3 and :query like concat(n.normalizedName, '%'))
                or replace(n.normalizedName, ' ', '') = :compact
            )
        ) order by b.name, b.id
    """)
    fun matchingSimilarNames(query: String, contains: String, compact: String, pageable: Pageable): Slice<ProductLibraryBrand>
}

interface ProductLibraryBrandNameRepository : JpaRepository<ProductLibraryBrandName, String> {
    fun findByBrandId(brandId: String): List<ProductLibraryBrandName>

    @Modifying
    @Query(value = "insert into product_library_brand_names (normalized_name, brand_id) values (:name, :brandId)", nativeQuery = true)
    fun claim(name: String, brandId: String): Int
}

interface ProductLibraryItemRepository : JpaRepository<ProductLibraryItem, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from ProductLibraryItem i where i.id = :id")
    fun lock(id: String): ProductLibraryItem?

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select i from ProductLibraryItem i where i.id = :id")
    fun lockForSelection(id: String): ProductLibraryItem?

    fun findByBarcodeKey(barcodeKey: String): ProductLibraryItem?

    @Query("""
        select i from ProductLibraryItem i
        where i.barcodeKey = :barcodeKey
          and i.status = dev.orestegabo.sequo_api.domain.catalog.ProductLibraryStatus.PUBLISHED
          and exists (
              select cover.id from ProductLibraryImage cover
              where cover.itemId = i.id and cover.id = i.coverImageId
                and cover.status = dev.orestegabo.sequo_api.domain.catalog.ProductLibraryImageStatus.APPROVED
          )
        order by i.id
    """)
    fun publishedBarcodeMatches(barcodeKey: String, pageable: Pageable): List<ProductLibraryItem>

    fun findByIdentityKey(identityKey: String): ProductLibraryItem?
    fun findByBarcodeKeyIn(barcodeKeys: Collection<String>): List<ProductLibraryItem>
    fun findByIdentityKeyIn(identityKeys: Collection<String>): List<ProductLibraryItem>
}

interface ProductLibraryImageRepository : JpaRepository<ProductLibraryImage, String> {
    @Query("""
        select new dev.orestegabo.sequo_api.domain.catalog.ProductLibraryImageRecord(
            p.id, p.itemId, p.status, p.position, p.source, p.createdAt
        ) from ProductLibraryImage p where p.itemId in :itemIds and p.status <> dev.orestegabo.sequo_api.domain.catalog.ProductLibraryImageStatus.REMOVED
        order by p.position, p.id
    """)
    fun records(itemIds: Collection<String>): List<ProductLibraryImageRecord>

    @Query("""
        select p.jpeg from ProductLibraryImage p where p.id = :id and p.itemId = :itemId
          and p.status <> dev.orestegabo.sequo_api.domain.catalog.ProductLibraryImageStatus.REMOVED
          and (:onlyApproved = false or p.status = dev.orestegabo.sequo_api.domain.catalog.ProductLibraryImageStatus.APPROVED)
    """)
    fun bytes(itemId: String, id: String, onlyApproved: Boolean): ByteArray?

    @Modifying
    @Query("update ProductLibraryImage p set p.position = :position where p.itemId = :itemId and p.id = :id")
    fun reposition(itemId: String, id: String, position: Int): Int

    @Modifying
    @Query("update ProductLibraryImage p set p.status = :status where p.itemId = :itemId and p.id = :id")
    fun setStatus(itemId: String, id: String, status: ProductLibraryImageStatus): Int

    @Modifying
    @Query("""
        update ProductLibraryImage p set p.status = dev.orestegabo.sequo_api.domain.catalog.ProductLibraryImageStatus.PENDING
        where p.itemId = :itemId and p.status = dev.orestegabo.sequo_api.domain.catalog.ProductLibraryImageStatus.APPROVED
    """)
    fun reopenApprovals(itemId: String): Int
}

interface ProductLibraryRequestRepository : JpaRepository<ProductLibraryRequest, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ProductLibraryRequest r where r.id = :id")
    fun lock(id: String): ProductLibraryRequest?

    fun findByMerchantIdOrderByCreatedAtDescIdAsc(merchantId: String, pageable: Pageable): List<ProductLibraryRequest>

    @Query("""
        select r from ProductLibraryRequest r where (:status is null or r.status = :status)
        order by r.createdAt desc, r.id
    """)
    fun matching(status: PackRequestStatus?, pageable: Pageable): Slice<ProductLibraryRequest>
}

interface ProductLibraryChangeRepository : JpaRepository<ProductLibraryChange, String>
