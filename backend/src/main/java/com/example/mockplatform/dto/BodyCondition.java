package com.example.mockplatform.dto;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * One JSON body condition. {@code path} is a dotted field path (nested objects and array
 * indexes are supported, e.g. {@code order.amount} or {@code items[0].sku}); {@code operator}
 * is one of equals / notEquals / gt / gte / lt / lte / regex / exists.
 *
 * <p>{@code value} is kept as a JSON node so numbers, booleans, strings and explicit nulls
 * survive a save/read round-trip without type coercion. All conditions of a rule are ANDed
 * with method, path, headers, query and source IP.</p>
 */
public record BodyCondition(String path, String operator, JsonNode value) {
}
