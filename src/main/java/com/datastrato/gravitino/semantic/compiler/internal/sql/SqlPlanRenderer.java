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
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import javax.annotation.Nullable;
import org.apache.calcite.sql.JoinConditionType;
import org.apache.calcite.sql.JoinType;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlJoin;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlNumericLiteral;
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
  private final Function<String, SqlNode> sources;
  private final Function<Branch, SqlNode> filteredSources;

  /**
   * @param dialect target dialect supplying sort keyss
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
    this(
        dialect,
        dataset ->
            sources.containsKey(dataset)
                ? dialect.parseSource(sources.get(dataset))
                : identifier(dataset));
  }

  /**
   * @param dialect target SQL dialect
   * @param sources bound source trees by dataset name
   */
  public SqlPlanRenderer(Dialect dialect, Function<String, SqlNode> sources) {
    this(dialect, sources, branch -> null);
  }

  /**
   * @param dialect target SQL dialect
   * @param sources bound source trees by dataset name
   * @param filteredSources optional home source with the branch filter already applied
   */
  public SqlPlanRenderer(
      Dialect dialect,
      Function<String, SqlNode> sources,
      Function<Branch, SqlNode> filteredSources) {
    this.dialect = dialect;
    this.sources = sources;
    this.filteredSources = filteredSources;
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
    Map<String, String> reused = repeatedMetricOutputs(plan);
    SqlNodeList selectList = new SqlNodeList(POS);
    List<SqlNode> values = new ArrayList<>();
    for (String output : plan.getOutputs()) {
      String label = plan.outputNames().label(output);
      BoundExpression expression = metricExpression(plan, output);
      if (expression == null) {
        expression = windowExpression(plan, output);
      }
      SqlNode value =
          expression == null ? identifier(dimensionSource, output) : expression.getPhysical();
      if (reused.isEmpty()) {
        selectList.add(expression == null && output.equals(label) ? value : aliased(value, label));
      } else {
        if (!reused.containsKey(output)) {
          values.add(aliased(value, output));
        }
        selectList.add(aliased(identifier("_result", reused.getOrDefault(output, output)), label));
      }
    }
    if (!reused.isEmpty()) {
      combined = BoundRelation.of(combined).select(values, null, null, false).as("_result").sql();
    }
    SqlNodeList orderBy = new SqlNodeList(POS);
    for (SortKey key : plan.getSorts()) {
      boolean descending =
          key.getDirection() != null && key.getDirection().equalsIgnoreCase("DESC");
      Boolean nullsFirst = key.getNulls() == null ? null : key.getNulls().equalsIgnoreCase("FIRST");
      String output = key.getOutput();
      SqlNode sort =
          plan.outputNames().requiresOrdinal(output)
              ? SqlLiteral.createExactNumeric(
                  Integer.toString(plan.getOutputs().indexOf(output) + 1), POS)
              : identifier(plan.outputNames().label(output));
      DialectRewrites.sort(dialect, orderBy, sort, descending, nullsFirst);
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

  // A second output alias for the same metric reads the first evaluation of a volatile formula.
  private static Map<String, String> repeatedMetricOutputs(SemanticPlan plan) {
    Map<BoundExpression, String> first = new IdentityHashMap<>();
    Map<String, String> reused = new LinkedHashMap<>();
    for (MetricValue metric : plan.getMetrics()) {
      BoundExpression value = metric.getExpression();
      String previous = first.putIfAbsent(value, metric.getOutput());
      if (previous != null && !BoundExpression.deterministic(value.getPhysical())) {
        reused.put(metric.getOutput(), previous);
      }
    }
    return reused;
  }

  private static boolean needsEmptyValue(SqlNode aggregate) {
    switch (simpleFunctionName(aggregate)) {
      case "SUM":
      case "MIN":
      case "MAX":
      case "AVG":
      case "COUNT":
        return false;
      default:
        return true;
    }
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
    List<String> homes = new ArrayList<>();
    for (Branch branch : branches) {
      homes.add(branch.getHomeDataset());
      for (Component component : branch.getComponents()) {
        occupied.add(component.getName());
      }
    }
    String branchId = availableAlias("branch_id", occupied);
    List<SqlNode> dimensions = new ArrayList<>();
    for (String key : keys) {
      dimensions.add(identifier("branch_rows", key));
    }
    String groups = availableAlias("branch_groups", homes);
    List<SqlNode> columns = new ArrayList<>(dimensions);
    List<SqlNode> outputs = new ArrayList<>();
    for (String key : keys) {
      outputs.add(identifier(groups, key));
    }
    List<BoundRelation> emptyBranches = new ArrayList<>();
    for (int i = 0; i < branches.size(); i++) {
      Branch branch = branches.get(i);
      String marker = availableAlias("_present_" + i, occupied);
      String emptyAlias = "empty_" + i;
      List<SqlNode> emptyValues = new ArrayList<>();
      boolean lateralEmpty =
          branch.getComponents().stream()
              .anyMatch(
                  component ->
                      needsEmptyValue(component.getAggregate().getPhysical())
                          && !dialect.canComputeEmptyAggregateEagerly(
                              component.getAggregate().getPhysical()));
      if (lateralEmpty && !dialect.supportsNative(Dialect.SqlFeature.LATERAL_SUBQUERY)) {
        throw new DialectException(
            "E_SQL_GENERATION",
            dialect.name() + " cannot safely evaluate the empty aggregate without LATERAL",
            "sql",
            null);
      }
      SqlNode belongs =
          SqlStdOperatorTable.EQUALS.createCall(
              POS,
              identifier("branch_rows", branchId),
              SqlLiteral.createExactNumeric(Integer.toString(i), POS));
      SqlNode present = SqlStdOperatorTable.MAX.createCall(POS, belongs);
      for (Component component : branch.getComponents()) {
        String name = component.getName();
        SqlNode aggregate = component.getAggregate().getPhysical();
        SqlNode value =
            SqlStdOperatorTable.ANY_VALUE.createCall(POS, identifier("branch_rows", name));
        SqlNode output = identifier(groups, name);
        switch (simpleFunctionName(aggregate)) {
          case "SUM":
          case "MIN":
          case "MAX":
          case "AVG":
            break; // The NULL from the other branches is the empty-input result.
          case "COUNT":
            value = conditional(present, value, SqlLiteral.createExactNumeric("0", POS));
            break;
          default:
            // Keep the scalar part (e.g. 100 / COUNT(*)) under the conditional. An
            // uncorrelated subquery in its ELSE branch can still be evaluated eagerly.
            if (lateralEmpty) {
              emptyValues.add(
                  aliased(conditional(identifier(groups, marker), output, aggregate), name));
              output = identifier(emptyAlias, name);
            } else {
              emptyValues.add(aliased(aggregate, name));
              output =
                  aliased(
                      conditional(identifier(groups, marker), output, identifier(emptyAlias, name)),
                      name);
            }
        }
        columns.add(aliased(value, name));
        outputs.add(output);
      }
      if (!emptyValues.isEmpty()) {
        columns.add(aliased(present, marker));
        SqlNode empty =
            source(branch.getHomeDataset())
                .select(
                    emptyValues,
                    SqlLiteral.createBoolean(false, POS),
                    lateralEmpty ? Collections.emptyList() : null,
                    false)
                .sql();
        emptyBranches.add((lateralEmpty ? lateral(empty) : BoundRelation.of(empty)).as(emptyAlias));
      }
    }
    BoundRelation grouped =
        branchRows(branches, keys, branchId).select(columns, null, dimensions, false);
    if (emptyBranches.isEmpty()) {
      return grouped.as(KEYS_QUERY).sql();
    }
    grouped = grouped.as(groups);
    for (BoundRelation empty : emptyBranches) {
      grouped = grouped.join(empty, JoinType.CROSS, null);
    }
    return grouped.select(outputs, null, null, false).as(KEYS_QUERY).sql();
  }

  private BoundRelation branchRows(List<Branch> branches, List<String> keys, String branchId) {
    BoundRelation rows = null;
    for (int i = 0; i < branches.size(); i++) {
      Branch branch = branches.get(i);
      String alias = branchAlias(branch);
      List<SqlNode> columns = new ArrayList<>();
      for (String key : keys) {
        columns.add(identifier(alias, key));
      }
      for (int j = 0; j < branches.size(); j++) {
        for (Component component : branches.get(j).getComponents()) {
          String name = component.getName();
          columns.add(aliased(i == j ? identifier(alias, name) : SqlLiteral.createNull(POS), name));
        }
      }
      columns.add(aliased(SqlLiteral.createExactNumeric(Integer.toString(i), POS), branchId));
      BoundRelation projected =
          BoundRelation.of(branchSelect(branch)).as(alias).select(columns, null, null, false);
      rows = rows == null ? projected : rows.unionAll(projected);
    }
    return rows.as("branch_rows");
  }

  private static SqlNode conditional(SqlNode test, SqlNode whenTrue, SqlNode whenFalse) {
    return SqlCase.createSwitched(
        POS, null, SqlNodeList.of(test), SqlNodeList.of(whenTrue), whenFalse);
  }

  private static BoundRelation lateral(SqlNode query) {
    return BoundRelation.of(SqlStdOperatorTable.LATERAL.createCall(POS, query));
  }

  private SqlNode branchSelect(Branch branch) {
    String home = branch.getHomeDataset();
    SqlNode filtered = filteredSources.apply(branch);
    BoundRelation rows = filtered == null ? source(home) : BoundRelation.of(filtered).as(home);
    SqlNode filter =
        filtered != null || branch.getFilter() == null ? null : branch.getFilter().getPhysical();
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
    } else if (!branch.deduplicatesSourceRows()) {
      rows = joinSteps(rows, branch.getJoins());
      for (DimensionValue dimension : branch.getDimensions()) {
        SqlNode expression = dimension.getExpression().getPhysical();
        columns.add(aliased(expression, dimension.getOutput()));
        // Trino interprets an integer literal in GROUP BY as an output position.
        grouping.add(
            branch.requiresOriginalRows() || expression instanceof SqlNumericLiteral
                ? SqlLiteral.createExactNumeric(Integer.toString(columns.size()), POS)
                : expression);
      }
    } else {
      return aggregateJoinedRows(branch, rows, filter);
    }
    return aggregate(branch, rows, columns, grouping, filter);
  }

  private BoundRelation joinSteps(BoundRelation rows, List<JoinStep> joins) {
    for (JoinStep step : joins) {
      rows =
          rows.join(
              source(step),
              "INNER".equals(step.getJoinType()) ? JoinType.INNER : JoinType.LEFT,
              step.getCondition().getPhysical());
    }
    return rows;
  }

  private SqlNode aggregateJoinedRows(Branch branch, BoundRelation rows, @Nullable SqlNode filter) {
    String home = branch.getHomeDataset();
    Set<String> homeFields = new LinkedHashSet<>();
    for (JoinStep join : branch.getJoins()) {
      homeColumns(join.getCondition().getPhysical(), home, homeFields);
    }
    for (DimensionValue dimension : branch.getDimensions()) {
      homeColumns(dimension.getExpression().getPhysical(), home, homeFields);
    }
    // Keep a deterministic home-only predicate on the single fact scan.
    SqlNode inputFilter =
        !branch.requiresOriginalRows() && branch.getJoinedFilter() == null ? filter : null;
    if (filter != null && inputFilter == null) {
      homeColumns(filter, home, homeFields);
    }
    Set<String> measureInputs = new LinkedHashSet<>();
    for (Component component : branch.getComponents()) {
      homeColumns(component.getAggregate().getPhysical(), home, measureInputs);
    }
    for (String field : measureInputs) {
      addPhysicalColumn(homeFields, field);
    }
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
    rows = joinSteps(rows.select(numbered, inputFilter, null, false).as(home), branch.getJoins());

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
    rows = rows.select(matched, inputFilter == null ? filter : null, null, false).as(home);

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
    if (call.getKind() == SqlKind.FILTER) {
      // Filtering an empty input leaves it empty; use the aggregate's own empty value.
      return simpleFunctionName(call.operand(0));
    }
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
    BoundRelation lookup = source(first);
    for (int i = 1; i < steps.size(); i++) {
      JoinStep next = steps.get(i);
      lookup = lookup.join(source(next), JoinType.LEFT, next.getCondition().getPhysical());
    }
    List<SqlNode> projected = new ArrayList<>();
    // DISTINCT must use the equality's common type. For example, adjacent BIGINT keys can
    // compare equal to the same DOUBLE fact key. The unreachable CASE arm supplies that
    // type without executing a second fact scan or grouping individual facts.
    SqlNode condition =
        first
            .getCondition()
            .getPhysical()
            .accept(
                new SqlShuttle() {
                  private int nextKey;

                  @Override
                  public SqlNode visit(SqlCall call) {
                    if (call.getKind() != SqlKind.EQUALS) {
                      return super.visit(call);
                    }
                    SqlIdentifier left = call.operand(0);
                    SqlIdentifier right = call.operand(1);
                    boolean targetOnRight = target.equals(right.names.get(0));
                    SqlIdentifier factKey = targetOnRight ? left : right;
                    SqlIdentifier dimensionKey = targetOnRight ? right : left;
                    String key;
                    do {
                      key = "_lookup_key_" + nextKey++;
                    } while (branch.getGroupBy().stream().anyMatch(key::equalsIgnoreCase));
                    projected.add(
                        aliased(
                            conditional(SqlLiteral.createBoolean(true, POS), dimensionKey, factKey),
                            key));
                    return SqlStdOperatorTable.EQUALS.createCall(
                        POS, factKey, identifier(keyRelationAlias, key));
                  }
                });
    for (DimensionValue dim : plan.getDimensions()) {
      SqlIdentifier value = (SqlIdentifier) dim.getExpression().getPhysical();
      projected.add(aliased(value, dim.getOutput()));
      outerFields.put(value.names, identifier(keyRelationAlias, dim.getOutput()));
    }
    projected.addAll(predicateColumns);
    return home.join(
        lateral(lookup.select(projected, null, null, true).sql()).as(keyRelationAlias),
        "INNER".equals(first.getJoinType()) ? JoinType.INNER : JoinType.LEFT,
        condition);
  }

  private static SqlNode lookupPredicate(
      SqlNode predicate, String alias, List<String> outputs, List<SqlNode> projection) {
    String flag = availableAlias("_lookup_filter", outputs);
    String marker = availableAlias("_lookup_matched", outputs);
    projection.add(aliased(predicate, flag));
    projection.add(aliased(SqlLiteral.createBoolean(true, POS), marker));

    // Only simple null tests and scalar comparisons reach this lookup. A missing row supplies
    // NULL for each input without requiring its physical type to support DISTINCT.
    SqlNode unmatched = mapIdentifiers(predicate, field -> SqlLiteral.createNull(POS));
    return SqlCase.createSwitched(
        POS,
        null,
        SqlNodeList.of(SqlStdOperatorTable.IS_NULL.createCall(POS, identifier(alias, marker))),
        SqlNodeList.of(unmatched),
        identifier(alias, flag));
  }

  private BoundRelation source(String dataset) {
    return BoundRelation.of(sources.apply(dataset)).as(dataset);
  }

  private BoundRelation source(JoinStep step) {
    BoundRelation rows = BoundRelation.of(sources.apply(step.getToDataset())).as(step.getAlias());
    return step.getSourceProjection().isEmpty()
        ? rows
        : rows.select(step.getSourceProjection(), null, null, false).as(step.getAlias());
  }

  private static void addPhysicalColumn(Set<String> columns, String field) {
    if (columns.stream().noneMatch(field::equalsIgnoreCase)) {
      columns.add(field);
    }
  }

  private static void homeColumns(SqlNode expression, String home, Set<String> result) {
    for (List<String> field : BoundExpression.columns(expression)) {
      if (home.equals(field.get(0))) {
        addPhysicalColumn(result, field.get(1));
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
