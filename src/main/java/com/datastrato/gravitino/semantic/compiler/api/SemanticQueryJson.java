/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.Dimension;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.Metric;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.SortKey;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.function.BiFunction;
import javax.annotation.Nullable;

/** Decodes the JSON binding before the planner resolves model names or semantic rules. */
final class SemanticQueryJson extends JsonDeserializer<SemanticQuery> {
  @Override
  public SemanticQuery deserialize(JsonParser parser, DeserializationContext context)
      throws IOException {
    JsonNode document = context.readTree(parser);
    try {
      return decode(document);
    } catch (IllegalArgumentException e) {
      return context.reportInputMismatch(SemanticQuery.class, "%s", e.getMessage());
    }
  }

  @Override
  public SemanticQuery getNullValue(DeserializationContext context) throws JsonMappingException {
    return context.reportInputMismatch(
        SemanticQuery.class, "E_INVALID_QUERY at query: expected an object");
  }

  static SemanticQuery decode(JsonNode query) {
    object(
        query,
        "query",
        "dimensions",
        "metrics",
        "filter",
        "filter_using",
        "inner_join",
        "order_by",
        "limit",
        "offset",
        "extensions");
    return new SemanticQuery(
        array(query, "query", "dimensions", SemanticQueryJson::dimension),
        array(query, "query", "metrics", SemanticQueryJson::metric),
        optionalString(query, "query", "filter"),
        array(query, "query", "filter_using", SemanticQueryJson::string),
        array(query, "query", "inner_join", SemanticQueryJson::string),
        array(query, "query", "order_by", SemanticQueryJson::sort),
        count(query, "limit"),
        count(query, "offset"),
        array(query, "query", "extensions", SemanticQueryJson::string));
  }

  private static Dimension dimension(JsonNode node, String path) {
    if (node.isTextual()) {
      return Dimension.reference(node.textValue());
    }
    object(node, path, "field", "expression", "alias", "using");
    if (node.has("field") == node.has("expression")) {
      throw invalid(path, "supply exactly one of field and expression");
    }
    return new Dimension(
        optionalString(node, path, "field"),
        optionalString(node, path, "expression"),
        optionalString(node, path, "alias"),
        array(node, path, "using", SemanticQueryJson::string));
  }

  private static Metric metric(JsonNode node, String path) {
    if (node.isTextual()) {
      return Metric.reference(node.textValue());
    }
    object(node, path, "metric", "alias");
    return new Metric(
        string(node.path("metric"), path + ".metric"), optionalString(node, path, "alias"));
  }

  private static SortKey sort(JsonNode node, String path) {
    object(node, path, "output", "direction", "nulls");
    return new SortKey(
        string(node.path("output"), path + ".output"),
        choice(node, path, "direction", "ASC", "DESC"),
        choice(node, path, "nulls", "FIRST", "LAST"));
  }

  @Nullable
  private static String choice(
      JsonNode node, String path, String field, String first, String second) {
    String value = optionalString(node, path, field);
    if (value != null && !first.equals(value) && !second.equals(value)) {
      throw invalid(path + "." + field, "expected " + first + " or " + second);
    }
    return value;
  }

  private static void object(JsonNode node, String path, String... fields) {
    if (node == null || !node.isObject()) {
      throw invalid(path, "expected an object");
    }
    List<String> allowed = Arrays.asList(fields);
    Iterator<String> names = node.fieldNames();
    while (names.hasNext()) {
      String name = names.next();
      if (!allowed.contains(name)) {
        throw invalid(path + "." + name, "unsupported property");
      }
      if (node.get(name).isNull()) {
        throw invalid(path + "." + name, "null is not allowed");
      }
    }
  }

  private static <T> List<T> array(
      JsonNode object, String parent, String field, BiFunction<JsonNode, String, T> decodeItem) {
    List<T> items = new ArrayList<>();
    JsonNode value = object.get(field);
    if (value == null) {
      return items;
    }
    String path = parent + "." + field;
    if (!value.isArray()) {
      throw invalid(path, "expected an array");
    }
    for (int i = 0; i < value.size(); i++) {
      items.add(decodeItem.apply(value.get(i), path + "[" + i + "]"));
    }
    return items;
  }

  private static String string(JsonNode node, String path) {
    if (!node.isTextual()) {
      throw invalid(path, "expected a string");
    }
    return node.textValue();
  }

  @Nullable
  private static String optionalString(JsonNode node, String path, String field) {
    return node.has(field) ? string(node.get(field), path + "." + field) : null;
  }

  @Nullable
  private static Long count(JsonNode query, String field) {
    JsonNode n = query.get(field);
    if (n == null) {
      return null;
    }
    if (!n.isIntegralNumber() || !n.canConvertToLong() || n.longValue() < 0) {
      throw invalid("query." + field, "expected a nonnegative signed 64-bit integer");
    }
    return n.longValue();
  }

  private static IllegalArgumentException invalid(String path, String message) {
    return new IllegalArgumentException("E_INVALID_QUERY at " + path + ": " + message);
  }
}
