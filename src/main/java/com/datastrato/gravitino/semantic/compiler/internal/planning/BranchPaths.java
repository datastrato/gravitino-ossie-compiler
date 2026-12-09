/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.planning;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions.mapIdentifiers;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.identifier;

import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Relationship;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery;
import com.datastrato.gravitino.semantic.compiler.internal.binding.BoundExpression;
import com.datastrato.gravitino.semantic.compiler.internal.binding.ExpressionBinder;
import com.datastrato.gravitino.semantic.compiler.internal.binding.MemberReference;
import com.datastrato.gravitino.semantic.compiler.internal.binding.ModelIndex;
import com.datastrato.gravitino.semantic.compiler.internal.ir.JoinedFields;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.DimensionValue;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.JoinStep;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.KeyRelation;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.annotation.Nullable;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;

/** Table instances selected by ordered relationship prefixes within one fact or anchor branch. */
final class BranchPaths {
  private final String home;
  private final ModelIndex index;
  private final PathFinder finder;
  private final Map<List<String>, Table> tables = new LinkedHashMap<>();
  private final Map<String, Table> tablesByAlias = new LinkedHashMap<>();
  private final Map<String, Map<String, Table>> selections = new LinkedHashMap<>();
  private final Set<String> occupied = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
  private final Set<String> reserved = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
  private final Set<String> homeKeys = new LinkedHashSet<>();
  private int nextAlias = 1;

  BranchPaths(String home, ModelIndex index, PathFinder finder) {
    this.home = home;
    this.index = index;
    this.finder = finder;
    occupied.add(home);
    reserved.addAll(index.datasetNames());
  }

  void select(BoundExpression expression, List<String> using, @Nullable String output) {
    Map<String, Table> selected = new LinkedHashMap<>();
    selections.put(output, selected);
    for (String dataset : expression.getDatasets()) {
      if (dataset.equals(home)) {
        continue;
      }
      List<Relationship> path =
          finder.requirePath(home, dataset, using, output == null ? "filter" : "dimensions");
      String parent = home;
      List<String> prefix = new ArrayList<>();
      for (Relationship edge : path) {
        prefix.add(edge.name());
        Table table = tables.get(prefix);
        if (table == null) {
          table = new Table(edge, parent, allocate(edge.to()));
          tables.put(new ArrayList<>(prefix), table);
          tablesByAlias.put(table.alias, table);
          if (prefix.size() == 1) {
            for (String field : edge.fromColumns()) {
              addHomeKey(field);
            }
          }
        }
        parent = table.alias;
      }
      Table end = tables.get(prefix);
      if (output == null) {
        end.filter = true;
      } else {
        end.dimensions.add(output);
      }
      selected.put(dataset, end);
      end.includeColumns(expression.getPhysical());
    }
  }

  // Bind keys before choosing marker names. A later edge may read another field of its parent.
  void prepareFields(Set<String> innerJoins, ExpressionBinder binder) {
    for (Table table : tables.values()) {
      Relationship edge = table.edge;
      Table parent = tablesByAlias.get(table.parent);
      for (int i = 0; i < edge.fromColumns().size(); i++) {
        SqlNode left =
            binder.bindField(edge.from(), edge.fromColumns().get(i), "relationships").getPhysical();
        SqlNode right =
            binder.bindField(edge.to(), edge.toColumns().get(i), "relationships").getPhysical();
        table.leftKeys.add(left);
        table.rightKeys.add(right);
        if (parent != null) {
          parent.includeColumns(left);
        }
        table.includeColumns(right);
      }
    }
    for (Table table : tables.values()) {
      if (!innerJoins.contains(table.edge.name())) {
        table.fields = new JoinedFields(table.alias, table.columns);
      }
    }
  }

  BoundExpression bind(
      BoundExpression expression,
      @Nullable String output,
      boolean namedField,
      ExpressionBinder binder) {
    Map<String, Table> selected = selections.get(output);
    if (selected.isEmpty()) {
      return expression;
    }
    if (namedField) {
      return expression.withPhysical(
          selected.values().iterator().next().fieldValue(expression.getPhysical()));
    }
    // Keep the query's own operators outside the missing-row check for each model field.
    SqlNode value =
        mapIdentifiers(
            expression.getSemantic(),
            ref -> {
              String dataset = ref.names.get(0);
              SqlNode field =
                  binder
                      .bindField(
                          dataset, ref.names.get(1), output == null ? "filter" : "dimensions")
                      .getPhysical();
              Table table = selected.get(dataset);
              return table == null ? field : table.fieldValue(field);
            });
    return expression.withPhysical(value);
  }

  private String allocate(String dataset) {
    if (occupied.add(dataset)) {
      return dataset;
    }
    String alias;
    do {
      alias = "j" + nextAlias++;
    } while (reserved.contains(alias) || !occupied.add(alias));
    return alias;
  }

  @Nullable
  KeyRelation keys(
      SemanticQuery query, List<DimensionValue> dimensions, @Nullable BoundExpression filter) {
    for (int i = 0; i < dimensions.size(); i++) {
      String field = query.getDimensions().get(i).getField();
      if (field == null) {
        addHomeFields(dimensions.get(i).getExpression());
      } else if (dimensions.get(i).getExpression().getDatasets().contains(home)) {
        addHomeKey(new MemberReference(field).member());
      }
    }
    if (filter != null
        && filter.getDatasets().stream().anyMatch(dataset -> !home.equals(dataset))) {
      addHomeFields(filter);
    }
    return tables.isEmpty() ? null : new KeyRelation(new ArrayList<>(homeKeys));
  }

  private void addHomeKey(String field) {
    homeKeys.add(home + "." + index.field(home, field).name());
  }

  private void addHomeFields(BoundExpression expression) {
    for (List<String> field : BoundExpression.columns(expression.getSemantic())) {
      if (home.equals(field.get(0))) {
        addHomeKey(field.get(1));
      }
    }
  }

  List<JoinStep> joins() {
    // A child's ON expression can require its parent's presence marker.
    for (Table table : tables.values()) {
      Table parent = tablesByAlias.get(table.parent);
      SqlNode on = null;
      for (int i = 0; i < table.leftKeys.size(); i++) {
        SqlNode left = table.leftKeys.get(i);
        SqlNode eq =
            SqlStdOperatorTable.EQUALS.createCall(
                POS,
                parent == null ? left : parent.fieldValue(left),
                table.qualify(table.rightKeys.get(i)));
        on = on == null ? eq : SqlStdOperatorTable.AND.createCall(POS, on, eq);
      }
      table.condition = on;
    }
    List<JoinStep> result = new ArrayList<>();
    for (Map.Entry<List<String>, Table> entry : tables.entrySet()) {
      Table table = entry.getValue();
      Relationship edge = table.edge;
      Set<String> datasets = new LinkedHashSet<>();
      datasets.add(edge.from());
      datasets.add(edge.to());
      result.add(
          new JoinStep(
              entry.getKey(),
              table.parent,
              table.alias,
              table.fields == null ? "INNER" : "LEFT",
              edge.to(),
              new BoundExpression(table.condition, table.condition, datasets),
              table.dimensions,
              table.filter,
              table.fields == null ? Collections.emptyList() : table.fields.projection()));
    }
    return result;
  }

  private static final class Table {
    final Relationship edge;
    final String parent;
    final String alias;
    final List<String> dimensions = new ArrayList<>();
    final Set<String> columns = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    final List<SqlNode> leftKeys = new ArrayList<>();
    final List<SqlNode> rightKeys = new ArrayList<>();
    @Nullable JoinedFields fields;
    SqlNode condition;
    boolean filter;

    Table(Relationship edge, String parent, String alias) {
      this.edge = edge;
      this.parent = parent;
      this.alias = alias;
    }

    void includeColumns(SqlNode expression) {
      for (List<String> name : BoundExpression.columns(expression)) {
        if (edge.to().equals(name.get(0))) {
          columns.add(name.get(1));
        }
      }
    }

    SqlNode qualify(SqlNode value) {
      return alias.equals(edge.to())
          ? value
          : mapIdentifiers(
              value,
              ref ->
                  ref.names.size() == 2 && edge.to().equals(ref.names.get(0))
                      ? identifier(alias, ref.names.get(1))
                      : ref);
    }

    SqlNode fieldValue(SqlNode expression) {
      SqlNode value = qualify(expression);
      return fields == null ? value : fields.value(value);
    }
  }
}
