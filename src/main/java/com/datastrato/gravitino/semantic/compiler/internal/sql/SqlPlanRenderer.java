/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions.mapIdentifiers;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.identifier;

import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.SortKey;
import com.datastrato.gravitino.semantic.compiler.internal.binding.BoundExpression;
import com.datastrato.gravitino.semantic.compiler.internal.ir.BoundRelation;
import com.datastrato.gravitino.semantic.compiler.internal.ir.DimensionLookup;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.Branch;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.Component;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.DimensionValue;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.JoinStep;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.MetricValue;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.WindowStep;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.calcite.sql.JoinConditionType;
import org.apache.calcite.sql.JoinType;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlJoin;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.SqlWindow;
import org.apache.calcite.sql.fun.SqlCase;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.SqlShuttle;

/**
 * Assembles a {@link SemanticPlan} into a Calcite query tree that any {@link Dialect} can render.
 *
 * <p>Each branch counts a home row once in every group it matches after filtering. Grouped branches
 * combine through UNION ALL with one row per dimension tuple. Physical expressions qualify columns
 * by dataset name, dimension columns by their output names, and component values by branch alias
 * and component name.
 */
public final class SqlPlanRenderer {
  private static final String KEYS_QUERY = "keys";
  private static final String KEY_RELATION_ALIAS = "kr";

  private final Dialect dialect;
  private final Map<String, String> sources;

  /**
   * @param dialect target dialect supplying NULL-safe equality and sort keys
   */
  public SqlPlanRenderer(Dialect dialect) {
    this(dialect, Collections.emptyMap());
  }

  /**
   * Uses the bound named and inline sources of the current model.
   *
   * @param dialect target SQL dialect
   * @param sources declared source text indexed by dataset name
   */
  public SqlPlanRenderer(Dialect dialect, Map<String, String> sources) {
    this.dialect = dialect;
    this.sources = sources;
  }

  /**
   * Builds the query tree for a plan.
   *
   * @param plan lowering plan in model terms
   * @return query AST ready for dialect rendering
   */
  public SqlNode render(SemanticPlan plan) {
    SqlNode combined = plan.getBranches().isEmpty() ? null : combine(plan);
    String dimensionSource =
        plan.getBranches().size() == 1 ? branchAlias(plan.getBranches().get(0)) : KEYS_QUERY;
    SqlNodeList selectList = new SqlNodeList(POS);
    for (String output : plan.getOutputs()) {
      BoundExpression metric = metricExpression(plan, output);
      BoundExpression window = windowExpression(plan, output);
      if (metric != null) {
        selectList.add(
            SqlStdOperatorTable.AS.createCall(POS, metric.getPhysical(), identifier(output)));
      } else if (window != null) {
        selectList.add(
            SqlStdOperatorTable.AS.createCall(POS, window.getPhysical(), identifier(output)));
      } else {
        selectList.add(identifier(dimensionSource, output));
      }
    }
    SqlNodeList orderBy = new SqlNodeList(POS);
    for (SortKey key : plan.getSorts()) {
      boolean descending =
          key.getDirection() != null && key.getDirection().equalsIgnoreCase("DESC");
      Boolean nullsFirst = key.getNulls() == null ? null : key.getNulls().equalsIgnoreCase("FIRST");
      DialectRewrites.sort(dialect, orderBy, identifier(key.getOutput()), descending, nullsFirst);
    }
    return DialectRewrites.aggregates(
        dialect,
        new SqlSelect(
            POS,
            SqlNodeList.EMPTY,
            selectList,
            combined,
            null,
            null,
            null,
            SqlNodeList.EMPTY,
            null,
            orderBy,
            plan.getOffset() == null || plan.getOffset() == 0
                ? null
                : SqlLiteral.createExactNumeric(plan.getOffset().toString(), POS),
            plan.getLimit() == null
                ? null
                : SqlLiteral.createExactNumeric(plan.getLimit().toString(), POS),
            null));
  }

  private SqlNode combine(SemanticPlan plan) {
    List<Branch> branches = plan.getBranches();
    List<String> keys = plan.getCombineKeys();
    if (branches.size() == 1) {
      return aliased(branchSelect(branches.get(0)), branchAlias(branches.get(0)));
    }
    SqlNode from;
    if (keys.isEmpty()) {
      from = aliased(branchSelect(branches.get(0)), branchAlias(branches.get(0)));
      for (int i = 1; i < branches.size(); i++) {
        from =
            new SqlJoin(
                POS,
                from,
                SqlLiteral.createBoolean(false, POS),
                JoinType.CROSS.symbol(POS),
                aliased(branchSelect(branches.get(i)), branchAlias(branches.get(i))),
                JoinConditionType.NONE.symbol(POS),
                null);
      }
      return from;
    }
    List<String> occupied = new ArrayList<>(keys);
    for (Branch branch : branches) {
      for (Component component : branch.getComponents()) {
        occupied.add(component.getName());
      }
    }
    String branchId = availableAlias("branch_id", occupied);
    BoundRelation rows = null;
    List<SqlNode> dimensions = new ArrayList<>();
    for (String key : keys) {
      dimensions.add(identifier("branch_rows", key));
    }
    for (int i = 0; i < branches.size(); i++) {
      Branch branch = branches.get(i);
      List<SqlNode> columns = new ArrayList<>();
      for (String key : keys) {
        columns.add(identifier(branchAlias(branch), key));
      }
      for (int j = 0; j < branches.size(); j++) {
        for (Component component : branches.get(j).getComponents()) {
          columns.add(
              aliased(
                  i == j
                      ? identifier(branchAlias(branch), component.getName())
                      : SqlLiteral.createNull(POS),
                  component.getName()));
        }
      }
      columns.add(aliased(SqlLiteral.createExactNumeric(Integer.toString(i), POS), branchId));
      BoundRelation projected =
          BoundRelation.of(branchSelect(branch))
              .as(branchAlias(branch))
              .select(columns, null, null, false);
      rows = rows == null ? projected : rows.unionAll(projected);
    }
    BoundRelation combined = rows.as("branch_rows");
    List<SqlNode> columns = new ArrayList<>(dimensions);
    for (int i = 0; i < branches.size(); i++) {
      Branch branch = branches.get(i);
      List<SqlNode> emptyValues = new ArrayList<>();
      String alias = "empty_" + i;
      SqlNode belongs =
          SqlStdOperatorTable.EQUALS.createCall(
              POS,
              identifier("branch_rows", branchId),
              SqlLiteral.createExactNumeric(Integer.toString(i), POS));
      SqlNode present = SqlStdOperatorTable.MAX.createCall(POS, belongs);
      for (Component component : branch.getComponents()) {
        String name = component.getName();
        SqlNode aggregate = component.getAggregate().getPhysical();
        SqlNode existing =
            SqlStdOperatorTable.ANY_VALUE.createCall(POS, identifier("branch_rows", name));
        // A single SUM/MIN/MAX/AVG over no input is NULL. COUNT is zero. For a
        // composite expression or a native aggregate, let the target engine evaluate it.
        SqlNode empty;
        String function = simpleFunctionName(aggregate);
        if ("SUM".equals(function)
            || "MIN".equals(function)
            || "MAX".equals(function)
            || "AVG".equals(function)) {
          columns.add(aliased(existing, name));
          continue;
        } else if ("COUNT".equals(function)) {
          empty = SqlLiteral.createExactNumeric("0", POS);
        } else {
          emptyValues.add(aliased(aggregate, name));
          empty = SqlStdOperatorTable.ANY_VALUE.createCall(POS, identifier(alias, name));
        }
        SqlNode value =
            SqlCase.createSwitched(
                POS, null, SqlNodeList.of(present), SqlNodeList.of(existing), empty);
        columns.add(aliased(value, name));
      }
      if (!emptyValues.isEmpty()) {
        BoundRelation empty =
            source(branch.getHomeDataset())
                .select(emptyValues, SqlLiteral.createBoolean(false, POS), null, false);
        combined = combined.join(empty.as(alias), JoinType.CROSS, null);
      }
    }
    return combined.select(columns, null, dimensions, false).as(KEYS_QUERY).sql();
  }

  private SqlNode branchSelect(Branch branch) {
    String home = branch.getHomeDataset();
    BoundRelation rows = source(home);
    String keyRelationAlias = availableAlias(KEY_RELATION_ALIAS, Collections.singletonList(home));
    SqlNode filter = branch.getFilter() == null ? null : branch.getFilter().getPhysical();
    List<SqlNode> columns = new ArrayList<>();
    List<SqlNode> grouping = new ArrayList<>();
    List<DimensionLookup> lookups = branch.getLookups();
    if (!lookups.isEmpty()) {
      Map<List<String>, SqlIdentifier> outerFields = new LinkedHashMap<>();
      List<String> aliases = new ArrayList<>(Collections.singletonList(home));
      SqlNode lookupFilter = null;
      for (DimensionLookup lookup : lookups) {
        String alias = availableAlias(KEY_RELATION_ALIAS, aliases);
        aliases.add(alias);
        List<SqlNode> predicateColumns = new ArrayList<>();
        if (lookup.evaluatesFilter()) {
          lookupFilter = lookupPredicate(filter, alias, branch.getGroupBy(), predicateColumns);
        }
        rows = dimensionLookup(branch, lookup, rows, alias, outerFields, predicateColumns);
      }
      for (DimensionValue dimension : branch.getDimensions()) {
        SqlIdentifier field = (SqlIdentifier) dimension.getExpression().getPhysical();
        SqlIdentifier projected = outerFields.get(field.names);
        SqlNode outer =
            projected == null ? field : identifier(projected.names.get(0), dimension.getOutput());
        columns.add(aliased(outer, dimension.getOutput()));
        grouping.add(outer);
      }
      if (lookupFilter != null) {
        filter = lookupFilter;
      } else if (filter != null && !outerFields.isEmpty()) {
        filter = mapIdentifiers(filter, field -> outerFields.getOrDefault(field.names, field));
      }
    } else if (branch.getJoins().isEmpty()
        || (branch.isAnchor() && branch.requiresOriginalRows())) {
      rows = joinSteps(rows, branch.getJoins());
      for (DimensionValue dimension : branch.getDimensions()) {
        SqlNode expression = dimension.getExpression().getPhysical();
        columns.add(aliased(expression, dimension.getOutput()));
        // Group by the projected value when repeating a dimension could evaluate it again.
        grouping.add(
            branch.requiresOriginalRows()
                ? SqlLiteral.createExactNumeric(Integer.toString(columns.size()), POS)
                : expression);
      }
    } else {
      boolean joinedFilter = branch.getJoinedFilter() != null;
      Set<String> keyColumns = new LinkedHashSet<>();
      for (JoinStep join : branch.getJoins()) {
        homeColumns(join.getCondition().getPhysical(), home, keyColumns);
      }
      for (DimensionValue dimension : branch.getDimensions()) {
        homeColumns(dimension.getExpression().getPhysical(), home, keyColumns);
      }
      if (branch.requiresOriginalRows()) {
        return aggregateJoinedRows(branch, rows, keyColumns, filter);
      }
      if (joinedFilter) {
        homeColumns(filter, home, keyColumns);
      }
      List<SqlNode> keyProjection = new ArrayList<>();
      for (String key : keyColumns) {
        keyProjection.add(identifier(home, key));
      }
      // Even a constant relationship predicate needs one candidate key when the home has rows.
      if (keyProjection.isEmpty()) {
        keyProjection.add(aliased(SqlLiteral.createExactNumeric("1", POS), "constant_key"));
      }
      SqlNode keyFilter =
          !joinedFilter && filter != null && BoundExpression.deterministic(filter) ? filter : null;
      BoundRelation lookup = rows.select(keyProjection, keyFilter, null, true).as(home);
      lookup = joinSteps(lookup, branch.getJoins());
      List<SqlNode> keyAndDimensions = new ArrayList<>();
      SqlNode on = null;
      int id = 0;
      Set<String> nonNullKeys = branch.matchedHomeKeys();
      for (String key : keyColumns) {
        String keyAlias = availableAlias("_key_" + id++, branch.getGroupBy());
        keyAndDimensions.add(aliased(identifier(home, key), keyAlias));
        SqlNode left = identifier(home, key);
        SqlNode right = identifier(keyRelationAlias, keyAlias);
        SqlNode predicate =
            nonNullKeys.contains(key)
                ? SqlStdOperatorTable.EQUALS.createCall(POS, left, right)
                : DialectRewrites.nullableKeyEquality(dialect, left, right);
        on = on == null ? predicate : SqlStdOperatorTable.AND.createCall(POS, on, predicate);
      }
      for (DimensionValue dimension : branch.getDimensions()) {
        keyAndDimensions.add(
            aliased(dimension.getExpression().getPhysical(), dimension.getOutput()));
        SqlNode dimensionColumn = identifier(keyRelationAlias, dimension.getOutput());
        columns.add(dimensionColumn);
        grouping.add(dimensionColumn);
      }
      if (keyAndDimensions.isEmpty()) {
        keyAndDimensions.add(aliased(SqlLiteral.createExactNumeric("1", POS), "constant_key"));
      }
      BoundRelation keys =
          lookup
              .select(keyAndDimensions, joinedFilter ? filter : null, null, true)
              .as(keyRelationAlias);
      rows = rows.join(keys, on == null ? JoinType.CROSS : JoinType.INNER, on);
      if (joinedFilter) {
        filter = null;
      }
    }
    return aggregate(branch, rows, columns, grouping, filter);
  }

  private BoundRelation joinSteps(BoundRelation rows, List<JoinStep> joins) {
    for (JoinStep step : joins) {
      rows =
          rows.join(
              source(step.getToDataset(), step.getAlias()),
              "INNER".equals(step.getJoinType()) ? JoinType.INNER : JoinType.LEFT,
              step.getCondition().getPhysical());
    }
    return rows;
  }

  private SqlNode aggregateJoinedRows(
      Branch branch, BoundRelation rows, Set<String> homeFields, @Nullable SqlNode filter) {
    String home = branch.getHomeDataset();
    if (filter != null) {
      homeColumns(filter, home, homeFields);
    }
    Set<String> measureInputs = new LinkedHashSet<>();
    for (Component component : branch.getComponents()) {
      homeColumns(component.getAggregate().getPhysical(), home, measureInputs);
    }
    homeFields.addAll(measureInputs);
    List<SqlNode> numbered = new ArrayList<>();
    for (String field : homeFields) {
      numbered.add(identifier(home, field));
    }
    // Number the original facts once, before a join can duplicate even identical input rows.
    String rowId = availableAlias("_fact_row", homeFields);
    SqlWindow window =
        SqlWindow.create(
            null,
            null,
            SqlNodeList.EMPTY,
            SqlNodeList.EMPTY,
            SqlLiteral.createBoolean(false, POS),
            null,
            null,
            null,
            POS);
    numbered.add(
        aliased(
            SqlStdOperatorTable.OVER.createCall(
                POS, SqlStdOperatorTable.ROW_NUMBER.createCall(POS), window),
            rowId));
    rows = joinSteps(rows.select(numbered, null, null, false).as(home), branch.getJoins());

    List<SqlNode> matched = new ArrayList<>();
    matched.add(identifier(home, rowId));
    for (String field : measureInputs) {
      matched.add(identifier(home, field));
    }
    List<String> occupied = new ArrayList<>(measureInputs);
    occupied.add(rowId);
    List<SqlNode> columns = new ArrayList<>();
    List<SqlNode> grouping = new ArrayList<>();
    for (DimensionValue dimension : branch.getDimensions()) {
      SqlNode expression = dimension.getExpression().getPhysical();
      String name = availableAlias(dimension.getOutput(), occupied);
      occupied.add(name);
      matched.add(aliased(expression, name));
      SqlNode value = identifier(home, name);
      columns.add(aliased(value, dimension.getOutput()));
      grouping.add(value);
    }
    rows = rows.select(matched, filter, null, false).as(home);

    // Group the surviving matches by fact and projected dimension values. All matches of
    // a fact have the same measure inputs, even when their types cannot be grouped in SQL.
    List<SqlNode> factGroup = new ArrayList<>();
    factGroup.add(identifier(home, rowId));
    factGroup.addAll(grouping);
    List<SqlNode> perFact = new ArrayList<>(factGroup);
    for (String field : measureInputs) {
      perFact.add(
          aliased(SqlStdOperatorTable.ANY_VALUE.createCall(POS, identifier(home, field)), field));
    }
    rows = rows.select(perFact, null, factGroup, false).as(home);
    return aggregate(branch, rows, columns, grouping, null);
  }

  private static SqlNode aggregate(
      Branch branch,
      BoundRelation rows,
      List<SqlNode> columns,
      List<SqlNode> grouping,
      @Nullable SqlNode filter) {
    for (Component component : branch.getComponents()) {
      columns.add(aliased(component.getAggregate().getPhysical(), component.getName()));
    }
    return rows.select(
            columns,
            filter,
            branch.isAnchor() || grouping.isEmpty() ? null : grouping,
            branch.isAnchor())
        .sql();
  }

  private static String availableAlias(String preferred, Collection<String> occupied) {
    String name = preferred;
    while (occupied.stream().anyMatch(name::equalsIgnoreCase)) {
      name += "_";
    }
    return name;
  }

  private static String simpleFunctionName(SqlNode node) {
    if (!(node instanceof SqlCall)) {
      return "";
    }
    SqlCall call = (SqlCall) node;
    if (call.getOperator() instanceof SqlUnresolvedFunction) {
      SqlIdentifier name = ((SqlUnresolvedFunction) call.getOperator()).getNameAsId();
      if (!name.isSimple() || name.isComponentQuoted(0)) {
        return "";
      }
    }
    return call.getOperator().getName().toUpperCase(Locale.ROOT);
  }

  // Build the distinct lookup tuples on the dimension side so a fact needs one scan
  // and Trino has an equijoin even when multiple forward steps reach the grouping field.
  private BoundRelation dimensionLookup(
      Branch branch,
      DimensionLookup plan,
      BoundRelation home,
      String keyRelationAlias,
      Map<List<String>, SqlIdentifier> outerFields,
      List<SqlNode> predicateColumns) {
    List<JoinStep> steps = plan.getSteps();
    JoinStep first = steps.get(0);
    String target = first.getAlias();
    BoundRelation lookup = source(first.getToDataset(), target);
    for (int i = 1; i < steps.size(); i++) {
      JoinStep next = steps.get(i);
      lookup =
          lookup.join(
              source(next.getToDataset(), next.getAlias()),
              JoinType.LEFT,
              next.getCondition().getPhysical());
    }
    List<SqlNode> projected = new ArrayList<>();
    Map<String, String> aliases = new LinkedHashMap<>();
    Set<String> rightKeys = new LinkedHashSet<>();
    homeColumns(first.getCondition().getPhysical(), target, rightKeys);
    int nextKey = 0;
    for (String key : rightKeys) {
      String alias;
      do {
        alias = "_lookup_key_" + nextKey++;
      } while (branch.getGroupBy().stream().anyMatch(alias::equalsIgnoreCase));
      aliases.put(key, alias);
      projected.add(aliased(identifier(target, key), alias));
    }
    for (DimensionValue dim : plan.getDimensions()) {
      SqlIdentifier value = (SqlIdentifier) dim.getExpression().getPhysical();
      projected.add(aliased(value, dim.getOutput()));
      outerFields.put(value.names, identifier(keyRelationAlias, dim.getOutput()));
    }
    projected.addAll(predicateColumns);
    SqlNode condition =
        first
            .getCondition()
            .getPhysical()
            .accept(
                new SqlShuttle() {
                  @Override
                  public SqlNode visit(SqlIdentifier field) {
                    if (field.names.size() == 2 && target.equals(field.names.get(0))) {
                      return identifier(keyRelationAlias, aliases.get(field.names.get(1)));
                    }
                    return field;
                  }
                });
    return home.join(
        lookup.select(projected, null, null, true).as(keyRelationAlias),
        "INNER".equals(first.getJoinType()) ? JoinType.INNER : JoinType.LEFT,
        condition);
  }

  private static SqlNode lookupPredicate(
      SqlNode predicate, String alias, List<String> outputs, List<SqlNode> projection) {
    String flag = availableAlias("_lookup_filter", outputs);
    String marker = availableAlias("_lookup_matched", outputs);
    projection.add(aliased(predicate, flag));
    projection.add(aliased(SqlLiteral.createBoolean(true, POS), marker));

    // Preserve the source type for overloaded operations on a missing row. These columns are
    // always NULL and therefore add no distinct tuples, even when the source contains duplicates.
    Map<List<String>, SqlIdentifier> nullFields = new LinkedHashMap<>();
    SqlNode unmatched =
        mapIdentifiers(
            predicate,
            field ->
                nullFields.computeIfAbsent(
                    field.names,
                    key -> {
                      String name = availableAlias("_lookup_null_" + nullFields.size(), outputs);
                      SqlNode typedNull =
                          SqlCase.createSwitched(
                              POS,
                              null,
                              SqlNodeList.of(SqlLiteral.createBoolean(false, POS)),
                              SqlNodeList.of(field),
                              SqlLiteral.createNull(POS));
                      projection.add(aliased(typedNull, name));
                      return identifier(alias, name);
                    }));
    return SqlCase.createSwitched(
        POS,
        null,
        SqlNodeList.of(SqlStdOperatorTable.IS_NULL.createCall(POS, identifier(alias, marker))),
        SqlNodeList.of(unmatched),
        identifier(alias, flag));
  }

  private BoundRelation source(String dataset) {
    return source(dataset, dataset);
  }

  private BoundRelation source(String dataset, String alias) {
    SqlNode table =
        sources.containsKey(dataset)
            ? dialect.parseSource(sources.get(dataset))
            : identifier(dataset);
    return BoundRelation.of(table).as(alias);
  }

  private static void homeColumns(SqlNode expression, String home, Set<String> result) {
    for (List<String> field : BoundExpression.columns(expression)) {
      if (home.equals(field.get(0))) {
        result.add(field.get(1));
      }
    }
  }

  @Nullable
  private static BoundExpression metricExpression(SemanticPlan plan, String output) {
    for (MetricValue metric : plan.getMetrics()) {
      if (metric.getOutput().equals(output)) {
        return metric.getExpression();
      }
    }
    return null;
  }

  @Nullable
  private static BoundExpression windowExpression(SemanticPlan plan, String output) {
    for (WindowStep window : plan.getWindows()) {
      if (window.getOutput().equals(output)) {
        return window.getWindow();
      }
    }
    return null;
  }

  private static SqlNode aliased(SqlNode node, String alias) {
    return SqlStdOperatorTable.AS.createCall(POS, node, identifier(alias));
  }

  private static String branchAlias(Branch branch) {
    return "b_" + branch.getHomeDataset();
  }
}
