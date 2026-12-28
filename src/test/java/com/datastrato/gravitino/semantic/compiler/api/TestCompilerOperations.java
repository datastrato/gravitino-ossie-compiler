/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import static com.datastrato.gravitino.semantic.compiler.internal.TestModels.load;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.internal.binding.BoundExpression;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan;
import com.datastrato.gravitino.semantic.compiler.internal.sql.spark.SparkDialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.TrinoDialect;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class TestCompilerOperations {
  private final SemanticQueryCompiler compiler = SemanticQueryCompiler.create();

  private static String retail() throws Exception {
    try (var input =
        TestCompilerOperations.class.getResourceAsStream("/golden/fixtures/retail/model.yaml")) {
      return new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static SemanticQuery query(String json) throws Exception {
    return SemanticQuery.fromJson(new ObjectMapper().readTree(json));
  }

  @Test
  void filteredCommonAggregatesKeepTheirEmptyValuesWhenCombiningFacts() throws Exception {
    for (String aggregate : List.of("SUM", "COUNT", "AVG", "MIN", "MAX")) {
      var model =
          load(retail().replace("SUM(amount)", aggregate + "(amount) FILTER (WHERE amount > 100)"));
      var selection =
          query(
              """
        {"dimensions":["customers.region"],"metrics":["orders.total_revenue","returns.total_returns"]}
        """);
      var compiled = compiler.compile(model, selection, "trino");
      assertTrue(compiled.isSuccess(), compiled.getDiagnostics().toString());
      assertFalse(compiled.getValue().getSql().contains("empty_0"), compiled.getValue().getSql());
      assertFalse(compiled.getValue().getSql().contains("empty_1"), compiled.getValue().getSql());
    }
  }

  @Test
  void bindsQualifiedAndSinglePartMetricsInTheirOwnScopes() throws Exception {
    var model =
        load(
            retail()
                    .replace(
                        "name: total_revenue", "name: total_revenue\n        datatype: Decimal")
                + """
                  metrics:
                    - name: orders.total_revenue
                      datatype: Integer
                      expression: {dialects: [{dialect: TRINO, expression: 'MAX(returns.amount)'}]}
                  """);
    String datasetMetric = "orders.TOTAL_REVENUE";
    String modelMetric = "\"orders.total_revenue\"";
    var metrics =
        List.of(
            new SemanticQuery.Metric(datasetMetric, null),
            new SemanticQuery.Metric(modelMetric, null));
    var selection = new SemanticQuery(null, metrics, null, null, null, null, null, null, null);

    var compiled = compiler.compile(model, selection, "trino");
    assertTrue(compiled.isSuccess(), compiled.getDiagnostics().toString());
    var columns = compiled.getValue().getColumns();
    assertEquals(
        List.of("TOTAL_REVENUE", "orders.total_revenue"),
        columns.stream().map(OutputColumn::getName).toList());
    assertEquals(
        List.of("Decimal", "Integer"),
        columns.stream().map(OutputColumn::getDeclaredType).toList());
    assertTrue(compiled.getValue().getSql().contains("SUM("));
    assertTrue(compiled.getValue().getSql().contains("MAX("));

    var explained = compiler.explain(model, selection, "trino");
    assertTrue(explained.isSuccess(), explained.getDiagnostics().toString());
    var expressions =
        new ObjectMapper().valueToTree(explained.getValue()).findValuesAsText("expression");
    assertTrue(
        expressions.containsAll(List.of("SUM(amount)", "MAX(returns.amount)")),
        expressions.toString());

    var discovered = compiler.listDimensions(model, List.of(modelMetric), "trino");
    assertTrue(discovered.isSuccess(), discovered.getDiagnostics().toString());
    assertTrue(discovered.getValue().stream().anyMatch(c -> c.getDataset().equals("returns")));
    assertFalse(discovered.getValue().stream().anyMatch(c -> c.getDataset().equals("orders")));
  }

  @Test
  void qualifiedFieldsAndFiltersIgnoreAModelMetricWithTheSameDottedName() throws Exception {
    var model =
        load(
            retail()
                + """
                  metrics:
                    - name: orders.amount
                      expression: {dialects: [{dialect: TRINO, expression: 'MAX(orders.amount)'}]}
                  """);
    var field =
        query(
            """
            {"dimensions":["orders.AMOUNT"],"filter":"orders.amount > 0"}
            """);
    var compiled = compiler.compile(model, field, "trino");
    assertTrue(compiled.isSuccess(), compiled.getDiagnostics().toString());
    assertEquals("AMOUNT", compiled.getValue().getColumns().get(0).getName());

    var wrongScope = compiler.compile(model, query("{\"metrics\":[\"orders.amount\"]}"), "trino");
    assertEquals("E_FIELD_IN_METRICS", wrongScope.getDiagnostics().get(0).getCode());
    var filter =
        query(
            """
            {"dimensions":["orders.amount"],"filter":"\\"orders.amount\\" > 0"}
            """);
    var filtered = compiler.compile(model, filter, "trino");
    assertEquals("E_AGGREGATE_IN_WHERE", filtered.getDiagnostics().get(0).getCode());
  }

  @Test
  void explainShowsTheSelectedModelFormulaAndTheAppliedPredicate() throws Exception {
    var model =
        load(
            retail().replace("expression: amount\n", "expression: source.order_total\n")
                + """
                  metrics:
                    - name: total_revenue
                      expression:
                        dialects:
                          - {dialect: SPARK, expression: 'COUNT(orders.amount)'}
                          - {dialect: TRINO, expression: 'SUM(orders.amount)'}
                  """);
    var selection =
        query(
            """
            {"metrics":["total_revenue"], "filter":"orders.amount > 100", "offset":5}
            """);
    var result = compiler.explain(model, selection, "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    var limit = (ExplainNode.Limit) result.getValue().getPlan().getInputs().get(0);
    assertNull(limit.getLimit());
    assertEquals(5, limit.getOffset());
    var tree = new ObjectMapper().valueToTree(result.getValue());
    assertEquals("SUM(orders.amount)", tree.findValue("expression").asText());
    assertEquals("orders.amount > 100", tree.findValue("predicate").asText());
    assertTrue(
        compiler.compile(model, selection, "trino").getValue().getSql().contains("order_total"));
  }

  @Test
  void allowsLambdaRowFieldsOutsideAModelScopedAggregate() throws Exception {
    var model =
        load(
            retail()
                    .replace(
                        "expression: amount\n",
                        "expression: CAST(ROW(amount) AS ROW(amount INTEGER))\n")
                + """
metrics:
  - name: amounts
    expression:
      dialects:
        - {dialect: TRINO, expression: 'transform(array_agg(orders.amount), R -> r.amount)'}
""");
    var result = compiler.compile(model, query("{\"metrics\":[\"amounts\"]}"), "trino");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    assertTrue(result.getValue().getSql().contains("ARRAY_AGG"));
  }

  @Test
  void distinguishesQuotedSourceFieldFromPhysicalSourceQualifier() throws Exception {
    var model =
        load(
            """
            version: 0.3.0.dev0
            name: sales_model
            datasets:
              - name: sales
                source: SELECT 10 AS amount, CAST(ROW(99) AS ROW(amount INTEGER)) AS acquisition
                fields:
                  - {name: '"Source"', expression: {dialects: [{dialect: TRINO, expression: acquisition}]}}
                metrics:
                  - {name: direct, expression: {dialects: [{dialect: TRINO, expression: 'SUM("Source".amount)'}]}}
                  - {name: parenthesized, expression: {dialects: [{dialect: TRINO, expression: 'SUM(("Source").amount)'}]}}
                  - {name: physical, expression: {dialects: [{dialect: TRINO, expression: 'SUM(source.amount)'}]}}
            """);
    var selection =
        query(
            """
            {"metrics":["sales.direct","sales.parenthesized","sales.physical"]}
            """);
    var result = compiler.compile(model, selection, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    String sql = result.getValue().getSql().stripTrailing();
    try (var connection = java.sql.DriverManager.getConnection("jdbc:calcite:caseSensitive=false");
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql.substring(0, sql.length() - 1))) {
      assertTrue(rows.next());
      assertEquals(99, rows.getLong(1));
      assertEquals(99, rows.getLong(2));
      assertEquals(10, rows.getLong(3));
      assertFalse(rows.next());
    }
  }

  @Test
  void bindsQuotedSourceRowInFieldDefinitions() throws Exception {
    var model =
        load(
            """
            version: 0.3.0.dev0
            name: source_row
            datasets:
              - name: sales
                source: SELECT 20 AS amount, CAST(ROW(99) AS ROW(amount INTEGER)) AS "source"
                fields:
                  - {name: direct, expression: {dialects: [{dialect: TRINO, expression: '"source".amount'}]}}
                  - {name: parenthesized, expression: {dialects: [{dialect: TRINO, expression: '("source").amount'}]}}
                  - {name: top_level, expression: {dialects: [{dialect: TRINO, expression: source.amount}]}}
            """);
    var selection =
        query(
            """
            {"dimensions":["sales.direct","sales.parenthesized","sales.top_level"]}
            """);
    var result = compiler.compile(model, selection, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    String sql = result.getValue().getSql().stripTrailing();
    try (var connection = java.sql.DriverManager.getConnection("jdbc:calcite:caseSensitive=false");
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql.substring(0, sql.length() - 1))) {
      assertTrue(rows.next());
      assertEquals(99, rows.getInt(1));
      assertEquals(99, rows.getInt(2));
      assertEquals(20, rows.getInt(3));
      assertFalse(rows.next());
    }
  }

  @Test
  void preservesNamedFieldBoundariesOnAnOptionalRelationship() throws Exception {
    var model =
        load(
            retail()
                .replace("expression: region\n", "expression: \"COALESCE(region, 'Unknown')\"\n")
                .replace("source: sales.mart.orders", "source: SELECT 42 AS o_custkey, 7 AS amount")
                .replace(
                    "source: sales.mart.customers",
                    "source: SELECT 1 AS customer_id, 'EAST' AS region"));
    var query =
        query(
            """
            {"metrics":["orders.total_revenue"], "dimensions":["customers.region",
              {"expression":"COALESCE(customers.region, 'No customer')","alias":"inline_label"}],
             "extensions":["dimension-expressions"]}
            """);
    var compiled = compiler.compile(model, query, "trino");
    assertTrue(compiled.isSuccess(), compiled.getDiagnostics().toString());
    String sql = compiled.getValue().getSql().stripTrailing();
    try (var connection = java.sql.DriverManager.getConnection("jdbc:calcite:caseSensitive=false");
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql.substring(0, sql.length() - 1))) {
      assertTrue(rows.next());
      assertNull(rows.getString("region"));
      assertEquals("No customer", rows.getString("inline_label"));
      assertEquals(7, rows.getInt("total_revenue"));
      assertFalse(rows.next());
    }
    var explain = compiler.explain(model, query, "trino");
    assertTrue(explain.isSuccess());
    var types = new ObjectMapper().valueToTree(explain.getValue()).findValuesAsText("type");
    assertTrue(types.contains("ROW_DEDUPLICATION"));
  }

  @Test
  void explainsTheEffectiveWindowClauseInModelNames() throws Exception {
    var dialect = TrinoDialect.INSTANCE;
    String frame = " ROWS UNBOUNDED PRECEDING)";
    String specification = "(PARTITION BY region ORDER BY day_key, store_id" + frame;
    var semantic = dialect.parseExpression("SUM(amount) OVER " + specification, "metrics");
    var physical =
        dialect.parseExpression("SUM(c0) OVER (PARTITION BY p0 ORDER BY k0, k1" + frame, "metrics");
    var window =
        new SemanticPlan.WindowStep(
            "running_total", new BoundExpression(semantic, physical, Set.of()), "running_total");
    var plan =
        new SemanticPlan(
            List.of(),
            List.of(),
            List.of(),
            List.of(window),
            List.of(),
            null,
            null,
            List.of("running_total"));
    var output = SemanticCompilerImpl.explain(plan, load(retail()).index(), query("{}"), dialect);
    var node = (ExplainNode.Window) output.getInputs().get(0);
    assertEquals("OVER " + specification, node.getSpecification());
  }

  @Test
  void explainUsesTheSqlStrategyAndReportsModelNamesBeforeAliasing() throws Exception {
    OssieModel model = load(retail());
    ObjectMapper json = new ObjectMapper();
    String selection =
        "{\"dimensions\":[{\"field\":\"customers.region\",\"alias\":\"area\"}],"
            + "\"metrics\":[\"orders.total_revenue\"]";
    SemanticQuery lookup = query(selection + "}");
    var tree = json.valueToTree(compiler.explain(model, lookup, "trino").getValue());
    assertEquals("customers.customer_id", tree.findValue("keys").get(0).asText());
    assertEquals("customers.region", tree.findValue("groupingFields").get(0).asText());
    assertTrue(tree.findValuesAsText("type").contains("DIMENSION_LOOKUP"));
    assertFalse(tree.findValuesAsText("type").contains("ROW_DEDUPLICATION"));
    assertTrue(
        compiler.compile(model, lookup, "trino").getValue().getSql().contains("_lookup_key_"));
    SemanticQuery general =
        query(
            selection
                + ",\"filter\":\"orders.amount > 100 OR customers.customer_id IS NULL\","
                + "\"extensions\":[\"cross-dataset-filter\"]}");
    tree = json.valueToTree(compiler.explain(model, general, "trino").getValue());
    assertTrue(tree.findValuesAsText("type").contains("ROW_DEDUPLICATION"));
    assertFalse(tree.findValuesAsText("type").contains("DIMENSION_LOOKUP"));
    assertTrue(
        compiler
            .compile(model, general, "trino")
            .getValue()
            .getSql()
            .contains("ROW_NUMBER() OVER ()"));
  }

  @Test
  void rowDeduplicationExplainsTheHomeFieldsOfAComputedDimension() throws Exception {
    ObjectMapper json = new ObjectMapper();
    var model = load(retail());
    var selection =
        query(
            """
{"dimensions":[{"expression":"orders.amount + 1", "alias":"score"}, "customers.region"],
 "metrics":["orders.total_revenue"], "inner_join":["orders_to_customers"], "extensions":["dimension-expressions"]}
""");
    var explanation = compiler.explain(model, selection, "trino");
    assertTrue(explanation.isSuccess(), () -> explanation.getDiagnostics().get(0).getMessage());
    var fields = json.valueToTree(explanation.getValue()).findValue("fields");
    assertEquals(json.valueToTree(List.of("orders.customer_id", "orders.amount")), fields);
  }

  @Test
  void sharesOneSnapshotAcrossOperationsAndKeepsPerCallResultsIndependent() throws Exception {
    OssieModel model = load(retail());
    var index = model.index();
    var q =
        query(
            "{\"dimensions\":[{\"field\":\"customers.region\",\"alias\":\"area\"}],\"metrics\":[{\"metric\":\"orders.total_revenue\",\"alias\":\"revenue\"}]}");
    var expected = compiler.compile(model, q, "trino").getValue();
    assertEquals(
        List.of("area", "revenue"),
        expected.getColumns().stream().map(OutputColumn::getName).toList());
    assertEquals("customers.region", expected.getColumns().get(0).getMember());
    assertEquals("String", expected.getColumns().get(0).getDeclaredType());
    assertNull(expected.getColumns().get(1).getDeclaredType());
    var typed =
        load(
            retail()
                .replace("name: total_revenue", "name: total_revenue\n        datatype: Integer"));
    assertEquals(
        "Integer",
        compiler.compile(typed, q, "trino").getValue().getColumns().get(1).getDeclaredType());
    var bad = query("{\"metrics\":[\"missing\"]}");
    IntStream.range(0, 8)
        .parallel()
        .forEach(
            i -> {
              assertEquals(
                  expected.getSql(), compiler.compile(model, q, "trino").getValue().getSql());
              assertTrue(compiler.explain(model, q, "trino").isSuccess());
              assertTrue(
                  compiler
                      .listDimensions(model, List.of("orders.total_revenue"), "trino")
                      .isSuccess());
              assertEquals(
                  model.version(),
                  compiler.compile(model, bad, "trino").getMetadata().getOssieVersion());
              assertSame(index, model.index());
            });
  }

  @Test
  void distinguishesTheSearchLimitFromAnUnreachableDataset() throws Exception {
    var model = load(retail());
    var shortSearch = SemanticQueryCompiler.createWithPathSearchLimit(0);
    var q = query("{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\"]}");
    for (var result :
        List.of(
            shortSearch.compile(model, q, "trino"),
            shortSearch.explain(model, q, "trino"),
            shortSearch.listDimensions(model, List.of("orders.total_revenue"), "trino"))) {
      assertNull(result.getValue());
      assertEquals("E_PATH_SEARCH_LIMIT", result.getDiagnostics().get(0).getCode());
      assertTrue(result.getDiagnostics().get(0).getMessage().contains("higher"));
    }
    var retry = SemanticQueryCompiler.createWithPathSearchLimit(50000);
    assertEquals(
        compiler.compile(model, q, "trino").getValue().getSql(),
        retry.compile(model, q, "trino").getValue().getSql());
    var unreachable = load(retail().split("relationships:")[0]);
    assertEquals(
        "E_NO_PATH", retry.compile(unreachable, q, "trino").getDiagnostics().get(0).getCode());
    assertThrows(
        IllegalArgumentException.class, () -> SemanticQueryCompiler.createWithPathSearchLimit(-1));
  }

  @Test
  void explainsWhyNoMetricReachesADimension() throws Exception {
    // orders <- items -> products <- reviews, orders -> customers <- returns, and no path to stores
    var model =
        load(
            "{version: 0.2.0.dev0, name: shop, datasets: ["
                + String.join(
                    ", ",
                    countedDataset("orders", "customer_id", "parent_id"),
                    countedDataset("items", "order_id", "product_id"),
                    countedDataset("products"),
                    countedDataset("reviews", "product_id"),
                    countedDataset("customers"),
                    countedDataset("returns", "customer_id"),
                    countedDataset("stores"))
                + "], relationships: ["
                + String.join(
                    ", ",
                    manyToOne("order_parent", "orders", "parent_id", "orders"),
                    manyToOne("item_order", "items", "order_id", "orders"),
                    manyToOne("item_product", "items", "product_id", "products"),
                    manyToOne("review_product", "reviews", "product_id", "products"),
                    manyToOne("order_customer", "orders", "customer_id", "customers"),
                    manyToOne("return_customer", "returns", "customer_id", "customers"))
                + "], metrics: [{name: both, expression: {dialects: [{dialect: TRINO,"
                + " expression: 'COUNT(orders.id) + COUNT(items.id)'}]}}]}");

    assertReverseStep(model, "orders.n", "items.id", "orders", "item_order", "items");
    assertReverseStep(model, "both", "items.id", "orders", "item_order", "items");
    // The reverse step need not touch the home or the requested dataset.
    assertReverseStep(model, "orders.n", "products.id", "orders", "item_order", "items");
    assertReverseStep(model, "orders.n", "returns.id", "customers", "return_customer", "returns");
    // With several reverse steps, only the last many side reaches the dimension.
    assertReverseStep(model, "orders.n", "reviews.id", "products", "review_product", "reviews");

    assertEquals(
        "Cannot group orders.n by stores.id: no relationship path between orders and stores.",
        noPath(compiler, model, "{\"metrics\":[\"orders.n\"],\"dimensions\":[\"stores.id\"]}"));

    String reason =
        "joining orders to items through item_order could double count."
            + " Use a metric on items or another dimension.";
    assertEquals(
        "Cannot group orders.n by items.id: " + reason,
        noPath(
            compiler,
            model,
            "{\"metrics\":[\"orders.n\"],"
                + "\"dimensions\":[{\"field\":\"items.id\",\"alias\":\"x\"}]}"));
    assertEquals(
        "Cannot group orders.n by item: " + reason,
        noPath(
            compiler,
            model,
            "{\"metrics\":[\"orders.n\"],\"extensions\":[\"dimension-expressions\"],"
                + "\"dimensions\":[{\"expression\":\"ABS(items.id)\",\"alias\":\"item\"}]}"));
    // These aliases are distinct, but the second one gets a generated SQL column name.
    String aliases =
        """
        {"metrics":["orders.n"],"extensions":["dimension-expressions"],"dimensions":[
          {"expression":"ABS(orders.id)","alias":%s},{"expression":"ABS(items.id)","alias":%s}]}
        """;
    String plain = "\"item\"";
    String quoted = "\"\\\"Item\\\"\"";
    assertEquals(
        "Cannot group orders.n by \"Item\": " + reason,
        noPath(compiler, model, String.format(aliases, plain, quoted)));
    assertEquals(
        "Cannot group orders.n by item: " + reason,
        noPath(compiler, model, String.format(aliases, quoted, plain)));
  }

  @Test
  void explainingAMissingPathDoesNotUseTheSearchBudget() throws Exception {
    var model =
        load(
            "{version: 0.2.0.dev0, name: shop, datasets: ["
                + countedDataset("orders")
                + ", "
                + countedDataset("items", "order_id")
                + "], relationships: ["
                + manyToOne("item_order", "items", "order_id", "orders")
                + "]}");
    String json = "{\"metrics\":[\"orders.n\"],\"dimensions\":[\"items.id\"]}";
    assertEquals(
        noPath(compiler, model, json),
        noPath(SemanticQueryCompiler.createWithPathSearchLimit(0), model, json));
  }

  private void assertReverseStep(
      OssieModel model, String metric, String field, String one, String relationship, String many)
      throws Exception {
    String request = "{\"metrics\":[\"%s\"],\"dimensions\":[\"%s\"]}";
    assertEquals(
        String.format(
            "Cannot group %s by %s: joining %s to %s through %s could double count."
                + " Use a metric on %s or another dimension.",
            metric, field, one, many, relationship, many),
        noPath(compiler, model, String.format(request, metric, field)));
    var suggested =
        compiler.compile(model, query(String.format(request, many + ".n", field)), "trino");
    assertTrue(suggested.isSuccess(), () -> suggested.getDiagnostics().toString());
  }

  private static String noPath(SemanticQueryCompiler compiler, OssieModel model, String json)
      throws Exception {
    var compiled = compiler.compile(model, query(json), "trino").getDiagnostics();
    var explained = compiler.explain(model, query(json), "trino").getDiagnostics();
    assertEquals(1, compiled.size());
    assertEquals("E_NO_PATH", compiled.get(0).getCode(), compiled.get(0).getMessage());
    assertEquals("E_NO_PATH", explained.get(0).getCode(), explained.get(0).getMessage());
    assertEquals(compiled.get(0).getMessage(), explained.get(0).getMessage());
    return compiled.get(0).getMessage();
  }

  private static String countedDataset(String name, String... keys) {
    StringBuilder fields = new StringBuilder(member("id", "id"));
    for (String key : keys) {
      fields.append(", ").append(member(key, key));
    }
    return String.format(
        "{name: %s, source: shop.mart.%s, primary_key: [id], fields: [%s], metrics: [%s]}",
        name, name, fields, member("n", "COUNT(id)"));
  }

  private static String member(String name, String expression) {
    return String.format(
        "{name: %s, expression: {dialects: [{dialect: TRINO, expression: %s}]}}", name, expression);
  }

  private static String manyToOne(String name, String from, String key, String to) {
    return String.format(
        "{name: %s, from: %s, to: %s, from_columns: [%s], to_columns: [id]}", name, from, to, key);
  }

  @Test
  void bindsDiscoveryToTheRequestedDialectAndItsMetricHome() throws Exception {
    var both =
        retail()
                .replace(
                    "dialect: TRINO\n              expression: customer_id",
                    "dialect: SPARK\n"
                        + "              expression: customer_id\n"
                        + "            - dialect: TRINO\n"
                        + "              expression: customer_id")
            + """
              metrics:
                - name: sales
                  expression:
                    dialects:
                      - {dialect: TRINO, expression: 'SUM(orders.amount)'}
                      - {dialect: SPARK, expression: 'SUM(returns.customer_id)'}
              """;
    var model = load(both);
    var spark = new SemanticCompilerImpl(10000, SparkDialect.INSTANCE);
    var metrics = List.of("sales");
    assertEquals(
        "E_UNSUPPORTED_DIALECT",
        compiler.listDimensions(model, metrics, "spark").getDiagnostics().get(0).getCode());
    var trino = compiler.listDimensions(model, metrics, "trino").getValue();
    assertTrue(trino.stream().anyMatch(c -> c.getDataset().equals("orders")));
    var candidates = spark.listDimensions(model, metrics, "spark").getValue();
    assertTrue(candidates.stream().anyMatch(c -> c.getDataset().equals("returns")));
    assertFalse(candidates.stream().anyMatch(c -> c.getDataset().equals("orders")));
    assertFalse(candidates.stream().anyMatch(c -> c.getField().name().equals("region")));
  }

  @Test
  void distinguishesStructuralErrorsFromTheFirstReferencedBindingError() throws Exception {
    var model =
        load(
            retail()
                + """
metrics:
  - name: bad
    expression: {dialects: [{dialect: TRINO, expression: 'SUM(amount)'}]}
  - name: duplicate
    expression: {dialects: [{dialect: TRINO, expression: '1'}, {dialect: TRINO, expression: '2'}]}
  - name: missing_expr
    expression: {dialects: [{dialect: SPARK, expression: '1'}]}
  - name: malformed
    expression: {dialects: [{dialect: TRINO, expression: '1 +'}]}
  - name: malformed2
    expression: {dialects: [{dialect: TRINO, expression: '1 +'}]}
""");
    for (String[] example :
        List.of(
            new String[] {"bad,unknown", "E_NAME_NOT_FOUND", "unknown"},
            new String[] {"duplicate,missing_expr", "E_MISSING_EXPRESSION", "missing_expr"},
            new String[] {"missing_expr,duplicate", "E_MISSING_EXPRESSION", "missing_expr"},
            new String[] {"malformed,malformed2", "E_INVALID_EXPRESSION", "malformed"},
            new String[] {"malformed2,malformed", "E_INVALID_EXPRESSION", "malformed2"})) {
      var q =
          query(
              new ObjectMapper()
                  .createObjectNode()
                  .set("metrics", new ObjectMapper().valueToTree(example[0].split(",")))
                  .toString());
      for (var result :
          List.of(compiler.compile(model, q, "trino"), compiler.explain(model, q, "trino"))) {
        assertEquals(example[1], result.getDiagnostics().get(0).getCode());
        assertEquals(example[2], result.getDiagnostics().get(0).getMember());
      }
    }
    var invalid =
        OssieModel.parse(retail().replace("primary_key: [order_id]", "primary_key: [unknown_key]"));
    assertNull(invalid.getValue());
    assertEquals("E_INVALID_MODEL", invalid.getDiagnostics().get(0).getCode());
    assertEquals("orders.unknown_key", invalid.getDiagnostics().get(0).getMember());
    var q = query("{\"metrics\":[\"unknown\"]}");
    assertEquals(
        "E_UNSUPPORTED_DIALECT",
        compiler.compile(model, q, "spark").getDiagnostics().get(0).getCode());
  }
}
