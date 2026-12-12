package dev.orestegabo.sequo_api.domain.order

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.orestegabo.sequo_api.domain.platform.ProductMeasureUnit
import dev.orestegabo.sequo_api.domain.platform.ProductOptionType

data class PaidOrderOption(
    val type: ProductOptionType,
    val groupLabel: String,
    val choiceLabel: String,
)

data class PaidOrderLinePacking(
    val measurementAmount: String?,
    val measurementUnit: ProductMeasureUnit?,
    val selectedOptions: List<PaidOrderOption>,
)

private val packingMapper = ObjectMapper()

internal fun PaidOrderLinePacking.toStoredPackingJson(): String = packingMapper.writeValueAsString(this)

internal fun ObjectMapper.readStoredPackingTree(json: String): JsonNode? = try {
    readTree(json)
} catch (_: JsonProcessingException) {
    null
}

internal fun JsonNode.readPaidLinePacking(): PaidOrderLinePacking? {
    if (!isObject) return null
    val amount = path("measurementAmount").textValue()?.takeIf { it.isNotBlank() }
    val unit = ProductMeasureUnit.entries.firstOrNull { it.name == path("measurementUnit").textValue() }
    val selected = path("selectedOptions").mapNotNull { option ->
        val type = ProductOptionType.entries.firstOrNull { it.name == option.path("type").textValue() }
        val group = option.path("groupLabel").textValue()?.takeIf { it.isNotBlank() }
        val choice = option.path("choiceLabel").textValue()?.takeIf { it.isNotBlank() }
        if (type == null || group == null || choice == null) null
        else PaidOrderOption(type, group, choice)
    }
    return PaidOrderLinePacking(amount.takeIf { unit != null }, unit.takeIf { amount != null }, selected)
}
