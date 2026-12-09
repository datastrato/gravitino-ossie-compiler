/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.cli;

import com.datastrato.gravitino.semantic.compiler.api.ExplainNode;
import com.datastrato.gravitino.semantic.compiler.api.Explanation;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.SortKey;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/** Renders an {@link Explanation} as an indented operator tree for terminals. */
final class ExplainText {
  private ExplainText() {}

  static String render(Explanation explanation) {
    StringBuilder text = new StringBuilder();
    text.append("model: ").append(explanation.getModel()).append('\n');
    append(explanation.getPlan(), "", "", text);
    return text.toString();
  }

  private static void append(ExplainNode node, String prefix, String branch, StringBuilder text) {
    text.append(prefix).append(branch).append(label(node)).append('\n');
    String childPrefix = prefix + (branch.isEmpty() ? "" : branch.equals("└─ ") ? "   " : "│  ");
    List<ExplainNode> inputs = node.getInputs();
    for (int i = 0; i < inputs.size(); i++) {
      append(inputs.get(i), childPrefix, i == inputs.size() - 1 ? "└─ " : "├─ ", text);
    }
  }

  private static String label(ExplainNode node) {
    switch (node.getType()) {
      case DATASET:
        return "Dataset [" + ((ExplainNode.Dataset) node).getDataset() + "]";
      case JOIN:
        ExplainNode.Join join = (ExplainNode.Join) node;
        return "Join [type="
            + join.getJoinType()
            + ", relationship="
            + join.getRelationship()
            + ", to="
            + join.getToDataset()
            + ", path="
            + join.getPath()
            + (join.getDimensions().isEmpty() ? "" : ", dimensions=" + join.getDimensions())
            + (join.isFilter() ? ", filter" : "")
            + "]";
      case DIMENSION_LOOKUP:
        ExplainNode.DimensionLookup lookup = (ExplainNode.DimensionLookup) node;
        return "DimensionLookup [relationship="
            + lookup.getRelationship()
            + ", keys="
            + lookup.getKeys()
            + ", groupingFields="
            + lookup.getGroupingFields()
            + "]";
      case KEY_RELATION:
        return "KeyRelation ["
            + String.join(", ", ((ExplainNode.KeyRelation) node).getFields())
            + "]";
      case ROW_DEDUPLICATION:
        return "RowDeduplication [fields="
            + ((ExplainNode.RowDeduplication) node).getFields()
            + "]";
      case FILTER:
        return "Filter [" + ((ExplainNode.Filter) node).getPredicate() + "]";
      case AGGREGATE:
        ExplainNode.Aggregate aggregate = (ExplainNode.Aggregate) node;
        return "Aggregate [components=["
            + String.join(", ", aggregate.getComponents())
            + "], groupBy=["
            + String.join(", ", aggregate.getGroupBy())
            + "]]";
      case BRANCH:
        return "Branch [home=" + ((ExplainNode.Branch) node).getHomeDataset() + "]";
      case COMBINE:
        return "Combine [keys=[" + String.join(", ", ((ExplainNode.Combine) node).getKeys()) + "]]";
      case METRIC:
        ExplainNode.Metric metric = (ExplainNode.Metric) node;
        return "Metric [" + metric.getMetric() + ": " + metric.getExpression() + "]";
      case WINDOW:
        ExplainNode.Window window = (ExplainNode.Window) node;
        return "Window [" + window.getMetric() + ": " + window.getSpecification() + "]";
      case SORT:
        return "Sort ["
            + ((ExplainNode.Sort) node)
                .getKeys().stream().map(ExplainText::key).collect(Collectors.joining(", "))
            + "]";
      case LIMIT:
        ExplainNode.Limit limit = (ExplainNode.Limit) node;
        String maximum = limit.getLimit() == null ? "" : "limit=" + limit.getLimit() + ", ";
        return "Limit [" + maximum + "offset=" + limit.getOffset() + "]";
      case OUTPUT:
        return "Output [" + String.join(", ", ((ExplainNode.Output) node).getColumns()) + "]";
      default:
        throw new IllegalArgumentException("Unsupported explain node: " + node.getType());
    }
  }

  private static String key(SortKey key) {
    String direction =
        key.getDirection() == null ? "ASC" : key.getDirection().toUpperCase(Locale.ROOT);
    String nulls =
        key.getNulls() == null ? "" : " NULLS " + key.getNulls().toUpperCase(Locale.ROOT);
    return key.getOutput() + " " + direction + nulls;
  }
}
