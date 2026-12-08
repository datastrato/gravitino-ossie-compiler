/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.annotation.Nullable;

/**
 * A semantic query: dimensions, metrics, and an optional row filter. Join paths are derived from
 * the model; {@code using} and {@code innerJoin} adjust them by relationship name.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonDeserialize(using = SemanticQueryJson.class)
public final class SemanticQuery {
  private final List<Dimension> dimensions;
  private final List<Metric> metrics;
  @Nullable private final String filter;
  private final List<String> filterUsing;
  private final List<String> innerJoin;
  private final List<SortKey> orderBy;
  @Nullable private final Long limit;
  @Nullable private final Long offset;
  private final List<String> extensions;

  /**
   * Creates a query; null optional lists are treated as empty.
   *
   * @param dimensions dimension selections in output order
   * @param metrics metric selections in output order
   * @param filter boolean expression over fields of one dataset, or null
   * @param filterUsing relationship names that select the filter's path
   * @param innerJoin relationship names joined with INNER JOIN
   * @param orderBy output sort keys
   * @param limit nonnegative row limit, or null
   * @param offset nonnegative row offset, or null for zero
   * @param extensions names of requested behavior extensions
   */
  @JsonCreator
  public SemanticQuery(
      @JsonProperty("dimensions") @Nullable List<Dimension> dimensions,
      @JsonProperty("metrics") @Nullable List<Metric> metrics,
      @JsonProperty("filter") @Nullable String filter,
      @JsonProperty("filter_using") @Nullable List<String> filterUsing,
      @JsonProperty("inner_join") @Nullable List<String> innerJoin,
      @JsonProperty("order_by") @Nullable List<SortKey> orderBy,
      @JsonProperty("limit") @Nullable Long limit,
      @JsonProperty("offset") @Nullable Long offset,
      @JsonProperty("extensions") @Nullable List<String> extensions) {
    this.dimensions = copy(dimensions);
    this.metrics = copy(metrics);
    this.filter = filter;
    this.filterUsing = copy(filterUsing);
    this.innerJoin = copy(innerJoin);
    this.orderBy = copy(orderBy);
    this.limit = limit;
    this.offset = offset;
    this.extensions = copy(extensions);
  }

  /**
   * Reads a Layer 3 query document using the same wire contract as the command-line query file.
   *
   * @param document query object with omitted optional properties
   * @return the decoded query in declaration order
   * @throws IllegalArgumentException for malformed JSON values or unsupported properties
   */
  public static SemanticQuery fromJson(JsonNode document) {
    return SemanticQueryJson.decode(document);
  }

  /**
   * @return dimension selections in output order
   */
  public List<Dimension> getDimensions() {
    return dimensions;
  }

  /**
   * @return metric selections in output order
   */
  public List<Metric> getMetrics() {
    return metrics;
  }

  /**
   * @return row filter applied before aggregation, or null
   */
  @Nullable
  public String getFilter() {
    return filter;
  }

  /**
   * @return relationship names selecting the filter's path
   */
  @JsonProperty("filter_using")
  public List<String> getFilterUsing() {
    return filterUsing;
  }

  /**
   * @return relationship names joined with INNER JOIN
   */
  @JsonProperty("inner_join")
  public List<String> getInnerJoin() {
    return innerJoin;
  }

  /**
   * @return output sort keys
   */
  @JsonProperty("order_by")
  public List<SortKey> getOrderBy() {
    return orderBy;
  }

  /**
   * @return row limit, or null
   */
  @Nullable
  public Long getLimit() {
    return limit;
  }

  /**
   * @return row offset, or null
   */
  @Nullable
  public Long getOffset() {
    return offset;
  }

  /**
   * @return names of requested behavior extensions
   */
  public List<String> getExtensions() {
    return extensions;
  }

  private static <T> List<T> copy(@Nullable List<T> values) {
    return Collections.unmodifiableList(
        values == null ? new ArrayList<>() : new ArrayList<>(values));
  }

  /**
   * A dimension selection: a field reference such as {@code customers.region}, or an expression
   * over the fields of one dataset (requires the dimension-expressions extension).
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static final class Dimension {
    @Nullable private final String field;
    @Nullable private final String expression;
    @Nullable private final String alias;
    private final List<String> using;

    /**
     * @param reference model reference in the Layer 3 string shorthand
     * @return a directly selected member
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static Dimension reference(String reference) {
      return new Dimension(reference, null, null, null);
    }

    /**
     * Creates a dimension.
     *
     * @param field model field reference, or null when an expression is given
     * @param expression expression over fields of one dataset, or null
     * @param alias output name override, or null
     * @param using relationship names that select the path to this dimension's dataset
     */
    @JsonCreator
    public Dimension(
        @JsonProperty("field") @Nullable String field,
        @JsonProperty("expression") @Nullable String expression,
        @JsonProperty("alias") @Nullable String alias,
        @JsonProperty("using") @Nullable List<String> using) {
      this.field = field;
      this.expression = expression;
      this.alias = alias;
      this.using = copy(using);
    }

    /**
     * @return model field reference, or null
     */
    @Nullable
    public String getField() {
      return field;
    }

    /**
     * @return dimension expression, or null
     */
    @Nullable
    public String getExpression() {
      return expression;
    }

    /**
     * @return output name override, or null
     */
    @Nullable
    public String getAlias() {
      return alias;
    }

    /**
     * @return relationship names that select the path
     */
    public List<String> getUsing() {
      return using;
    }
  }

  /** A metric selection: a model metric reference with an optional output alias. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static final class Metric {
    private final String metric;
    @Nullable private final String alias;

    /**
     * @param reference model reference in the Layer 3 string shorthand
     * @return a directly selected member
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static Metric reference(String reference) {
      return new Metric(reference, null);
    }

    /**
     * Creates a metric selection.
     *
     * @param metric model metric reference such as {@code orders.total_revenue}
     * @param alias output name override, or null
     */
    @JsonCreator
    public Metric(
        @JsonProperty("metric") String metric, @JsonProperty("alias") @Nullable String alias) {
      this.metric = metric;
      this.alias = alias;
    }

    /**
     * @return model metric reference
     */
    public String getMetric() {
      return metric;
    }

    /**
     * @return output name override, or null
     */
    @Nullable
    public String getAlias() {
      return alias;
    }
  }

  /** A sort key over an output column name. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static final class SortKey {
    private final String output;
    @Nullable private final String direction;
    @Nullable private final String nulls;

    /**
     * Creates a sort key.
     *
     * @param output output column name
     * @param direction ASC or DESC, or null for ascending
     * @param nulls FIRST or LAST, or null for the default placement
     */
    @JsonCreator
    public SortKey(
        @JsonProperty("output") String output,
        @JsonProperty("direction") @Nullable String direction,
        @JsonProperty("nulls") @Nullable String nulls) {
      this.output = output;
      this.direction = direction;
      this.nulls = nulls;
    }

    /**
     * @return output column name
     */
    public String getOutput() {
      return output;
    }

    /**
     * @return ASC or DESC, or null
     */
    @Nullable
    public String getDirection() {
      return direction;
    }

    /**
     * @return FIRST or LAST, or null
     */
    @Nullable
    public String getNulls() {
      return nulls;
    }
  }
}
