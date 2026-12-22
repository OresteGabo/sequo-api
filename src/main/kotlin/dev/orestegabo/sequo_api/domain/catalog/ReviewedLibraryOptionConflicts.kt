package dev.orestegabo.sequo_api.domain.catalog

import dev.orestegabo.sequo_api.domain.platform.ProductCustomizationGroupDto
import dev.orestegabo.sequo_api.domain.platform.ProductOptionType

internal fun reviewedLibraryOptionConflicts(groups: List<ProductCustomizationGroupDto>): List<String> = buildList {
    val active = groups.filter { it.active }
    if (active.any { it.minChoices > 0 }) add("REQUIRED_OPTIONS")
    if (active.any { group -> group.type != ProductOptionType.PREPARATION && group.options.any { it.active } }) {
        add("PACK_OPTIONS_CONFLICT")
    }
}
