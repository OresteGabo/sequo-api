package dev.orestegabo.sequo_api.domain.commerce

import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer

internal class CatalogWholeNumberDeserializer : ValueDeserializer<Int>() {
    override fun deserialize(parser: JsonParser, context: DeserializationContext): Int =
        if (parser.hasToken(JsonToken.VALUE_NUMBER_INT)) parser.intValue
        else context.reportInputMismatch(this, "Use a whole number.")
}

internal class CatalogRevisionDeserializer : ValueDeserializer<Long>() {
    override fun deserialize(parser: JsonParser, context: DeserializationContext): Long =
        if (parser.hasToken(JsonToken.VALUE_NUMBER_INT)) parser.longValue
        else context.reportInputMismatch(this, "Use a whole number.")
}
