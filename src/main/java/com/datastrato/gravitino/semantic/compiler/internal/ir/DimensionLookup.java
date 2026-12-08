/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.ir;

import com.datastrato.gravitino.semantic.compiler.internal.binding.BoundExpression;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.DimensionValue;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.JoinStep;
import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;

/** Distinct join keys and grouping fields supplied by one first-hop subtree. */
public final class DimensionLookup {
  private final List<JoinStep> steps;
  private final List<DimensionValue> dimensions;
  private final boolean evaluatesFilter;

  private DimensionLookup(
      List<JoinStep> steps, List<DimensionValue> dimensions, boolean evaluatesFilter) {
    this.steps = ImmutableList.copyOf(steps);
    this.dimensions = ImmutableList.copyOf(dimensions);
    this.evaluatesFilter = evaluatesFilter;
  }

  /**
   * @return ordered subtree, starting with the relationship joined to the home
   */
  public List<JoinStep> getSteps() {
    return steps;
  }

  /**
   * @return grouping fields retained in the distinct lookup tuples
   */
  public List<DimensionValue> getDimensions() {
    return dimensions;
  }

  /**
   * @return whether the lookup retains the filter's Boolean result and a match marker
   */
  public boolean evaluatesFilter() {
    return evaluatesFilter;
  }

  static List<DimensionLookup> plan(
      String home,
      List<JoinStep> joins,
      List<DimensionValue> dimensions,
      @Nullable BoundExpression filter) {
    Map<String, List<JoinStep>> subtrees = new LinkedHashMap<>();
    Map<String, String> roots = new LinkedHashMap<>();
    for (JoinStep step : joins) {
      String root = roots.get(step.getParentAlias());
      SqlNode condition = step.getCondition().getPhysical();
      if (root == null) {
        if (!keyEqualities(condition, step.getParentAlias(), step.getAlias())) {
          return Collections.emptyList();
        }
        root = step.getAlias();
        subtrees.put(root, new ArrayList<>());
      } else {
        JoinStep first = subtrees.get(root).get(0);
        // When the first LEFT JOIN misses, later steps still see a NULL-extended parent.
        if (!"LEFT".equals(step.getJoinType())
            || ("LEFT".equals(first.getJoinType())
                && !rejectsMissingParent(condition, step.getParentAlias()))) {
          return Collections.emptyList();
        }
      }
      roots.put(step.getAlias(), root);
      subtrees.get(root).add(step);
    }
    Map<String, List<DimensionValue>> grouping = new LinkedHashMap<>();
    Set<List<String>> projected = new LinkedHashSet<>();
    for (DimensionValue dim : dimensions) {
      SqlNode expression = dim.getExpression().getPhysical();
      if (!(expression instanceof SqlIdentifier)
          || ((SqlIdentifier) expression).names.size() != 2) {
        return Collections.emptyList();
      }
      List<String> field = ((SqlIdentifier) expression).names;
      projected.add(field);
      String root = roots.get(field.get(0));
      if (root != null) {
        grouping.computeIfAbsent(root, ignored -> new ArrayList<>()).add(dim);
      }
    }
    String filterRoot = null;
    if (filter != null
        && filter.getDatasets().stream().anyMatch(dataset -> !dataset.equals(home))) {
      if (!BoundExpression.deterministic(filter.getPhysical())) {
        return Collections.emptyList();
      }
      Set<String> inputs = new LinkedHashSet<>();
      for (List<String> field : BoundExpression.columns(filter.getPhysical())) {
        String root = roots.get(field.get(0));
        inputs.add(root);
        if (root != null && !projected.contains(field)) {
          filterRoot = root;
        }
      }
      if (filterRoot != null && inputs.size() != 1) {
        return Collections.emptyList();
      }
    }
    List<DimensionLookup> result = new ArrayList<>();
    for (Map.Entry<String, List<JoinStep>> subtree : subtrees.entrySet()) {
      String root = subtree.getKey();
      result.add(
          new DimensionLookup(
              subtree.getValue(),
              grouping.getOrDefault(root, Collections.emptyList()),
              root.equals(filterRoot)));
    }
    return ImmutableList.copyOf(result);
  }

  /** A required equality on a parent column prevents a NULL-extended row from matching. */
  private static boolean rejectsMissingParent(SqlNode node, String parent) {
    if (!(node instanceof SqlCall)) {
      return false;
    }
    SqlCall call = (SqlCall) node;
    if (call.getKind() == SqlKind.AND) {
      return rejectsMissingParent(call.operand(0), parent)
          || rejectsMissingParent(call.operand(1), parent);
    }
    return call.getKind() == SqlKind.EQUALS
        && (columnOf(call.operand(0), parent) || columnOf(call.operand(1), parent));
  }

  /** Whether a relationship compares only ordinary columns from its parent and child. */
  static boolean keyEqualities(SqlNode node, String parent, String child) {
    if (!(node instanceof SqlCall)) {
      return false;
    }
    SqlCall call = (SqlCall) node;
    if (call.getKind() == SqlKind.AND) {
      return keyEqualities(call.operand(0), parent, child)
          && keyEqualities(call.operand(1), parent, child);
    }
    return call.getKind() == SqlKind.EQUALS
        && ((columnOf(call.operand(0), parent) && columnOf(call.operand(1), child))
            || (columnOf(call.operand(0), child) && columnOf(call.operand(1), parent)));
  }

  private static boolean columnOf(SqlNode node, String alias) {
    if (!(node instanceof SqlIdentifier)) {
      return false;
    }
    List<String> names = ((SqlIdentifier) node).names;
    return names.size() == 2 && alias.equals(names.get(0));
  }
}
