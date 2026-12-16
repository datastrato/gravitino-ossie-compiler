/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import static com.datastrato.gravitino.semantic.compiler.internal.TestModels.load;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.internal.binding.ExpressionBinder;
import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.TrinoDialect;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.util.SqlShuttle;
import org.junit.jupiter.api.Test;

class TestDialectCapabilities {
  private static String retail() throws Exception {
    try (var in =
        TestDialectCapabilities.class.getResourceAsStream("/golden/fixtures/retail/model.yaml")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static SemanticQuery multiFact() throws Exception {
    return SemanticQuery.fromJson(
        new ObjectMapper()
            .readTree(
                "{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\",\"returns.total_returns\"]}"));
  }

  @Test
  void rejectsCallerGuardsAroundComplexWholeFieldSamples() throws Exception {
    var model =
        load(
            retail()
                .replace("expression: amount", "expression: 'deployment_scalar(amount)'")
                .replace("SUM(amount)", "SUM(IF(source.amount <> 100, amount, 0))"));
    var result =
        new SemanticCompilerImpl(10000, new Target(false, true, false))
            .compile(model, multiFact(), "trino");
    assertFalse(result.isSuccess());
    assertEquals("E_SQL_GENERATION", result.getDiagnostics().get(0).getCode());
  }

  @Test
  void samplesVolatilityWithoutHoistingArithmeticOutOfTheMetricGuard() throws Exception {
    var model =
        load(
            retail()
                .replace("expression: amount", "expression: 'RAND() + 100 / (amount - 100)'")
                .replace("SUM(amount)", "SUM(IF(source.amount <> 100, amount, 0))"));
    var result =
        new SemanticCompilerImpl(10000, new Target(false, true, false))
            .compile(model, multiFact(), "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertTrue(sql.contains("RAND() AS \"_ossie_field_0\""), sql);
    assertTrue(sql.contains("<> 100, \"orders\".\"_ossie_field_0\" + 100 /"), sql);
  }

  @Test
  void countDoesNotForceAnOtherwiseEagerEmptyAggregateIntoLateral() throws Exception {
    var model =
        load(
            retail()
                .replace("SUM(amount)", "ARRAY_AGG(amount)")
                .replace(
                    "  - name: returns\n",
                    "      - name: order_count\n"
                        + "        expression:\n"
                        + "          dialects:\n"
                        + "            - dialect: TRINO\n"
                        + "              expression: COUNT(*)\n"
                        + "  - name: returns\n"));
    var query =
        SemanticQuery.fromJson(
            new ObjectMapper()
                .readTree(
                    "{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\",\"orders.order_count\",\"returns.total_returns\"]}"));
    var result =
        new SemanticCompilerImpl(10000, new Target(false, false, true))
            .compile(model, query, "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    assertFalse(result.getValue().getSql().contains("LATERAL"), result.getValue().getSql());
  }

  @Test
  void disablingCorrelatedLookupsUsesFactRowDeduplication() throws Exception {
    var compiler = new SemanticCompilerImpl(10000, new Target(false, false, false));
    var result = compiler.explain(load(retail()), multiFact(), "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    var types = new ObjectMapper().valueToTree(result.getValue()).findValuesAsText("type");
    assertTrue(types.contains("ROW_DEDUPLICATION"));
    assertFalse(types.contains("DIMENSION_LOOKUP"));
    var sql = compiler.compile(load(retail()), multiFact(), "trino");
    assertTrue(sql.isSuccess(), sql.getDiagnostics().toString());
    assertFalse(sql.getValue().getSql().contains("LATERAL"));
  }

  @Test
  void defaultTargetKeepsDimensionLookupOptimization() throws Exception {
    var result = SemanticQueryCompiler.create().explain(load(retail()), multiFact(), "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    var types = new ObjectMapper().valueToTree(result.getValue()).findValuesAsText("type");
    assertTrue(types.contains("DIMENSION_LOOKUP"));
    assertFalse(types.contains("ROW_DEDUPLICATION"));
  }

  @Test
  void knownSafeEmptyAggregatesDoNotNeedLateralEvaluation() throws Exception {
    var model = load(retail().replace("SUM(amount)", "ARRAY_AGG(amount)"));
    var compiler = new SemanticCompilerImpl(10000, new Target(false, false, true));
    var result = compiler.compile(model, multiFact(), "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertFalse(sql.contains("LATERAL"), sql);
    assertFalse(sql.contains("GROUP BY ()"), sql);
    assertTrue(sql.contains("WHERE FALSE"), sql);
    assertTrue(sql.contains("empty_0"), sql);
    assertTrue(sql.contains("empty_1"), sql);
    assertTrue(sql.contains("CASE WHEN"), sql);
  }

  @Test
  void potentiallyFailingEmptyFormulaRetainsGuardedEvaluation() throws Exception {
    var model = load(retail().replace("SUM(amount)", "100 / COUNT(*)"));
    var compiler = new SemanticCompilerImpl(10000, new Target(true, false, true));
    var result = compiler.compile(model, multiFact(), "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertTrue(sql.contains("LATERAL"), sql);
    assertTrue(sql.contains("CASE WHEN"), sql);
  }

  @Test
  void completeVolatileFieldsRetainConditionalGuardsWithoutTry() throws Exception {
    var model =
        load(retail().replace("expression: amount", "expression: 'IF(amount > 0, RANDOM(), 0)'"));
    var compiler = new SemanticCompilerImpl(10000, new Target(false, true, false));
    var query =
        SemanticQuery.fromJson(
            new ObjectMapper().readTree("{\"metrics\":[\"orders.total_revenue\"]}"));
    var result = compiler.compile(model, query, "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertTrue(sql.contains("_ossie_field_"), sql);
    assertTrue(sql.contains("RAND"), sql);
    assertFalse(sql.contains("TRY("), sql);
    assertEquals(1, sql.split("RAND(?:OM)?\"?\\(", -1).length - 1, sql);
  }

  @Test
  void nativeNormalizationRunsBeforeReferenceProtection() {
    var target = new Target(true, false, false);
    SqlNode node =
        ExpressionBinder.parseUnbound(
            "__native_literal__ || orders.amount", "field", target, "orders"::equals);
    List<List<String>> identifiers = new ArrayList<>();
    node.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlIdentifier id) {
            identifiers.add(id.names);
            return id;
          }
        });
    assertEquals(List.of(List.of("orders", "amount")), identifiers);
    assertTrue(target.render(node).contains("'orders.amount'"));
  }

  private static class Target implements Dialect {
    private final boolean lateral;
    private final boolean whole;
    private final boolean eager;
    private final Dialect delegate = TrinoDialect.INSTANCE;

    Target(boolean lateral, boolean whole, boolean eager) {
      this.lateral = lateral;
      this.whole = whole;
      this.eager = eager;
    }

    @Override
    public boolean supportsNative(SqlFeature feature) {
      return feature != SqlFeature.LATERAL_SUBQUERY || lateral;
    }

    @Override
    public boolean samplesWholeFields() {
      return whole;
    }

    @Override
    public boolean canComputeEmptyAggregateEagerly(SqlNode value) {
      return eager
          && value instanceof SqlCall
          && ((SqlCall) value).getOperator().getName().equalsIgnoreCase("ARRAY_AGG");
    }

    @Override
    public boolean isBuiltInNamespace(SqlIdentifier id) {
      return delegate.isBuiltInNamespace(id);
    }

    @Override
    public boolean isBuiltInScalar(SqlIdentifier id) {
      return delegate.isBuiltInScalar(id);
    }

    @Override
    public boolean isBuiltInAggregate(SqlIdentifier id) {
      return delegate.isBuiltInAggregate(id);
    }

    @Override
    public boolean isVolatileFunction(SqlCall call) {
      return delegate.isVolatileFunction(call);
    }

    @Override
    public SqlNode parseExpression(String text, String at) {
      return delegate.parseExpression(text, at);
    }

    @Override
    public SqlNode parseExpression(String text, String at, UnaryOperator<String> refs) {
      return delegate.parseExpression(
          refs.apply(text.replace("__native_literal__", "'orders.amount'")), at);
    }

    @Override
    public String name() {
      return delegate.name();
    }

    @Override
    public String render(SqlNode value) {
      return delegate.render(value);
    }

    @Override
    public String renderQuery(SqlNode value) {
      return delegate.renderQuery(value);
    }

    @Override
    public String quoteIdentifier(String name) {
      return delegate.quoteIdentifier(name);
    }

    @Override
    public SqlNode sortKey(SqlNode key, boolean desc, Boolean first) {
      return delegate.sortKey(key, desc, first);
    }
  }
}
