/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.api.CompiledQuery;
import com.datastrato.gravitino.semantic.compiler.api.DimensionCandidate;
import com.datastrato.gravitino.semantic.compiler.api.Explanation;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel;
import com.datastrato.gravitino.semantic.compiler.api.Result;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.Dimension;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.Metric;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQueryCompiler;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class TestSemanticCompiler {

  private static String retail() {
    try {
      return TestModels.readResource("/golden/fixtures/retail/model.yaml");
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
  }

  private static OssieModel model() {
    return TestModels.load(retail());
  }

  private static OssieModel modelWithAlternatePath() {
    return TestModels.load(
        retail()
            + """
              - name: orders_to_customers_alt
                from: orders
                to: customers
                from_columns: [customer_id]
                to_columns: [customer_id]
            """);
  }

  @Test
  void compilesSharedDimensionQueryUsingGroupedBranches() {
    SemanticQuery query =
        new SemanticQuery(
            List.of(new Dimension("customers.region", null, null, null)),
            List.of(
                new Metric("orders.total_revenue", null),
                new Metric("returns.total_returns", null)),
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    Result<CompiledQuery> result = SemanticQueryCompiler.create().compile(model(), query, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertTrue(sql.contains("UNION ALL"), sql);
    assertTrue(sql.contains("GROUP BY"), sql);
  }

  @Test
  void reportsAmbiguousPathWithoutUsing() {
    SemanticQuery query =
        new SemanticQuery(
            List.of(new Dimension("unknown.field", null, null, null)),
            List.of(new Metric("orders.total_revenue", null)),
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    Result<CompiledQuery> result = SemanticQueryCompiler.create().compile(model(), query, "trino");
    assertFalse(result.isSuccess());
    assertEquals("E_NAME_NOT_FOUND", result.getDiagnostics().get(0).getCode());
  }

  @Test
  void reportsUnsupportedDialect() {
    Result<CompiledQuery> result =
        SemanticQueryCompiler.create()
            .compile(
                model(),
                new SemanticQuery(
                    null,
                    List.of(new Metric("orders.total_revenue", null)),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null),
                "mysql");
    assertFalse(result.isSuccess());
    assertEquals("E_UNSUPPORTED_DIALECT", result.getDiagnostics().get(0).getCode());
  }

  @Test
  void explainsBranchStructure() {
    SemanticQuery query =
        new SemanticQuery(
            List.of(new Dimension("customers.region", null, null, null)),
            List.of(new Metric("orders.total_revenue", null)),
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    Result<Explanation> result = SemanticQueryCompiler.create().explain(model(), query, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    Explanation explanation = result.getValue();
    assertEquals("sales_model", explanation.getModel());
  }

  @Test
  void compilesMetricsOnlyQuery() {
    SemanticQuery query =
        new SemanticQuery(
            null,
            List.of(
                new Metric("orders.total_revenue", null),
                new Metric("returns.total_returns", null)),
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    Result<CompiledQuery> result = SemanticQueryCompiler.create().compile(model(), query, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertTrue(sql.contains("total_revenue"), sql);
    assertTrue(sql.contains("total_returns"), sql);
  }

  @Test
  void compilesDimensionOnlyQuery() {
    SemanticQuery query =
        new SemanticQuery(
            List.of(
                new Dimension("orders.order_id", null, null, null),
                new Dimension("customers.region", null, null, null)),
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    Result<CompiledQuery> result = SemanticQueryCompiler.create().compile(model(), query, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    assertTrue(result.getValue().getSql().contains("JOIN"), result.getValue().getSql());
  }

  @Test
  void reportsNoAnchorForDisjointDimensionSets() {
    SemanticQuery query =
        new SemanticQuery(
            List.of(
                new Dimension("orders.order_id", null, null, null),
                new Dimension("returns.return_id", null, "return_order_id", null)),
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    Result<CompiledQuery> result = SemanticQueryCompiler.create().compile(model(), query, "trino");
    assertFalse(result.isSuccess());
    assertEquals("E_NO_ANCHOR", result.getDiagnostics().get(0).getCode());
  }

  @Test
  void reportsAmbiguousPathAndAcceptsUsing() {
    OssieModel ambiguous = modelWithAlternatePath();
    SemanticQuery query =
        new SemanticQuery(
            List.of(new Dimension("customers.region", null, null, null)),
            List.of(new Metric("orders.total_revenue", null)),
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    Result<CompiledQuery> result =
        SemanticQueryCompiler.create().compile(ambiguous, query, "trino");
    assertFalse(result.isSuccess());
    assertEquals("E_AMBIGUOUS_PATH", result.getDiagnostics().get(0).getCode());

    SemanticQuery disambiguated =
        new SemanticQuery(
            List.of(new Dimension("customers.region", null, null, List.of("orders_to_customers"))),
            List.of(new Metric("orders.total_revenue", null)),
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    Result<CompiledQuery> resolved =
        SemanticQueryCompiler.create().compile(ambiguous, disambiguated, "trino");
    assertTrue(resolved.isSuccess(), () -> resolved.getDiagnostics().toString());
  }

  @Test
  void discoveryReportsMultiplePaths() {
    Result<List<DimensionCandidate>> result =
        SemanticQueryCompiler.create()
            .listDimensions(modelWithAlternatePath(), List.of("orders.total_revenue"), "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    DimensionCandidate region =
        result.getValue().stream()
            .filter(c -> c.getDataset().equals("customers") && c.getField().name().equals("region"))
            .findFirst()
            .orElseThrow(AssertionError::new);
    assertEquals(2, region.getPaths().size());
  }

  @Test
  void rejectsUnknownExtension() {
    SemanticQuery query =
        new SemanticQuery(
            null,
            List.of(new Metric("orders.total_revenue", null)),
            null,
            null,
            null,
            null,
            null,
            null,
            List.of("bogus"));
    Result<CompiledQuery> result = SemanticQueryCompiler.create().compile(model(), query, "trino");
    assertFalse(result.isSuccess());
    assertEquals("E_INVALID_QUERY", result.getDiagnostics().get(0).getCode());
  }

  @Test
  void rejectsDimensionExpressionWithoutExtension() {
    SemanticQuery query =
        new SemanticQuery(
            List.of(new Dimension(null, "lower(region)", "r", null)),
            List.of(new Metric("orders.total_revenue", null)),
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    Result<CompiledQuery> result = SemanticQueryCompiler.create().compile(model(), query, "trino");
    assertFalse(result.isSuccess());
  }

  @Test
  void appliesOrderingAndPagination() {
    SemanticQuery query =
        new SemanticQuery(
            List.of(new Dimension("customers.region", null, null, null)),
            List.of(new Metric("orders.total_revenue", null)),
            null,
            null,
            null,
            List.of(new SemanticQuery.SortKey("region", "DESC", "FIRST")),
            10L,
            5L,
            null);
    Result<CompiledQuery> result = SemanticQueryCompiler.create().compile(model(), query, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertTrue(sql.contains("ORDER BY"), sql);
    assertTrue(sql.contains("OFFSET 5 ROWS"), sql);
    assertTrue(sql.contains("LIMIT 10"), sql);
    assertTrue(sql.contains("NULLS FIRST"), sql);
  }

  @Test
  void honorsInnerJoinSelection() {
    SemanticQuery query =
        new SemanticQuery(
            List.of(new Dimension("customers.region", null, null, null)),
            List.of(new Metric("orders.total_revenue", null)),
            null,
            null,
            List.of("orders_to_customers"),
            null,
            null,
            null,
            null);
    Result<CompiledQuery> result = SemanticQueryCompiler.create().compile(model(), query, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    assertTrue(result.getValue().getSql().contains("INNER JOIN"), result.getValue().getSql());
  }

  @Test
  void discoversDimensionCandidates() {
    Result<List<DimensionCandidate>> result =
        SemanticQueryCompiler.create()
            .listDimensions(model(), List.of("orders.total_revenue"), "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    List<String> datasets = result.getValue().stream().map(c -> c.getDataset()).distinct().toList();
    assertEquals(List.of("customers", "orders"), datasets.stream().sorted().toList());
  }

  @Test
  void requestErrorsFollowSectionEightAcrossSelections() throws Exception {
    OssieModel sales = model();
    assertFailure(
        sales, "{\"dimensions\":[\"orders.total_revenue\",\"orders.absent\"]}", "E_NAME_NOT_FOUND");
    assertFailure(
        sales,
        "{\"dimensions\":[\"orders.total_revenue\"],\"metrics\":[\"unknown\"]}",
        "E_NAME_NOT_FOUND");
    assertFailure(
        sales, "{\"metrics\":[\"orders.amount\"],\"filter\":\"missing > 0\"}", "E_NAME_NOT_FOUND");
    assertFailure(
        sales,
        "{\"dimensions\":[\"orders.amount\",\"orders.amount\"],"
            + "\"filter\":\"orders.amount + returns.amount > 0\"}",
        "E_CROSS_DATASET_FILTER");
    assertFailure(
        sales,
        "{\"dimensions\":[\"customers.region\"],"
            + "\"filter\":\"orders.total_revenue + orders.absent > 0\"}",
        "E_NAME_NOT_FOUND");
    assertFailure(
        sales,
        "{\"metrics\":[\"orders.total_revenue\"],"
            + "\"filter\":\"ROW_NUMBER() OVER () + SUM(orders.amount) > 0\"}",
        "E_AGGREGATE_IN_WHERE");
  }

  @Test
  void requestErrorsPrecedeMissingDialectExpressions() throws Exception {
    OssieModel sales =
        TestModels.load(
            retail()
                .replace(
                    "dialect: TRINO\n              expression: region",
                    "dialect: SPARK\n              expression: region"));
    assertFailure(
        sales,
        "{\"dimensions\":[\"customers.region\"],\"filter\":\"COUNT(*) > 0\"}",
        "E_AGGREGATE_IN_WHERE");
    assertFailure(
        sales, "{\"dimensions\":[\"customers.region\",\"customers.region\"]}", "E_NAME_COLLISION");
    assertFailure(
        sales,
        "{\"dimensions\":[\"orders.amount\"]," + "\"filter\":\"customers.region = orders.amount\"}",
        "E_CROSS_DATASET_FILTER");
  }

  @Test
  void metricBodyErrorsFollowSectionEightAcrossMetricsAndPaths() throws Exception {
    OssieModel sales =
        TestModels.load(
            retail()
                + "metrics:\n"
                + modelMetric("raw", "orders.amount")
                + modelMetric("windowed", "SUM(orders.amount) OVER (ORDER BY orders.order_id)")
                + modelMetric("mixed", "SUM(orders.amount * returns.amount)")
                + modelMetric("raw_plus_window", "SUM(orders.amount) OVER () + orders.amount"));
    assertFailure(
        sales, "{\"metrics\":[\"windowed\",\"raw\"]}", "E_UNAGGREGATED_FINER_GRAIN_REFERENCE");
    assertFailure(sales, "{\"metrics\":[\"mixed\",\"windowed\"]}", "E_DEFERRED_WINDOWED_METRIC");
    assertFailure(
        sales, "{\"metrics\":[\"raw_plus_window\"]}", "E_UNAGGREGATED_FINER_GRAIN_REFERENCE");
    assertFailure(
        sales,
        "{\"dimensions\":[\"returns.amount\"],\"metrics\":[\"raw\"]}",
        "E_UNAGGREGATED_FINER_GRAIN_REFERENCE");
    assertFailure(sales, "{\"metrics\":[\"windowed\"]}", "E_DEFERRED_WINDOWED_METRIC");
  }

  @Test
  void validatesSelectorsFromAggregateArguments() throws Exception {
    OssieModel sales =
        TestModels.load(
            retail()
                + "metrics:\n"
                + modelMetric("filtered", "SUM(orders.amount) FILTER (WHERE returns.amount > 0)")
                + modelMetric("unaggregated", "SUM(orders.amount) * returns.amount")
                + modelMetric("mixed", "SUM(orders.amount * returns.amount)"));
    for (String query :
        List.of(
            """
            {"metrics":["%s"],"dimensions":[{"field":"customers.region","using":["orders_to_customers"]}]}
            """,
            """
            {"metrics":["%s"],"filter":"customers.region = 'EAST'","filter_using":["orders_to_customers"]}
            """)) {
      assertFailure(sales, query.formatted("filtered"), "E_AMBIGUOUS_MEASURE_GRAIN");
      assertFailure(sales, query.formatted("unaggregated"), "E_UNAGGREGATED_FINER_GRAIN_REFERENCE");
      assertFailure(sales, query.formatted("mixed"), "E_AMBIGUOUS_MEASURE_GRAIN");
      assertFailure(
          sales,
          query.formatted("filtered").replace("orders_to_customers", "returns_to_customers"),
          "E_INVALID_QUERY");
    }
  }

  @Test
  void usesDimensionAnchorOnlyForBranchlessMetrics() throws Exception {
    OssieModel sales =
        TestModels.load(
            retail()
                + "metrics:\n"
                + modelMetric("no_home", "COUNT(*)")
                + modelMetric("ranked", "ROW_NUMBER() OVER ()")
                + modelMetric("window_sum", "SUM(orders.amount) OVER ()")
                + modelMetric("fixed", "42"));
    String query =
        """
        {"metrics":["%s"],"dimensions":["orders.order_id",
          {"field":"customers.region","using":["returns_to_customers"]}]}
        """;
    assertFailure(sales, query.formatted("no_home"), "E_AMBIGUOUS_MEASURE_GRAIN");
    assertFailure(sales, query.formatted("ranked"), "E_DEFERRED_WINDOWED_METRIC");
    assertFailure(sales, query.formatted("window_sum"), "E_DEFERRED_WINDOWED_METRIC");
    assertFailure(sales, query.formatted("fixed"), "E_INVALID_QUERY");
  }

  @Test
  void modelMetricFilterCannotSupplyItsHome() throws Exception {
    OssieModel sales =
        TestModels.load(
            retail()
                + "metrics:\n"
                + modelMetric("count_filtered", "COUNT(*) FILTER (WHERE orders.amount > 0)")
                + modelMetric(
                    "foreign_filter", "SUM(orders.amount) FILTER (WHERE returns.amount > 0)"));
    for (String metric : List.of("count_filtered", "foreign_filter")) {
      assertFailure(sales, "{\"metrics\":[\"" + metric + "\"]}", "E_AMBIGUOUS_MEASURE_GRAIN");
    }
  }

  @Test
  void fieldExpansionPreservesTheDatasetOfLiteralDimensionsAndAggregates() throws Exception {
    OssieModel sales =
        TestModels.load(
            retail().replace("expression: region", "expression: \"'NORTH'\"")
                + "metrics:\n"
                + modelMetric("count_region", "COUNT(customers.region)"));
    SemanticQuery query =
        new ObjectMapper().readValue("{\"metrics\":[\"count_region\"]}", SemanticQuery.class);
    Result<CompiledQuery> result = SemanticQueryCompiler.create().compile(sales, query, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    assertTrue(
        result.getValue().getSql().contains("\"sales\".\"mart\".\"customers\""),
        result.getValue().getSql());
    assertFailure(
        sales,
        "{\"metrics\":[\"orders.total_revenue\"],"
            + "\"filter\":\"customers.region IS NULL AND returns.amount > 0\"}",
        "E_CROSS_DATASET_FILTER");
  }

  @Test
  void pathErrorsPrecedeUnselectedPathsAndDatasetWindows() throws Exception {
    OssieModel ambiguous = modelWithAlternatePath();
    assertFailure(
        ambiguous,
        "{\"dimensions\":[\"orders.order_id\",\"customers.region\"],"
            + "\"filter\":\"returns.amount > 0\"}",
        "E_UNSUPPORTED_FILTER_PATH");
    OssieModel window =
        TestModels.load(
            retail().replace("expression: SUM(amount)", "expression: SUM(amount) OVER ()"));
    assertFailure(
        window,
        "{\"dimensions\":[\"returns.amount\"],\"metrics\":[\"orders.total_revenue\"]}",
        "E_NO_PATH");
    assertFailure(window, "{\"metrics\":[\"orders.total_revenue\"]}", "E_UNSUPPORTED_WINDOW");
  }

  @Test
  void completelyUnreachableDimensionPrecedesPartialReachability() throws Exception {
    String isolated =
        """
          - name: stores
            source: sales.mart.stores
            fields:
              - name: city
                expression:
                  dialects:
                    - dialect: TRINO
                      expression: city
        """;
    OssieModel sales =
        TestModels.load(retail().replace("relationships:\n", isolated + "relationships:\n"));
    assertFailure(
        sales,
        "{\"dimensions\":[\"orders.order_id\",\"stores.city\"],"
            + "\"metrics\":[\"orders.total_revenue\",\"returns.total_returns\"]}",
        "E_NO_PATH");
  }

  @Test
  void javaEntryRejectsInvalidSortBeforeResolvingMembers() {
    for (SemanticQuery.SortKey bad :
        List.of(
            new SemanticQuery.SortKey("missing", "SIDEWAYS", null),
            new SemanticQuery.SortKey("missing", null, "LOW"))) {
      SemanticQuery request =
          new SemanticQuery(
              null,
              List.of(Metric.reference("missing")),
              null,
              null,
              null,
              List.of(bad),
              null,
              null,
              null);
      assertFailure(model(), request, "E_INVALID_QUERY");
    }
  }

  @Test
  void projectedDimensionCannotShadowAnInternalComponent() throws Exception {
    SemanticQuery request =
        new ObjectMapper()
            .readValue(
                "{\"dimensions\":[{\"field\":\"customers.region\",\"alias\":\"C0\"}],\"metrics\":[\"orders.total_revenue\"]}",
                SemanticQuery.class);
    Result<CompiledQuery> result =
        SemanticQueryCompiler.create().compile(model(), request, "trino");
    assertTrue(result.isSuccess());
    assertTrue(result.getValue().getSql().contains("AS \"c1\""), result.getValue().getSql());
    assertEquals("C0", result.getValue().getColumns().get(0).getName());
  }

  private static void assertFailure(OssieModel model, String query, String code) throws Exception {
    assertFailure(model, new ObjectMapper().readValue(query, SemanticQuery.class), code);
  }

  private static void assertFailure(OssieModel model, SemanticQuery query, String code) {
    SemanticQueryCompiler compiler = SemanticQueryCompiler.create();
    for (Result<?> result :
        List.of(compiler.compile(model, query, "trino"), compiler.explain(model, query, "trino"))) {
      assertFalse(result.isSuccess(), code);
      assertEquals(
          code,
          result.getDiagnostics().get(0).getCode(),
          result.getDiagnostics().get(0).getMessage());
    }
  }

  private static String modelMetric(String name, String expression) {
    return "  - name: "
        + name
        + "\n    expression:\n      dialects:\n        - dialect: TRINO\n          expression: '"
        + expression.replace("'", "''")
        + "'\n";
  }
}
