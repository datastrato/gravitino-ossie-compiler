/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.ir;

import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery;
import com.datastrato.gravitino.semantic.compiler.internal.binding.BoundExpression;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.calcite.sql.SqlNode;

/**
 * The Semantic IR: the lowering plan in model terms. Branches aggregate components at their home
 * datasets, combine on the dimension keys, and then evaluate model-scoped metrics, window
 * functions, sorting, and pagination.
 */
public final class SemanticPlan {
  private final List<Branch> branches;
  private final List<String> combineKeys;
  private final List<MetricValue> metrics;
  private final List<WindowStep> windows;
  private final List<SemanticQuery.SortKey> sorts;
  @Nullable private final Long limit;
  @Nullable private final Long offset;
  private final OutputNames outputs;

  /**
   * Creates the lowering plan.
   *
   * @param branches one per home dataset, or a single anchor branch for dimension-only queries
   * @param combineKeys dimension output names the branches merge on
   * @param metrics model-scoped metrics evaluated from component values
   * @param windows window steps evaluated over the combined rows
   * @param sorts resolved output sort keys
   * @param limit row limit, or null
   * @param offset row offset, or null
   * @param outputs output column names in query order
   */
  public SemanticPlan(
      List<Branch> branches,
      List<String> combineKeys,
      List<MetricValue> metrics,
      List<WindowStep> windows,
      List<SemanticQuery.SortKey> sorts,
      @Nullable Long limit,
      @Nullable Long offset,
      List<String> outputs) {
    this(branches, combineKeys, metrics, windows, sorts, limit, offset, new OutputNames(outputs));
  }

  /**
   * Creates a plan with its resolved output identifiers.
   *
   * @param branches one per home dataset, or a single anchor branch for dimension-only queries
   * @param combineKeys dimension output names the branches merge on
   * @param metrics model-scoped metrics evaluated from component values
   * @param windows window steps evaluated over the combined rows
   * @param sorts resolved output sort keys
   * @param limit row limit, or null
   * @param offset row offset, or null
   * @param outputs resolved SQL keys and public result labels
   */
  public SemanticPlan(
      List<Branch> branches,
      List<String> combineKeys,
      List<MetricValue> metrics,
      List<WindowStep> windows,
      List<SemanticQuery.SortKey> sorts,
      @Nullable Long limit,
      @Nullable Long offset,
      OutputNames outputs) {
    this.branches = immutable(branches);
    this.combineKeys = immutable(combineKeys);
    this.metrics = immutable(metrics);
    this.windows = immutable(windows);
    this.sorts = immutable(sorts);
    this.limit = limit;
    this.offset = offset;
    this.outputs = outputs;
  }

  /**
   * @return branches, one per home dataset
   */
  public List<Branch> getBranches() {
    return branches;
  }

  /**
   * @return dimension output names the branches merge on
   */
  public List<String> getCombineKeys() {
    return combineKeys;
  }

  /**
   * @return model-scoped metrics evaluated from component values
   */
  public List<MetricValue> getMetrics() {
    return metrics;
  }

  /**
   * @return window steps over the combined rows
   */
  public List<WindowStep> getWindows() {
    return windows;
  }

  /**
   * @return resolved output sort keys
   */
  public List<SemanticQuery.SortKey> getSorts() {
    return sorts;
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
   * @return output column names in query order
   */
  public List<String> getOutputs() {
    return outputs.keys();
  }

  /**
   * @return the mapping from internal columns to result labels
   */
  public OutputNames outputNames() {
    return outputs;
  }

  private static <T> List<T> immutable(List<T> values) {
    return Collections.unmodifiableList(new ArrayList<>(values));
  }

  /** The components that share one home dataset, computed in one subquery. */
  public static final class Branch {
    private final String homeDataset;
    private final List<JoinStep> joins;
    private final List<DimensionLookup> lookups;
    @Nullable private final KeyRelation keyRelation;
    @Nullable private final BoundExpression filter;
    private final boolean requiresOriginalRows;
    private final List<Component> components;
    private final List<DimensionValue> dimensions;
    private final boolean anchor;

    /**
     * Creates a branch.
     *
     * @param homeDataset dataset the branch reads its rows from
     * @param joins relationship steps from the home dataset, shared prefixes emitted once
     * @param keyRelation deduplication over the home join fields, or null without joins
     * @param filter row filter applied to the joined rows, or null
     * @param components aggregates evaluated in this branch
     * @param dimensions named dimension values in output order
     * @param anchor whether this branch supplies the rows of a dimension-only query
     */
    public Branch(
        String homeDataset,
        List<JoinStep> joins,
        @Nullable KeyRelation keyRelation,
        @Nullable BoundExpression filter,
        List<Component> components,
        List<DimensionValue> dimensions,
        boolean anchor) {
      this.homeDataset = homeDataset;
      this.joins = immutable(joins);
      this.filter = filter;
      BoundExpression joinedFilter = getJoinedFilter();
      this.requiresOriginalRows =
          (!this.joins.isEmpty()
                  && filter != null
                  && !BoundExpression.deterministic(filter.getPhysical()))
              || this.joins.stream()
                  .anyMatch(
                      step -> !BoundExpression.deterministic(step.getCondition().getPhysical()))
              || dimensions.stream()
                  .anyMatch(
                      dim -> !BoundExpression.deterministic(dim.getExpression().getPhysical()));
      this.lookups =
          requiresOriginalRows
              ? Collections.emptyList()
              : DimensionLookup.plan(this.joins, dimensions, joinedFilter);
      this.keyRelation = !anchor && lookups.isEmpty() ? keyRelation : null;
      this.components = immutable(components);
      this.dimensions = immutable(dimensions);
      this.anchor = anchor;
    }

    /**
     * @return dataset the branch reads its rows from
     */
    public String getHomeDataset() {
      return homeDataset;
    }

    /**
     * @return relationship steps from the home dataset
     */
    public List<JoinStep> getJoins() {
      return joins;
    }

    /**
     * @return dimension-side lookups chosen for this branch, in first-hop order
     */
    public List<DimensionLookup> getLookups() {
      return lookups;
    }

    /**
     * @return physical home keys that cannot be NULL in the general key relation. An inner equality
     *     join requires a match at every preceding equality step on its path.
     */
    public Set<String> matchedHomeKeys() {
      Map<String, Set<String>> keysByAlias = new LinkedHashMap<>();
      Set<String> required = new LinkedHashSet<>();
      for (JoinStep step : joins) {
        if (!DimensionLookup.keyEqualities(
            step.getCondition().getPhysical(), step.getParentAlias(), step.getAlias())) {
          continue;
        }
        Set<String> rootKeys = keysByAlias.get(step.getParentAlias());
        if (step.getParentAlias().equals(homeDataset)) {
          rootKeys = new LinkedHashSet<>();
          for (List<String> field : BoundExpression.columns(step.getCondition().getPhysical())) {
            if (field.get(0).equals(homeDataset)) {
              rootKeys.add(field.get(1));
            }
          }
        }
        if (rootKeys != null) {
          keysByAlias.put(step.getAlias(), rootKeys);
          if ("INNER".equals(step.getJoinType())) {
            required.addAll(rootKeys);
          }
        }
      }
      return required;
    }

    /**
     * @return model-level inputs to general deduplication, when supplied by the planner
     */
    @Nullable
    public KeyRelation getKeyRelation() {
      return keyRelation;
    }

    /**
     * @return row filter, or null
     */
    @Nullable
    public BoundExpression getFilter() {
      return filter;
    }

    /**
     * @return the filter when it references a joined dataset, or null otherwise
     */
    @Nullable
    public BoundExpression getJoinedFilter() {
      return filter != null
              && filter.getDatasets().stream().anyMatch(name -> !homeDataset.equals(name))
          ? filter
          : null;
    }

    /**
     * @return whether a join condition, filter, or grouping dimension can vary between rows with
     *     the same keys
     */
    public boolean requiresOriginalRows() {
      return requiresOriginalRows;
    }

    /**
     * A named source can be a view that samples or computes new keys on every read. When a
     * dimension lookup cannot preserve the joins, count each original fact once per result group
     * without reading it again. A dimension-only anchor already selects distinct result tuples.
     *
     * @return whether to deduplicate joined matches by source row and projected dimensions
     */
    public boolean deduplicatesSourceRows() {
      return !anchor && !joins.isEmpty() && lookups.isEmpty();
    }

    /**
     * @return aggregates evaluated in this branch
     */
    public List<Component> getComponents() {
      return components;
    }

    /**
     * @return named dimension values in output order
     */
    public List<DimensionValue> getDimensions() {
      return dimensions;
    }

    /**
     * @return dimension output names
     */
    public List<String> getGroupBy() {
      List<String> names = new ArrayList<>();
      for (DimensionValue dimension : dimensions) {
        names.add(dimension.getOutput());
      }
      return names;
    }

    /**
     * @return whether this branch anchors a dimension-only query
     */
    public boolean isAnchor() {
      return anchor;
    }
  }

  /** One relationship step of a branch. */
  public static final class JoinStep {
    private final List<String> path;
    private final String parentAlias;
    private final String alias;
    private final List<String> dimensions;
    private final boolean filter;
    private final String joinType;
    private final String toDataset;
    private final BoundExpression condition;
    private final List<SqlNode> sourceProjection;

    /**
     * Creates a join step.
     *
     * @param path relationship names from the home to this join
     * @param parentAlias SQL alias of the preceding path prefix
     * @param alias SQL alias of this path
     * @param dimensions dimension outputs using this path
     * @param filter whether the filter reads this path
     * @param joinType LEFT or INNER
     * @param toDataset dataset the step joins to
     * @param condition ON predicate pairing the relationship columns
     */
    public JoinStep(
        List<String> path,
        String parentAlias,
        String alias,
        String joinType,
        String toDataset,
        BoundExpression condition,
        List<String> dimensions,
        boolean filter) {
      this(
          path,
          parentAlias,
          alias,
          joinType,
          toDataset,
          condition,
          dimensions,
          filter,
          Collections.emptyList());
    }

    /**
     * @param path relationship names from the home to this join
     * @param parentAlias SQL alias of the preceding path prefix
     * @param alias SQL alias of this path
     * @param joinType LEFT or INNER
     * @param toDataset dataset the step joins to
     * @param condition bound ON predicate
     * @param dimensions dimension outputs using this path
     * @param filter whether the filter reads this path
     * @param sourceProjection source columns and a row-presence marker, or empty for a plain source
     */
    public JoinStep(
        List<String> path,
        String parentAlias,
        String alias,
        String joinType,
        String toDataset,
        BoundExpression condition,
        List<String> dimensions,
        boolean filter,
        List<SqlNode> sourceProjection) {
      this.path = immutable(path);
      this.parentAlias = parentAlias;
      this.alias = alias;
      this.dimensions = immutable(dimensions);
      this.filter = filter;
      this.joinType = joinType;
      this.toDataset = toDataset;
      this.condition = condition;
      this.sourceProjection = immutable(sourceProjection);
    }

    /**
     * @return declared relationship name
     */
    public String getRelationship() {
      return path.get(path.size() - 1);
    }

    /**
     * @return relationship names identifying this table instance
     */
    public List<String> getPath() {
      return path;
    }

    /**
     * @return parent table alias
     */
    public String getParentAlias() {
      return parentAlias;
    }

    /**
     * @return table alias used by the bound SQL expressions
     */
    public String getAlias() {
      return alias;
    }

    /**
     * @return dimension outputs using this path
     */
    public List<String> getDimensions() {
      return dimensions;
    }

    /**
     * @return whether the filter uses this path
     */
    public boolean isFilter() {
      return filter;
    }

    /**
     * @return LEFT or INNER
     */
    public String getJoinType() {
      return joinType;
    }

    /**
     * @return dataset the step joins to
     */
    public String getToDataset() {
      return toDataset;
    }

    /**
     * @return ON predicate
     */
    public BoundExpression getCondition() {
      return condition;
    }

    /**
     * @return columns projected before this join, or empty for a plain source
     */
    public List<SqlNode> getSourceProjection() {
      return sourceProjection;
    }
  }

  /** The deduplicated (join key, dimension value) relation that counts each home row once. */
  public static final class KeyRelation {
    private final List<String> fields;

    /**
     * @param fields home fields the relation is keyed on, such as {@code orders.customer_id}
     */
    public KeyRelation(List<String> fields) {
      this.fields = immutable(fields);
    }

    /**
     * @return home fields the relation is keyed on
     */
    public List<String> getFields() {
      return fields;
    }
  }

  /** A dimension value produced inside a branch under its output name. */
  public static final class DimensionValue {
    private final String output;
    private final BoundExpression expression;

    /**
     * @param output output column name
     * @param expression dimension expression evaluated over the joined datasets
     */
    public DimensionValue(String output, BoundExpression expression) {
      this.output = output;
      this.expression = expression;
    }

    /**
     * @return output column name
     */
    public String getOutput() {
      return output;
    }

    /**
     * @return dimension expression
     */
    public BoundExpression getExpression() {
      return expression;
    }
  }

  /** One aggregate evaluated at its home dataset. */
  public static final class Component {
    private final String name;
    private final BoundExpression aggregate;

    /**
     * @param name internal measure name
     * @param aggregate one AGG call expression
     */
    public Component(String name, BoundExpression aggregate) {
      this.name = name;
      this.aggregate = aggregate;
    }

    /**
     * @return internal measure name
     */
    public String getName() {
      return name;
    }

    /**
     * @return one AGG call expression
     */
    public BoundExpression getAggregate() {
      return aggregate;
    }
  }

  /** A model-scoped metric evaluated from component values after branches combine. */
  public static final class MetricValue {
    private final String metric;
    private final BoundExpression expression;
    private final String output;

    /**
     * @param metric model metric name
     * @param expression selected model formula and its physical expression over component values
     * @param output output column name
     */
    public MetricValue(String metric, BoundExpression expression, String output) {
      this.metric = metric;
      this.expression = expression;
      this.output = output;
    }

    /**
     * @return model metric name
     */
    public String getMetric() {
      return metric;
    }

    /**
     * @return selected model formula and its physical expression over component values
     */
    public BoundExpression getExpression() {
      return expression;
    }

    /**
     * @return output column name
     */
    public String getOutput() {
      return output;
    }
  }

  /** A window function evaluated over the combined rows, before sorting and pagination. */
  public static final class WindowStep {
    private final String metric;
    private final BoundExpression window;
    private final String output;

    /**
     * @param metric model metric name
     * @param window window call with the effective OVER clause in model and physical terms
     * @param output output column name
     */
    public WindowStep(String metric, BoundExpression window, String output) {
      this.metric = metric;
      this.window = window;
      this.output = output;
    }

    /**
     * @return model metric name
     */
    public String getMetric() {
      return metric;
    }

    /**
     * @return window expression with an OVER clause
     */
    public BoundExpression getWindow() {
      return window;
    }

    /**
     * @return output column name
     */
    public String getOutput() {
      return output;
    }
  }
}
