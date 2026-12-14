package com.example.mockplatform.dto;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * One optional request condition with an explicit operator.
 *
 * <p>{@code source} is {@code HEADER}, {@code QUERY} or {@code BODY}; {@code field} is the
 * header/query name or a JSONPath such as {@code $.order.amount}; {@code operator} is one of
 * equals / notEquals / contains / regex / exists / notExists. All conditions of a rule are
 * ANDed with each other and with the legacy matchers. Kept separate from {@link BodyCondition}
 * so existing matchBody rules keep their exact behaviour.</p>
 */
public record MatchCondition(String source, String field, String operator, JsonNode value) {
}
