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
  void sqlGuardFailuresDoNotLeakIntoPlanningOrMaskNameErrors() throws Exception {
    var model =
        load(
            retail()
                .replace("expression: amount", "expression: 'deployment_scalar(amount)'")
                .replace("SUM(amount)", "SUM(IF(source.amount <> 100, amount, 0))"));
    var compiler = new SemanticCompilerImpl(10000, new Target(false, true, false));
    assertTrue(
        compiler.listDimensions(model, List.of("orders.total_revenue"), "trino").isSuccess());
    assertTrue(compiler.explain(model, multiFact(), "trino").isSuccess());
    var invalid =
        SemanticQuery.fromJson(
            new ObjectMapper()
                .readTree(
                    "{\"dimensions\":[\"customers.unknown\"],\"metrics\":[\"orders.total_revenue\"]}"));
    var result = compiler.compile(model, invalid, "trino");
    assertFalse(result.isSuccess());
    assertEquals("E_NAME_NOT_FOUND", result.getDiagnostics().get(0).getCode());
  }

  @Test
  void zeroArgumentUdfStaysOnWholeFieldPathAcrossAllOperations() throws Exception {
    var model = load(retail().replace("expression: amount", "expression: 'deployment_scalar()'"));
    var compiler = new SemanticCompilerImpl(10000, new Target(false, true, false));
    var result = compiler.compile(model, multiFact(), "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    assertFalse(result.getValue().getSql().contains("TRY("));
    assertTrue(compiler.explain(model, multiFact(), "trino").isSuccess());
    assertTrue(
        compiler.listDimensions(model, List.of("orders.total_revenue"), "trino").isSuccess());
  }

  @Test
  void filterCannotHoistPotentiallyFailingWholeFieldSample() throws Exception {
    var model =
        load(
            retail()
                .replace("expression: amount", "expression: 'RANDOM(1) + 100 / (amount - 100)'")
                .replace("SUM(amount)", "SUM(amount) FILTER (WHERE source.amount <> 100)"));
    var compiler = new SemanticCompilerImpl(10000, new Target(false, true, false, false));
    var result = compiler.compile(model, multiFact(), "trino");
    assertFalse(result.isSuccess());
    assertEquals("E_SQL_GENERATION", result.getDiagnostics().get(0).getCode());
    assertTrue(compiler.explain(model, multiFact(), "trino").isSuccess());
    assertTrue(
        compiler.listDimensions(model, List.of("orders.total_revenue"), "trino").isSuccess());
  }

  @Test
  void unconditionalOperandsOfCallerGuardsRemainSupported() throws Exception {
    var compiler = new SemanticCompilerImpl(10000, new Target(false, true, false));
    var query =
        SemanticQuery.fromJson(
            new ObjectMapper()
                .readTree(
                    "{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\"]}"));
    for (String formula :
        List.of(
            "COALESCE(SUM(amount), 0)",
            "SUM(IF(amount = 0, 1, 0))",
            "SUM(CASE WHEN amount = 0 THEN 1 ELSE 0 END)")) {
      var model =
          load(
              retail()
                  .replace("expression: amount", "expression: 'RANDOM(1)'")
                  .replace("SUM(amount)", formula));
      var result = compiler.compile(model, query, "trino");
      assertTrue(result.isSuccess(), formula + result.getDiagnostics());
    }
    for (String formula :
        List.of(
            "SUM(IF(source.amount = 0, amount, 0))",
            "SUM(COALESCE(source.amount, amount))",
            "SUM(CASE WHEN source.amount = 0 THEN amount ELSE 0 END)")) {
      var model =
          load(
              retail()
                  .replace("expression: amount", "expression: 'RANDOM(1)'")
                  .replace("SUM(amount)", formula));
      var result = compiler.compile(model, query, "trino");
      assertFalse(result.isSuccess(), formula);
      assertEquals("E_SQL_GENERATION", result.getDiagnostics().get(0).getCode());
    }
  }

  @Test
  void joinedFilterCannotExposeFailuresInExcludedWholeFieldSamples() throws Exception {
    var model = load(retail().replace("expression: amount", "expression: 'RANDOM(amount - 299)'"));
    var query =
        SemanticQuery.fromJson(
            new ObjectMapper()
                .readTree(
                    "{\"metrics\":[\"orders.total_revenue\"],"
                        + "\"filter\":\"customers.region = 'WEST'\"}"));
    var whole = new SemanticCompilerImpl(10000, new Target(false, true, false));
    var result = whole.compile(model, query, "trino");
    assertFalse(result.isSuccess());
    assertEquals("E_SQL_GENERATION", result.getDiagnostics().get(0).getCode());
    assertTrue(whole.explain(model, query, "trino").isSuccess());
    assertTrue(whole.listDimensions(model, List.of("orders.total_revenue"), "trino").isSuccess());
    var deferred = new SemanticCompilerImpl(10000, TrinoDialect.INSTANCE);
    var supported = deferred.compile(model, query, "trino");
    assertTrue(supported.isSuccess(), supported.getDiagnostics().toString());
  }

  @Test
  void joinCannotExposeWholeFieldFailuresOnUnmatchedRows() throws Exception {
    var model =
        load(
            retail()
                .replace(
                    "expression: region",
                    "expression: >-\n"
                        + "                region || CAST(RANDOM(IF(customer_id = 'C4', 0, 1)) AS"
                        + " VARCHAR)"));
    var query =
        SemanticQuery.fromJson(
            new ObjectMapper()
                .readTree(
                    "{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\"]}"));
    var compiler = new SemanticCompilerImpl(10000, new Target(false, true, false));
    var result = compiler.compile(model, query, "trino");
    assertFalse(result.isSuccess());
    assertEquals("E_SQL_GENERATION", result.getDiagnostics().get(0).getCode());
    assertTrue(compiler.explain(model, query, "trino").isSuccess());
    assertTrue(
        new SemanticCompilerImpl(10000, TrinoDialect.INSTANCE)
            .compile(model, query, "trino")
            .isSuccess());
  }

  @Test
  void innerJoinCannotExposeWholeFieldFailuresOnDiscardedHomeRows() throws Exception {
    var model = load(retail().replace("expression: amount", "expression: 'RANDOM(amount - 299)'"));
    var json = new ObjectMapper().createObjectNode();
    json.putArray("dimensions").add("customers.region");
    json.putArray("metrics").add("orders.total_revenue");
    json.putArray("inner_join").add("orders_to_customers");
    var query = SemanticQuery.fromJson(json);
    var result =
        new SemanticCompilerImpl(10000, new Target(false, true, false))
            .compile(model, query, "trino");
    assertFalse(result.isSuccess());
    assertEquals("E_SQL_GENERATION", result.getDiagnostics().get(0).getCode());
  }

  @Test
  void wholeFieldSamplingCannotMoveAnErrorOutsideTry() throws Exception {
    var model =
        load(
            retail()
                .replace("expression: amount", "expression: 'RANDOM(amount - 299)'")
                .replace("SUM(amount)", "SUM(TRY(amount))"));
    var query =
        SemanticQuery.fromJson(
            new ObjectMapper().readTree("{\"metrics\":[\"orders.total_revenue\"]}"));
    var result =
        new SemanticCompilerImpl(10000, new Target(false, true, false))
            .compile(model, query, "trino");
    assertFalse(result.isSuccess());
    assertEquals("E_SQL_GENERATION", result.getDiagnostics().get(0).getCode());
    assertTrue(
        new SemanticCompilerImpl(10000, TrinoDialect.INSTANCE)
            .compile(model, query, "trino")
            .isSuccess());
  }

  @Test
  void rawHomeFilterRunsBeforeWholeFieldSampling() throws Exception {
    var model = load(retail().replace("expression: amount", "expression: 'RANDOM(amount - 299)'"));
    var json = new ObjectMapper().createObjectNode();
    json.putArray("dimensions").add("customers.region");
    json.putArray("metrics").add("orders.total_revenue");
    json.put("filter", "orders.customer_id = 'C5'");
    var result =
        new SemanticCompilerImpl(10000, new Target(false, true, false))
            .compile(model, SemanticQuery.fromJson(json), "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    String filter = "WHERE \"orders\".\"o_custkey\" = 'C5'";
    assertTrue(sql.contains(filter + ") AS \"orders\""), sql);
    assertEquals(sql.indexOf(filter), sql.lastIndexOf(filter), sql);
  }

  @Test
  void singleSourceFilterCanRequireItsWholeFieldSample() throws Exception {
    var model =
        load(
            retail()
                .replace("expression: amount", "expression: 'RANDOM(1)'")
                .replace("SUM(amount)", "COUNT(*)"));
    var compiler = new SemanticCompilerImpl(10000, new Target(false, true, false));
    for (String filter : List.of("orders.amount = 0", "0 = orders.amount")) {
      var json = new ObjectMapper().createObjectNode();
      json.putArray("metrics").add("orders.total_revenue");
      json.put("filter", filter);
      var result = compiler.compile(model, SemanticQuery.fromJson(json), "trino");
      assertTrue(result.isSuccess(), filter + result.getDiagnostics());
    }
    for (String filter : List.of("TRUE OR orders.amount = 0", "orders.amount = NULL")) {
      var json = new ObjectMapper().createObjectNode();
      json.putArray("metrics").add("orders.total_revenue");
      json.put("filter", filter);
      var result = compiler.compile(model, SemanticQuery.fromJson(json), "trino");
      assertFalse(result.isSuccess(), filter);
      assertEquals("E_SQL_GENERATION", result.getDiagnostics().get(0).getCode());
    }
  }

  @Test
  void wideDisjunctionRemainsSupportedWithoutWholeFieldSamples() throws Exception {
    var predicates = new ArrayList<String>();
    for (int i = 0; i < 640; i++) {
      predicates.add("orders.amount = " + i);
    }
    var json = new ObjectMapper().createObjectNode();
    json.putArray("metrics").add("orders.total_revenue");
    json.put("filter", String.join(" OR ", predicates));
    var result =
        new SemanticCompilerImpl(10000, TrinoDialect.INSTANCE)
            .compile(load(retail()), SemanticQuery.fromJson(json), "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
  }

  @Test
  void unsafeEmptyResultRequiresLateralCapabilityOnlyDuringCompile() throws Exception {
    var query =
        SemanticQuery.fromJson(
            new ObjectMapper()
                .readTree(
                    "{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\",\"returns.nullable_count\"]}"));
    var compiler = new SemanticCompilerImpl(10000, new Target(false, false, true));
    var model = load(retail());
    assertTrue(compiler.explain(model, query, "trino").isSuccess());
    var result = compiler.compile(model, query, "trino");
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
    private final boolean filter;
    private final Dialect delegate = TrinoDialect.INSTANCE;

    Target(boolean lateral, boolean whole, boolean eager) {
      this(lateral, whole, eager, true);
    }

    Target(boolean lateral, boolean whole, boolean eager, boolean filter) {
      this.filter = filter;
      this.lateral = lateral;
      this.whole = whole;
      this.eager = eager;
    }

    @Override
    public boolean supportsNative(SqlFeature feature) {
      return (feature != SqlFeature.LATERAL_SUBQUERY || lateral)
          && (feature != SqlFeature.AGGREGATE_FILTER || filter);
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
