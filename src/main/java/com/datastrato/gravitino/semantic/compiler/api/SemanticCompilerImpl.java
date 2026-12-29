/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.datastrato.gravitino.semantic.compiler.internal.CompilerFailure;
import com.datastrato.gravitino.semantic.compiler.internal.binding.ExpressionBinder;
import com.datastrato.gravitino.semantic.compiler.internal.binding.MemberReference;
import com.datastrato.gravitino.semantic.compiler.internal.binding.ModelIndex;
import com.datastrato.gravitino.semantic.compiler.internal.ir.DimensionLookup;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan;
import com.datastrato.gravitino.semantic.compiler.internal.planning.DimensionDiscovery;
import com.datastrato.gravitino.semantic.compiler.internal.planning.PathFinder;
import com.datastrato.gravitino.semantic.compiler.internal.planning.Planner;
import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectRegistry;
import com.datastrato.gravitino.semantic.compiler.internal.sql.SqlPlanRenderer;
import com.datastrato.gravitino.semantic.compiler.internal.sql.postgres.PostgresDialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks.StarRocksDialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.TrinoDialect;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlNode;

/** Entry point wiring validation, binding, planning, and SQL generation. */
final class SemanticCompilerImpl implements SemanticQueryCompiler {
  private final DialectRegistry dialects;
  private final int pathBudget;

  /** Creates the compiler for the release's production dialects. */
  public SemanticCompilerImpl() {
    this(PathFinder.DEFAULT_BUDGET);
  }

  SemanticCompilerImpl(int pathBudget) {
    this(pathBudget, TrinoDialect.INSTANCE, StarRocksDialect.INSTANCE, PostgresDialect.INSTANCE);
  }

  SemanticCompilerImpl(int pathBudget, Dialect... targets) {
    if (pathBudget < 0) {
      throw new IllegalArgumentException("Path search limit must be nonnegative");
    }
    this.dialects = new DialectRegistry(targets);
    this.pathBudget = pathBudget;
  }

  @Override
  public Result<CompiledQuery> compile(OssieModel model, SemanticQuery query, String dialect) {
    try {
      Dialect target = dialects.require(dialect, "dialect");
      ModelIndex index = model.index();
      ExpressionBinder binder = new ExpressionBinder(index, target);
      SemanticPlan plan = plan(index, query, binder);
      binder.validateSqlGuards(plan);
      SqlNode sql =
          new SqlPlanRenderer(target, binder::projectedSource, binder::filteredSource).render(plan);
      List<OutputColumn> columns = new ArrayList<>();
      for (SemanticQuery.Dimension dimension : query.getDimensions()) {
        String reference = dimension.getField();
        OssieModel.Member field =
            reference == null ? null : new MemberReference(reference).field(index);
        columns.add(
            new OutputColumn(
                plan.outputNames().label(plan.getOutputs().get(columns.size())),
                reference,
                field == null ? null : field.datatype()));
      }
      for (SemanticQuery.Metric metric : query.getMetrics()) {
        columns.add(
            new OutputColumn(
                plan.outputNames().label(plan.getOutputs().get(columns.size())),
                metric.getMetric(),
                new MemberReference(metric.getMetric()).metric(index).datatype()));
      }
      return Result.success(
          new CompiledQuery(target.renderQuery(sql) + "\n", columns),
          new CompilationMetadata(model.version()));
    } catch (CompilerFailure failure) {
      return Result.failure(failure.diagnostic(), new CompilationMetadata(model.version()));
    } catch (DialectException failure) {
      return Result.failure(
          new Diagnostic(
              failure.getCode(), failure.getMessage(), failure.getLocation(), failure.getMember()),
          new CompilationMetadata(model.version()));
    }
  }

  @Override
  public Result<Explanation> explain(OssieModel model, SemanticQuery query, String dialect) {
    CompilationMetadata metadata = new CompilationMetadata(model.version());
    try {
      Dialect target = dialects.require(dialect, "dialect");
      ModelIndex index = model.index();
      SemanticPlan plan = plan(index, query, new ExpressionBinder(index, target));
      return Result.success(
          new Explanation(model.name(), explain(plan, index, query, target)), metadata);
    } catch (CompilerFailure failure) {
      return Result.failure(failure.diagnostic(), metadata);
    } catch (DialectException failure) {
      return Result.failure(
          new Diagnostic(
              failure.getCode(), failure.getMessage(), failure.getLocation(), failure.getMember()),
          metadata);
    }
  }

  @Override
  public Result<List<DimensionCandidate>> listDimensions(
      OssieModel model, List<String> metrics, String dialect) {
    CompilationMetadata metadata = new CompilationMetadata(model.version());
    try {
      Dialect target = dialects.require(dialect, "dialect");
      ModelIndex index = model.index();
      ExpressionBinder binder = new ExpressionBinder(index, target);
      return Result.success(
          new DimensionDiscovery(index, binder, new PathFinder(index, pathBudget))
              .discover(metrics),
          metadata);
    } catch (CompilerFailure failure) {
      return Result.failure(failure.diagnostic(), metadata);
    }
  }

  @Override
  public List<String> listDialects() {
    return dialects.names();
  }

  private SemanticPlan plan(ModelIndex index, SemanticQuery query, ExpressionBinder binder) {
    return new Planner(index, binder, new PathFinder(index, pathBudget)).plan(query);
  }

  static ExplainNode explain(
      SemanticPlan plan, ModelIndex index, SemanticQuery query, Dialect dialect) {
    Map<String, String> dimensionNames = new LinkedHashMap<>();
    for (int i = 0; i < query.getDimensions().size(); i++) {
      SemanticQuery.Dimension dimension = query.getDimensions().get(i);
      dimensionNames.put(
          plan.getOutputs().get(i),
          dimension.getField() == null ? dimension.getExpression() : dimension.getField());
    }
    List<ExplainNode> branchNodes = new ArrayList<>();
    for (SemanticPlan.Branch branch : plan.getBranches()) {
      ExplainNode node = new ExplainNode.Dataset(branch.getHomeDataset());
      for (SemanticPlan.JoinStep step : branch.getJoins()) {
        node =
            new ExplainNode.Join(
                step.getRelationship(),
                step.getJoinType(),
                step.getToDataset(),
                step.getPath(),
                plan.outputNames().labels(step.getDimensions()),
                step.isFilter(),
                node);
      }
      for (DimensionLookup lookup : branch.getLookups()) {
        SemanticPlan.JoinStep root = lookup.getSteps().get(0);
        OssieModel.Relationship relationship = index.relationship(root.getRelationship());
        List<String> keys = new ArrayList<>();
        for (String key : relationship.toColumns()) {
          keys.add(relationship.to() + "." + key);
        }
        List<String> fields = new ArrayList<>();
        for (SemanticPlan.DimensionValue dim : lookup.getDimensions()) {
          fields.add(dimensionNames.get(dim.getOutput()));
        }
        node = new ExplainNode.DimensionLookup(root.getRelationship(), keys, fields, node);
      }
      if (branch.getFilter() != null) {
        node = new ExplainNode.Filter(branch.getFilter().modelText(dialect), node);
      }
      if (branch.deduplicatesSourceRows()) {
        SemanticPlan.KeyRelation keys = branch.getKeyRelation();
        node =
            new ExplainNode.RowDeduplication(
                keys == null ? Collections.emptyList() : keys.getFields(), node);
      }
      List<String> componentNames = new ArrayList<>();
      for (SemanticPlan.Component component : branch.getComponents()) {
        componentNames.add(component.getName());
      }
      node =
          new ExplainNode.Aggregate(
              componentNames, plan.outputNames().labels(branch.getGroupBy()), node);
      branchNodes.add(new ExplainNode.Branch(branch.getHomeDataset(), node));
    }
    ExplainNode node =
        branchNodes.size() == 1
            ? branchNodes.get(0)
            : new ExplainNode.Combine(
                plan.outputNames().labels(plan.getCombineKeys()), branchNodes);
    for (SemanticPlan.MetricValue metric : plan.getMetrics()) {
      node =
          new ExplainNode.Metric(
              metric.getMetric(), metric.getExpression().modelText(dialect), node);
    }
    for (SemanticPlan.WindowStep window : plan.getWindows()) {
      SqlCall over = (SqlCall) window.getWindow().getSemantic();
      node =
          new ExplainNode.Window(
              window.getMetric(), "OVER " + dialect.render(over.operand(1)), node);
    }
    if (!plan.getSorts().isEmpty()) {
      List<SemanticQuery.SortKey> sorts = new ArrayList<>();
      for (SemanticQuery.SortKey key : plan.getSorts()) {
        sorts.add(
            new SemanticQuery.SortKey(
                plan.outputNames().label(key.getOutput()), key.getDirection(), key.getNulls()));
      }
      node = new ExplainNode.Sort(sorts, node);
    }
    if (plan.getLimit() != null || plan.getOffset() != null) {
      node =
          new ExplainNode.Limit(
              plan.getLimit(), plan.getOffset() == null ? 0 : plan.getOffset(), node);
    }
    return new ExplainNode.Output(plan.outputNames().labels(plan.getOutputs()), node);
  }
}
