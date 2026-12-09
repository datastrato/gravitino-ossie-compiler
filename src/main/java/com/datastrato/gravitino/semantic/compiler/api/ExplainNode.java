/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.annotation.Nullable;

/** A node of the Semantic IR tree, described with model names. */
public abstract class ExplainNode {
  /** Semantic operator kinds. */
  public enum Type {
    /** A home dataset that supplies the rows of a branch. */
    DATASET,
    /** One relationship step of a branch, with its join type. */
    JOIN,
    /** Distinct dimension keys and grouping fields for one first-hop relationship. */
    DIMENSION_LOOKUP,
    /** The deduplicated join-key relation that counts each home row once. */
    KEY_RELATION,
    /** Each original home row contributes once per projected dimension tuple. */
    ROW_DEDUPLICATION,
    /** The row filter applied before aggregation. */
    FILTER,
    /** Component aggregates of one branch, grouped by the dimensions. */
    AGGREGATE,
    /** A branch: components sharing one home dataset. */
    BRANCH,
    /** Merging branches on the dimension keys. */
    COMBINE,
    /** A model-scoped metric computed from component values. */
    METRIC,
    /** A window function evaluated over the combined rows. */
    WINDOW,
    /** Final output ordering. */
    SORT,
    /** Row offset and limit. */
    LIMIT,
    /** Final output columns. */
    OUTPUT;

    /**
     * @return stable uppercase wire name, independent of host enum casing settings
     */
    @JsonValue
    public String jsonValue() {
      return name();
    }
  }

  private final Type type;
  private final List<ExplainNode> inputs;

  private ExplainNode(Type type, List<ExplainNode> inputs) {
    this.type = type;
    this.inputs = immutable(inputs);
  }

  /**
   * @return semantic operator kind
   */
  public Type getType() {
    return type;
  }

  /**
   * @return child nodes; one input for a linear step, one per branch under COMBINE
   */
  public List<ExplainNode> getInputs() {
    return inputs;
  }

  private static <T> List<T> immutable(@Nullable List<T> values) {
    return Collections.unmodifiableList(
        values == null ? new ArrayList<>() : new ArrayList<>(values));
  }

  /** The home dataset that supplies the rows of a branch. */
  public static final class Dataset extends ExplainNode {
    private final String dataset;

    /**
     * @param dataset model dataset name
     */
    public Dataset(String dataset) {
      super(Type.DATASET, Collections.emptyList());
      this.dataset = dataset;
    }

    /**
     * @return model dataset name
     */
    public String getDataset() {
      return dataset;
    }
  }

  /** One relationship step of a branch. */
  public static final class Join extends ExplainNode {
    private final String relationship;
    private final String joinType;
    private final String toDataset;
    private final List<String> path;
    private final List<String> dimensions;
    private final boolean filter;

    /**
     * @param relationship declared relationship name
     * @param joinType LEFT or INNER
     * @param toDataset the dataset the step joins to
     * @param path relationship names from the branch home to this join
     * @param dimensions dimension outputs bound to this path
     * @param filter whether the row filter reads this path
     * @param input previous step
     */
    public Join(
        String relationship,
        String joinType,
        String toDataset,
        List<String> path,
        List<String> dimensions,
        boolean filter,
        ExplainNode input) {
      super(Type.JOIN, Collections.singletonList(input));
      this.relationship = relationship;
      this.joinType = joinType;
      this.toDataset = toDataset;
      this.path = immutable(path);
      this.dimensions = immutable(dimensions);
      this.filter = filter;
    }

    /**
     * @return declared relationship name
     */
    public String getRelationship() {
      return relationship;
    }

    /**
     * @return LEFT or INNER
     */
    public String getJoinType() {
      return joinType;
    }

    /**
     * @return the dataset the step joins to
     */
    public String getToDataset() {
      return toDataset;
    }

    /**
     * @return the selected relationship path in model names
     */
    public List<String> getPath() {
      return path;
    }

    /**
     * @return dimension output names reading this join
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> getDimensions() {
      return dimensions;
    }

    /**
     * @return whether the filter reads this join
     */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    public boolean isFilter() {
      return filter;
    }
  }

  /** The distinct tuples joined to the fact rows for one first-hop relationship. */
  public static final class DimensionLookup extends ExplainNode {
    private final String relationship;
    private final List<String> keys;
    private final List<String> groupingFields;

    /**
     * @param relationship first-hop relationship from this branch
     * @param keys model key fields on the dimension side
     * @param groupingFields model fields retained by this lookup
     * @param input previous step
     */
    public DimensionLookup(
        String relationship, List<String> keys, List<String> groupingFields, ExplainNode input) {
      super(Type.DIMENSION_LOOKUP, Collections.singletonList(input));
      this.relationship = relationship;
      this.keys = immutable(keys);
      this.groupingFields = immutable(groupingFields);
    }

    /**
     * @return first-hop relationship
     */
    public String getRelationship() {
      return relationship;
    }

    /**
     * @return dimension-side model key fields
     */
    public List<String> getKeys() {
      return keys;
    }

    /**
     * @return grouping fields retained by the lookup
     */
    public List<String> getGroupingFields() {
      return groupingFields;
    }
  }

  /** The deduplicated join-key relation that counts each home row once per group. */
  public static final class KeyRelation extends ExplainNode {
    private final List<String> fields;

    /**
     * @param fields home join fields the relation is keyed on
     * @param input previous step
     */
    public KeyRelation(List<String> fields, ExplainNode input) {
      super(Type.KEY_RELATION, Collections.singletonList(input));
      this.fields = immutable(fields);
    }

    /**
     * @return home join fields
     */
    public List<String> getFields() {
      return fields;
    }
  }

  /** Collapses repeated join matches for each home row and projected dimension tuple. */
  public static final class RowDeduplication extends ExplainNode {
    private final List<String> fields;

    /**
     * @param fields home fields used by the joins, filter, or grouping expressions
     * @param input joined and filtered rows
     */
    public RowDeduplication(List<String> fields, ExplainNode input) {
      super(Type.ROW_DEDUPLICATION, Collections.singletonList(input));
      this.fields = immutable(fields);
    }

    /**
     * @return model-level home fields used by this step. Separate source rows may share these
     *     values.
     */
    public List<String> getFields() {
      return fields;
    }
  }

  /** The row filter applied before aggregation. */
  public static final class Filter extends ExplainNode {
    private final String predicate;

    /**
     * @param predicate filter expression in the target dialect
     * @param input previous step
     */
    public Filter(String predicate, ExplainNode input) {
      super(Type.FILTER, Collections.singletonList(input));
      this.predicate = predicate;
    }

    /**
     * @return filter expression
     */
    public String getPredicate() {
      return predicate;
    }
  }

  /** Component aggregates of one branch, grouped by the dimensions. */
  public static final class Aggregate extends ExplainNode {
    private final List<String> components;
    private final List<String> groupBy;

    /**
     * @param components component names evaluated in this branch
     * @param groupBy dimension output names
     * @param input previous step
     */
    public Aggregate(List<String> components, List<String> groupBy, ExplainNode input) {
      super(Type.AGGREGATE, Collections.singletonList(input));
      this.components = immutable(components);
      this.groupBy = immutable(groupBy);
    }

    /**
     * @return component names
     */
    public List<String> getComponents() {
      return components;
    }

    /**
     * @return dimension output names
     */
    public List<String> getGroupBy() {
      return groupBy;
    }
  }

  /** A branch: the components that share one home dataset. */
  public static final class Branch extends ExplainNode {
    private final String homeDataset;

    /**
     * @param homeDataset the dataset the branch aggregates
     * @param input the branch's innermost step
     */
    public Branch(String homeDataset, ExplainNode input) {
      super(Type.BRANCH, Collections.singletonList(input));
      this.homeDataset = homeDataset;
    }

    /**
     * @return the dataset the branch aggregates
     */
    public String getHomeDataset() {
      return homeDataset;
    }
  }

  /** Merging branches on the dimension keys, NULLs treated as equal. */
  public static final class Combine extends ExplainNode {
    private final List<String> keys;

    /**
     * @param keys dimension output names the branches merge on
     * @param inputs one node per branch
     */
    public Combine(List<String> keys, List<ExplainNode> inputs) {
      super(Type.COMBINE, inputs);
      this.keys = immutable(keys);
    }

    /**
     * @return dimension output names
     */
    public List<String> getKeys() {
      return keys;
    }
  }

  /** A model-scoped metric computed from component values. */
  public static final class Metric extends ExplainNode {
    private final String metric;
    private final String expression;

    /**
     * @param metric model metric name
     * @param expression selected target-dialect formula using model field names
     * @param input previous step
     */
    public Metric(String metric, String expression, ExplainNode input) {
      super(Type.METRIC, Collections.singletonList(input));
      this.metric = metric;
      this.expression = expression;
    }

    /**
     * @return model metric name
     */
    public String getMetric() {
      return metric;
    }

    /**
     * @return selected target-dialect formula using model field names
     */
    public String getExpression() {
      return expression;
    }
  }

  /** A window function evaluated over the combined rows, before sorting and pagination. */
  public static final class Window extends ExplainNode {
    private final String metric;
    private final String specification;

    /**
     * @param metric model metric name
     * @param specification effective OVER clause in the target dialect
     * @param input previous step
     */
    public Window(String metric, String specification, ExplainNode input) {
      super(Type.WINDOW, Collections.singletonList(input));
      this.metric = metric;
      this.specification = specification;
    }

    /**
     * @return model metric name
     */
    public String getMetric() {
      return metric;
    }

    /**
     * @return window specification
     */
    public String getSpecification() {
      return specification;
    }
  }

  /** Final output ordering, including NULL placement and tie-breaking. */
  public static final class Sort extends ExplainNode {
    private final List<SemanticQuery.SortKey> keys;

    /**
     * @param keys resolved sort keys
     * @param input previous step
     */
    public Sort(List<SemanticQuery.SortKey> keys, ExplainNode input) {
      super(Type.SORT, Collections.singletonList(input));
      this.keys = immutable(keys);
    }

    /**
     * @return resolved sort keys
     */
    public List<SemanticQuery.SortKey> getKeys() {
      return keys;
    }
  }

  /** Row offset and limit. */
  public static final class Limit extends ExplainNode {
    @Nullable private final Long limit;
    private final long offset;

    /**
     * @param limit maximum rows to return, or null for an offset alone
     * @param offset rows to skip
     * @param input previous step
     */
    public Limit(@Nullable Long limit, long offset, ExplainNode input) {
      super(Type.LIMIT, Collections.singletonList(input));
      this.limit = limit;
      this.offset = offset;
    }

    /**
     * @return maximum rows, or null when the query has no limit
     */
    @Nullable
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Long getLimit() {
      return limit;
    }

    /**
     * @return rows to skip
     */
    public long getOffset() {
      return offset;
    }
  }

  /** Final output columns in query order. */
  public static final class Output extends ExplainNode {
    private final List<String> columns;

    /**
     * @param columns output names, dimensions first then metrics
     * @param input previous step
     */
    public Output(List<String> columns, ExplainNode input) {
      super(Type.OUTPUT, Collections.singletonList(input));
      this.columns = immutable(columns);
    }

    /**
     * @return output names
     */
    public List<String> getColumns() {
      return columns;
    }
  }
}
