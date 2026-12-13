package dev.orestegabo.sequo_api.config

import dev.orestegabo.sequo_api.api.ApiInputException
import dev.orestegabo.sequo_api.api.ApiInputPolicy
import dev.orestegabo.sequo_api.api.requireApiInput
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.apache.tomcat.util.http.InvalidParameterException
import org.springframework.boot.jackson.autoconfigure.JsonFactoryBuilderCustomizer
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.type.LogicalType

@Configuration(proxyBeanMethods = false)
class ApiInputConfiguration : WebMvcConfigurer {
    @Bean
    fun apiJsonFactoryLimits() = JsonFactoryBuilderCustomizer { factory ->
        factory.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(
                StreamReadConstraints.builder()
                    .maxDocumentLength(MAX_JSON_BODY_BYTES.toLong())
                    .maxNestingDepth(32)
                    .maxNameLength(128)
                    .maxStringLength(64 * 1024)
                    .maxNumberLength(128)
                    .maxTokenCount(32_768)
                    .build()
            )
    }

    @Bean
    fun apiJsonValueRules() = JsonMapperBuilderCustomizer { mapper ->
        mapper.enable(
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
            DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
        ).enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual) { coercion ->
                coercion.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail)
            }
    }

    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(ApiParameterValidation()).addPathPatterns("/api/**", "/payments/kkiapay")
    }
}

private class ApiParameterValidation : HandlerInterceptor {
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val query = request.queryString
        if (!query.isNullOrEmpty()) {
            requireApiInput(query.length <= MAX_QUERY_LENGTH) { "The query string is too long." }
            val parameters = try {
                request.parameterMap
            } catch (_: InvalidParameterException) {
                throw ApiInputException("The request query is invalid.")
            } catch (_: IllegalArgumentException) {
                throw ApiInputException("The request query is invalid.")
            }
            requireApiInput(parameters.size <= MAX_QUERY_PARAMETERS) { "Too many query parameters." }
            for ((name, values) in parameters) {
                requireApiInput(PARAMETER_NAME.matches(name)) { "A request parameter has an invalid name." }
                requireApiInput(values.size == 1) { "Each query parameter must have a single value." }
                val value = values.single()
                requireApiInput(value.length <= MAX_QUERY_VALUE_LENGTH) { "A query parameter is too long." }
                ApiInputPolicy.optionalLongText(value, "Query parameters", MAX_QUERY_VALUE_LENGTH)
                if (name.endsWith("Id")) ApiInputPolicy.optionalIdentifier(value, name)
            }
        }

        val variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<*, *>
        variables?.values?.filterIsInstance<String>()?.forEach { value ->
            val normalized = ApiInputPolicy.requiredIdentifier(value, "Route parameter")
            requireApiInput(value == normalized) { "Route parameters cannot contain leading or trailing spaces." }
        }
        return true
    }

    private companion object {
        const val MAX_QUERY_LENGTH = 4096
        const val MAX_QUERY_PARAMETERS = 32
        const val MAX_QUERY_VALUE_LENGTH = 2048
        val PARAMETER_NAME = Regex("[A-Za-z][A-Za-z0-9_.-]{0,63}")
    }
}
