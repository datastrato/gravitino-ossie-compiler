/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.datastrato.gravitino.semantic.compiler.internal.binding.ModelIndex;
import com.fasterxml.jackson.annotation.JsonValue;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import javax.annotation.Nullable;

/** Immutable Ossie model input, independent of the catalog that stores the model. */
public final class OssieModel {
  private final JsonNode document;
  private final ModelIndex index;
  private final Map<String, Set<String>> aggregates;

  OssieModel(JsonNode document, Map<String, Set<String>> aggregates) {
    this.document = document;
    this.aggregates = aggregates;
    this.index = new ModelIndex(this);
  }

  ModelIndex index() {
    return index;
  }

  /**
   * Parses an Ossie YAML or JSON document. Invalid input identifies the offending model path.
   *
   * @param text serialized Ossie document
   * @return an indexed snapshot on success, or a syntax or structural diagnostic on failure
   */
  public static Result<OssieModel> parse(String text) {
    return OssieModelReader.parse(text);
  }

  /**
   * @return the model name
   */
  public String name() {
    return document.get("name").textValue();
  }

  /**
   * @return the declared document version
   */
  public String version() {
    return document.get("version").textValue();
  }

  /**
   * @return the optional model description
   */
  @Nullable
  public String description() {
    return document.path("description").textValue();
  }

  /**
   * @return datasets in declaration order
   */
  public List<Dataset> datasets() {
    return elements(document, "datasets", Dataset::new);
  }

  /**
   * @return model-scoped metrics in declaration order
   */
  public List<Member> metrics() {
    return elements(document, "metrics", Member::new);
  }

  /**
   * @return relationships in declaration order
   */
  public List<Relationship> relationships() {
    return elements(document, "relationships", Relationship::new);
  }

  /**
   * @param dialect native expression dialect
   * @return uppercase names of additional native aggregates
   */
  public Set<String> aggregateFunctions(String dialect) {
    return aggregates.getOrDefault(dialect.toUpperCase(Locale.ROOT), Collections.emptySet());
  }

  /** A dataset backed by a named table, a view, or an inline query. */
  public static final class Dataset {
    private final JsonNode node;

    private Dataset(JsonNode node) {
      this.node = node;
    }

    /**
     * @return the model name
     */
    public String name() {
      return node.get("name").textValue();
    }

    /**
     * @return the source exactly as declared in the document
     */
    public String source() {
      return node.get("source").textValue();
    }

    /**
     * @return the optional description
     */
    @Nullable
    public String description() {
      return node.path("description").textValue();
    }

    /**
     * @return the ordered fields
     */
    public List<Member> fields() {
      return elements(node, "fields", Member::new);
    }

    /**
     * @return dataset-scoped metrics
     */
    public List<Member> metrics() {
      return elements(node, "metrics", Member::new);
    }

    /**
     * @return the declared primary key in order
     */
    public List<String> primaryKey() {
      return elements(node, "primary_key", JsonNode::textValue);
    }

    /**
     * @return the declared unique keys
     */
    public List<List<String>> uniqueKeys() {
      return elements(node, "unique_keys", key -> values(key, JsonNode::textValue));
    }
  }

  /** A field or metric with its original expression and metadata. */
  public static final class Member {
    private final JsonNode node;

    private Member(JsonNode node) {
      this.node = node;
    }

    /**
     * @return the field or metric name
     */
    public String name() {
      return node.get("name").textValue();
    }

    /**
     * @return the dialect-specific expressions in declaration order
     */
    public List<DialectExpression> expressions() {
      return elements(node.path("expression"), "dialects", DialectExpression::new);
    }

    /**
     * @return the declared Ossie datatype if supplied
     */
    @Nullable
    public String datatype() {
      return node.path("datatype").textValue();
    }

    /**
     * @return a detached copy of the member, including vendor and discovery metadata
     */
    @JsonValue
    public JsonNode document() {
      return node.deepCopy();
    }
  }

  /** An expression supplied for one named dialect. */
  public static final class DialectExpression {
    private final JsonNode node;

    private DialectExpression(JsonNode node) {
      this.node = node;
    }

    /**
     * @return the dialect label
     */
    public String dialect() {
      return node.get("dialect").textValue();
    }

    /**
     * @return the native expression
     */
    public String expression() {
      return node.get("expression").textValue();
    }
  }

  /** A forward relationship and its ordered join fields. */
  public static final class Relationship {
    private final JsonNode node;

    private Relationship(JsonNode node) {
      this.node = node;
    }

    /**
     * @return the relationship name
     */
    public String name() {
      return node.get("name").textValue();
    }

    /**
     * @return the origin dataset
     */
    public String from() {
      return node.get("from").textValue();
    }

    /**
     * @return the target dataset
     */
    public String to() {
      return node.get("to").textValue();
    }

    /**
     * @return model field names on the origin dataset
     */
    public List<String> fromColumns() {
      return elements(node, "from_columns", JsonNode::textValue);
    }

    /**
     * @return model field names on the target dataset
     */
    public List<String> toColumns() {
      return elements(node, "to_columns", JsonNode::textValue);
    }
  }

  private static <T> List<T> elements(JsonNode parent, String field, Function<JsonNode, T> map) {
    return values(parent.path(field), map);
  }

  private static <T> List<T> values(JsonNode nodes, Function<JsonNode, T> map) {
    List<T> result = new ArrayList<>();
    for (JsonNode node : nodes) {
      result.add(map.apply(node));
    }
    return Collections.unmodifiableList(result);
  }
}
