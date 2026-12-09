/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.datastrato.gravitino.semantic.compiler.internal.CompilerFailure;
import com.datastrato.gravitino.semantic.compiler.internal.binding.Identifiers;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.common.collect.ImmutableSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Validates standard properties while preserving vendor payloads and the document version. */
final class OssieModelReader {
  private static final ObjectMapper YAML = strict(new ObjectMapper(new YAMLFactory()));
  private static final ObjectMapper JSON = strict(new ObjectMapper());
  private static final Set<String> TYPES =
      ImmutableSet.of(
          "String",
          "Integer",
          "Decimal",
          "Float",
          "Boolean",
          "Date",
          "Time",
          "DateTime",
          "DateTimeTz",
          "Opaque");

  private OssieModelReader() {}

  static JsonNode readDocument(String input) {
    return read(YAML, input, "$", "E_INVALID_INPUT");
  }

  static Result<OssieModel> parse(String input) {
    String version = null;
    try {
      JsonNode root = readDocument(input);
      version = root.path("version").textValue();
      return Result.success(model(root), new CompilationMetadata(version));
    } catch (CompilerFailure failure) {
      return Result.failure(failure.diagnostic(), new CompilationMetadata(version));
    }
  }

  private static OssieModel model(JsonNode root) {
    object(root, "$", "version", "name", "datasets", "relationships", "metrics");
    string(root.path("version"), "$.version");
    string(root.path("name"), "$.name");
    Map<String, Map<String, String>> keyNames = new LinkedHashMap<>();
    each(
        root,
        "datasets",
        "$",
        true,
        (dataset, path) -> {
          object(
              dataset, path, "name", "source", "fields", "metrics", "primary_key", "unique_keys");
          String datasetName = string(dataset.path("name"), path + ".name");
          string(dataset.path("source"), path + ".source");
          Map<String, String> fieldNames = readDatasetMembers(dataset, datasetName, path);
          keyNames.put(datasetName, fieldNames);
          if (dataset.has("primary_key")) {
            resolveKey(
                dataset.get("primary_key"), path + ".primary_key", false, datasetName, fieldNames);
          }
          each(
              dataset,
              "unique_keys",
              path,
              false,
              (key, at) -> resolveKey(key, at, true, datasetName, fieldNames));
        });
    each(root, "metrics", "$", false, (metric, path) -> member(metric, path, false));
    each(
        root,
        "relationships",
        "$",
        false,
        (rel, path) -> {
          object(rel, path, "name", "from", "to", "from_columns", "to_columns");
          String relationship = string(rel.path("name"), path + ".name");
          for (String side : new String[] {"from", "to"}) {
            String dataset = string(rel.path(side), path + "." + side);
            Map<String, String> names = keyNames.get(dataset);
            if (names == null) {
              throw new CompilerFailure(
                  "E_INVALID_MODEL",
                  "relationship " + relationship + " references unknown dataset " + dataset,
                  path + "." + side,
                  dataset);
            }
            String columns = side + "_columns";
            resolveColumns(rel.path(columns), path + "." + columns, true, dataset, names);
          }
          if (rel.has("description")) {
            throw invalid(path + ".description", "unsupported property");
          }
          if (rel.get("from_columns").size() != rel.get("to_columns").size()) {
            throw invalid(path, "relationship keys must have the same number of fields");
          }
        });
    Map<String, Set<String>> functions = new LinkedHashMap<>();
    for (String property : new String[] {"custom_extensions", "nonportable_extensions"}) {
      each(
          root,
          property,
          "$",
          false,
          (entry, path) -> {
            if ("GRAVITINO".equalsIgnoreCase(entry.get("vendor_name").textValue())) {
              JsonNode data = entry.get("data");
              if (data.isTextual()) {
                data = read(JSON, data.textValue(), path + ".data", "E_INVALID_MODEL");
              }
              if (!data.isObject()) {
                throw invalid(path + ".data", "expected a GRAVITINO extension object");
              }
              JsonNode declarations = data.get("aggregate_functions");
              if (declarations != null) {
                String at = path + ".data.aggregate_functions";
                if (!declarations.isObject()) {
                  throw invalid(at, "expected dialects mapped to aggregate name arrays");
                }
                declarations
                    .fields()
                    .forEachRemaining(
                        dialect -> {
                          Set<String> names =
                              functions.computeIfAbsent(
                                  dialect.getKey().toUpperCase(Locale.ROOT),
                                  ignored -> new LinkedHashSet<>());
                          array(
                              dialect.getValue(),
                              at + "." + dialect.getKey(),
                              false,
                              (name, where) ->
                                  names.add(string(name, where).toUpperCase(Locale.ROOT)));
                        });
              }
            }
          });
    }
    functions.replaceAll((key, names) -> Collections.unmodifiableSet(names));
    return new OssieModel(root, functions);
  }

  private static Map<String, String> readDatasetMembers(
      JsonNode dataset, String datasetName, String path) {
    Set<String> memberNames = new LinkedHashSet<>();
    Map<String, String> fieldNames = new LinkedHashMap<>();
    for (String property : new String[] {"fields", "metrics"}) {
      boolean isField = "fields".equals(property);
      each(
          dataset,
          property,
          path,
          false,
          (node, at) -> {
            String name = member(node, at, isField);
            String normalized = Identifiers.normalize(name);
            if (!memberNames.add(normalized)) {
              String qualifiedName = datasetName + "." + name;
              throw new CompilerFailure(
                  "E_INVALID_MODEL",
                  "Duplicate member " + qualifiedName,
                  at + ".name",
                  qualifiedName);
            }
            if (isField) {
              fieldNames.put(normalized, name);
            }
          });
    }
    return fieldNames;
  }

  private static String member(JsonNode member, String path, boolean field) {
    if (field) {
      object(member, path, "name", "dimension", "expression", "label", "datatype");
      if (member.has("dimension")) {
        JsonNode dim = member.get("dimension");
        keys(dim, path + ".dimension", ImmutableSet.of("is_time"));
        if (dim.has("is_time") && !dim.get("is_time").isBoolean()) {
          throw invalid(path + ".dimension.is_time", "expected a boolean");
        }
      }
      if (member.has("label")) {
        string(member.get("label"), path + ".label");
      }
    } else {
      object(member, path, "name", "expression", "datatype");
    }
    String name = string(member.path("name"), path + ".name");
    if (member.has("datatype") && !TYPES.contains(member.get("datatype").asText())) {
      throw invalid(path + ".datatype", "unknown Ossie datatype");
    }
    JsonNode expression = member.path("expression");
    String at = path + ".expression";
    keys(expression, at, ImmutableSet.of("sql", "dialects"));
    if (expression.has("sql")) {
      string(expression.get("sql"), at + ".sql");
    }
    if (expression.has("dialects") && expression.get("dialects").isEmpty()) {
      throw invalid(at + ".dialects", "expected a nonempty array");
    }
    each(
        expression,
        "dialects",
        at,
        !expression.has("sql"),
        (entry, where) -> {
          keys(entry, where, ImmutableSet.of("dialect", "expression"));
          string(entry.path("dialect"), where + ".dialect");
          string(entry.path("expression"), where + ".expression");
        });
    return name;
  }

  private static void object(JsonNode node, String path, String... allowed) {
    keys(
        node,
        path,
        ImmutableSet.<String>builder()
            .add(allowed)
            .add("ai_context", "description", "custom_extensions", "nonportable_extensions")
            .build());
    if (node.has("description") && !node.get("description").isTextual()) {
      throw invalid(path + ".description", "expected a string");
    }
    if (node.has("ai_context")
        && !node.get("ai_context").isObject()
        && !node.get("ai_context").isTextual()) {
      throw invalid(path + ".ai_context", "expected an object or string");
    }
    if (node.has("custom_extensions") && node.has("nonportable_extensions")) {
      throw invalid(path, "custom_extensions and nonportable_extensions cannot both be present");
    }
    for (String field : new String[] {"custom_extensions", "nonportable_extensions"}) {
      each(
          node,
          field,
          path,
          false,
          (entry, at) -> {
            keys(entry, at, ImmutableSet.of("vendor_name", "data"));
            string(entry.path("vendor_name"), at + ".vendor_name");
            JsonNode data = entry.path("data");
            if ("custom_extensions".equals(field) ? !data.isTextual() : !data.isObject()) {
              throw invalid(at + ".data", "invalid vendor payload for " + field);
            }
          });
    }
  }

  private static void keys(JsonNode node, String path, Set<String> allowed) {
    if (!node.isObject()) {
      throw invalid(path, "expected an object");
    }
    for (Iterator<String> it = node.fieldNames(); it.hasNext(); ) {
      String key = it.next();
      if (!allowed.contains(key)) {
        throw invalid(path + "." + key, "unsupported property");
      }
    }
  }

  private static void resolveKey(
      JsonNode key, String path, boolean nonempty, String dataset, Map<String, String> names) {
    resolveColumns(key, path, nonempty, dataset, names);
    Set<String> seen = new LinkedHashSet<>();
    for (int i = 0; i < key.size(); i++) {
      String declared = key.get(i).textValue();
      if (!seen.add(declared)) {
        String member = dataset + "." + declared;
        throw new CompilerFailure(
            "E_INVALID_MODEL", "Repeated key field " + member, path + "[" + i + "]", member);
      }
    }
  }

  private static void resolveColumns(
      JsonNode key, String path, boolean nonempty, String dataset, Map<String, String> names) {
    array(key, path, nonempty, OssieModelReader::string);
    ArrayNode columns = (ArrayNode) key;
    for (int i = 0; i < columns.size(); i++) {
      String name = columns.get(i).textValue();
      String declared = names.get(Identifiers.normalize(name));
      if (declared == null) {
        String member = dataset + "." + name;
        throw new CompilerFailure(
            "E_INVALID_MODEL", "Unknown key field " + member, path + "[" + i + "]", member);
      }
      columns.set(i, declared);
    }
  }

  private static String string(JsonNode node, String path) {
    if (!node.isTextual() || node.textValue().trim().isEmpty()) {
      throw invalid(path, "expected a nonempty string");
    }
    return node.textValue();
  }

  private interface Check {
    void accept(JsonNode node, String path);
  }

  private static void each(
      JsonNode node, String field, String path, boolean required, Check check) {
    if (required || node.has(field)) {
      array(node.path(field), path + "." + field, required, check);
    }
  }

  private static void array(JsonNode nodes, String path, boolean nonempty, Check check) {
    if (!nodes.isArray() || (nonempty && nodes.size() == 0)) {
      throw invalid(path, nonempty ? "expected a nonempty array" : "expected an array");
    }
    for (int i = 0; i < nodes.size(); i++) {
      check.accept(nodes.get(i), path + "[" + i + "]");
    }
  }

  private static JsonNode read(ObjectMapper mapper, String text, String path, String code) {
    if (text == null || text.trim().isEmpty()) {
      throw new CompilerFailure(code, "empty document", path, null);
    }
    try {
      JsonNode node = mapper.readTree(text);
      if (node == null || node.isMissingNode()) {
        throw new CompilerFailure(code, "empty document", path, null);
      }
      return node;
    } catch (JsonProcessingException ex) {
      throw new CompilerFailure(code, ex.getOriginalMessage(), path, null);
    }
  }

  private static ObjectMapper strict(ObjectMapper mapper) {
    return mapper
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  }

  private static CompilerFailure invalid(String path, String message) {
    return new CompilerFailure("E_INVALID_MODEL", message, path, null);
  }
}
