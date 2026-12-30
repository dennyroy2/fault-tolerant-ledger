package com.dennyroy.ledger_service.web;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.type.LogicalType;

/**
 * Step 28: request bodies are parsed strictly (D24). Jackson's defaults are
 * lenient in ways that are dangerous for money, and each was reproduced
 * against the running ledger before this change:
 * <ul>
 *   <li>{@code "amount": 10.7} was accepted as 10 cents (float truncated to an integer);</li>
 *   <li>{@code "amount": "5"} was accepted (a string coerced to a number);</li>
 *   <li>{@code {"amount":1,"amount":3}} paid 3 (the last duplicate key won).</li>
 * </ul>
 * Each of these is now a 400. Trailing content after the JSON object is
 * rejected too, and so is a number sent where text is expected.
 */
@Configuration
public class StrictJsonConfig {

    @Bean
    JsonMapperBuilderCustomizer strictRequestParsing() {
        return builder -> builder
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                // No scalar coercions in either direction: "5" is not a number,
                // 5 and true are not strings.
                .withCoercionConfig(LogicalType.Integer, c -> c
                        .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
                .withCoercionConfig(LogicalType.Textual, c -> c
                        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail));
    }
}
