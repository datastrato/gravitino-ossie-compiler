/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import static com.datastrato.gravitino.semantic.compiler.internal.TestModels.load;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.internal.planning.PathFinder;
import com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks.StarRocksDialect;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Exercises the internal adapter without registering it as a production API or CLI target. */
class TestStarRocksAdapterPlanning {
  private final SemanticQueryCompiler adapter =
      TestCompilerFactory.create(PathFinder.DEFAULT_BUDGET, StarRocksDialect.INSTANCE);

  private String modelText() throws Exception {
    try (var input = getClass().getResourceAsStream("/golden/fixtures/retail/model.yaml")) {
      return new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("TRINO", "STARROCKS");
    }
  }

  private SemanticQuery query(String text) throws Exception {
    return SemanticQuery.fromJson(new ObjectMapper().readTree(text));
  }

  @Test
  void defaultCompilerStillExposesOnlyTrino() throws Exception {
    var production = SemanticQueryCompiler.create();
    assertEquals(List.of("TRINO"), production.listDialects());
    var request = query("{\"metrics\":[\"orders.total_revenue\"]}");
    var result = production.compile(load(modelText()), request, "starrocks");
    assertFalse(result.isSuccess());
    assertEquals("E_UNSUPPORTED_DIALECT", result.getDiagnostics().get(0).getCode());
  }

  @Test
  void injectedAdapterBindsAndRendersMultiFactPlanning() throws Exception {
    var model = load(modelText());
    var request =
        query(
            "{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\",\"returns.total_returns\"]}");
    var result = adapter.compile(model, request, "starrocks");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertTrue(sql.contains("UNION ALL"), sql);
    assertTrue(sql.contains("`customers`"), sql);
    assertFalse(sql.contains("LATERAL"), sql);
    assertTrue(adapter.explain(model, request, "starrocks").isSuccess());
    var dimensions =
        adapter.listDimensions(
            model, List.of("orders.total_revenue", "returns.total_returns"), "starrocks");
    assertTrue(dimensions.isSuccess(), dimensions.getDiagnostics().toString());
    assertTrue(dimensions.getValue().stream().anyMatch(d -> d.getDataset().equals("customers")));
  }

  @Test
  void sharedGuardChecksRemainCompileOnlyWithNativeAdapter() throws Exception {
    var model =
        load(
            modelText()
                .replace("expression: amount", "expression: 'RANDOM(1) + 100 / (amount - 100)'")
                .replace("SUM(amount)", "SUM(amount) FILTER (WHERE source.amount <> 100)"));
    var request =
        query("{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\"]}");
    var result = adapter.compile(model, request, "starrocks");
    assertFalse(result.isSuccess());
    assertEquals("E_SQL_GENERATION", result.getDiagnostics().get(0).getCode());
    assertTrue(adapter.explain(model, request, "starrocks").isSuccess());
    assertTrue(
        adapter.listDimensions(model, List.of("orders.total_revenue"), "starrocks").isSuccess());
  }

  @Test
  void nativeAdapterAcceptsUnconditionalSamplesAndZeroArgumentUdfs() throws Exception {
    for (String field : List.of("RANDOM(1)", "deployment_scalar()")) {
      var model =
          load(
              modelText()
                  .replace("expression: amount", "expression: '" + field + "'")
                  .replace("SUM(amount)", "SUM(IF(amount = 0, 1, 0))"));
      // The IF condition is unconditional, so the sampled value is safe to evaluate eagerly.
      var request = query("{\"metrics\":[\"orders.total_revenue\"]}");
      var result = adapter.compile(model, request, "starrocks");
      assertTrue(result.isSuccess(), field + result.getDiagnostics());
      assertTrue(adapter.explain(model, request, "starrocks").isSuccess());
      assertTrue(
          adapter.listDimensions(model, List.of("orders.total_revenue"), "starrocks").isSuccess());
    }
  }

  @Test
  void uuidV7AggregatesShareOneSample() throws Exception {
    var request = query("{\"metrics\":[\"orders.total_revenue\"]}");
    for (String function : List.of("UUID_V7", "UUID_V7_NUMERIC")) {
      var model =
          load(
              modelText()
                  .replace("expression: amount\n", "expression: " + function + "()\n")
                  .replace(
                      "expression: SUM(amount)",
                      "expression: CASE WHEN MIN(amount) = MAX(amount) THEN 1 ELSE 0 END"));
      var result = adapter.compile(model, request, "starrocks");
      assertTrue(result.isSuccess(), result.getDiagnostics().toString());
      String sql = result.getValue().getSql();
      assertEquals(1L, Pattern.compile(function + "`?\\s*\\(").matcher(sql).results().count(), sql);
    }
  }

  @Test
  void nativeExpressionsRenderThroughCompile() throws Exception {
    var request = query("{\"metrics\":[\"orders.total_revenue\"]}");
    for (String expression :
        List.of(
            "MAX(EXTRACT(YEAR FROM DATE '2026-01-01'))",
            "MAX(CAST(amount AS string))",
            "MAX(CAST(amount AS LargeInt))",
            "MAX(CAST(amount AS JSON))",
            "ARRAY_AGG(amount ORDER BY amount) FILTER (WHERE amount IN (1, 2))")) {
      var model = load(modelText().replace("SUM(amount)", expression));
      var result = adapter.compile(model, request, "starrocks");
      assertTrue(result.isSuccess(), expression + ": " + result.getDiagnostics());
    }
    for (String filter :
        List.of(
            "orders.amount DIV 10 IN (1, 2)",
            "orders.amount DIV 10 NOT IN (1, 2)",
            "CAST(orders.amount DIV 10 AS STRING) NOT IN ('1', '2')",
            "EXTRACT(YEAR FROM DATE '2026-01-01') = 2026")) {
      var result =
          adapter.compile(
              load(modelText()),
              query("{\"metrics\":[\"orders.total_revenue\"],\"filter\":\"" + filter + "\"}"),
              "starrocks");
      assertTrue(result.isSuccess(), filter + ": " + result.getDiagnostics());
    }
  }

  @Test
  void extractPreservesStarRocksCalendarUnits() throws Exception {
    for (String unit :
        List.of(
            "YEAR",
            "DAYOFYEAR",
            "DAYOFWEEK",
            "DAYOFMONTH",
            "WEEKDAY",
            "WEEKOFYEAR",
            "YEARWEEK",
            "DAYOFWEEK_ISO")) {
      String extract = "EXTRACT(" + unit + " FROM DATE '2026-01-01')";
      var model = load(modelText().replace("SUM(amount)", "MAX(" + extract + ")"));
      var request =
          query("{\"metrics\":[\"orders.total_revenue\"],\"filter\":\"" + extract + " > 0\"}");
      var result = adapter.compile(model, request, "starrocks");
      assertTrue(result.isSuccess(), result.getDiagnostics().toString());
      String sql = result.getValue().getSql();
      assertEquals(
          2L,
          Pattern.compile("EXTRACT\\(" + unit + "\\s+FROM").matcher(sql).results().count(),
          sql);
    }
  }

  @Test
  void jsonArrowBindsItsLeftOperandInFiltersAndJoinedMetrics() throws Exception {
    var model =
        load(
            modelText()
                .replace(
                    "      - name: amount",
                    "      - name: payload\n"
                        + "        expression: {dialects: [{dialect: STARROCKS, expression:"
                        + " 'PARSE_JSON(raw_json)'}]}\n"
                        + "      - name: amount")
                .replace("SUM(amount)", "SUM(JSON_LENGTH(payload -> 'items'))"));
    for (String json :
        List.of(
            "{\"metrics\":[\"orders.total_revenue\"],\"filter\":\"JSON_LENGTH(orders.payload ->"
                + " 'items') > 0\"}",
            "{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\"]}")) {
      var result = adapter.compile(model, query(json), "starrocks");
      assertTrue(result.isSuccess(), result.getDiagnostics().toString());
      String sql = result.getValue().getSql();
      assertFalse(sql.contains("__ossie_reference_"), sql);
      assertTrue(sql.contains("raw_json") && sql.contains("-> 'items'"), sql);
      if (json.contains("dimensions")) {
        assertTrue(
            sql.contains("SELECT `orders`.`raw_json`") || sql.contains(", `orders`.`raw_json`"),
            sql);
      }
    }
  }

  @Test
  void nativeTimestampArithmeticPreservesMillisecondUnit() throws Exception {
    var request = query("{\"metrics\":[\"orders.total_revenue\"]}");
    for (String formula :
        List.of(
            "MAX(TIMESTAMPDIFF(MILLISECOND, source.start_ts, source.end_ts))",
            "MAX(TIMESTAMPADD(millisecond, 1, source.created_at))")) {
      var result =
          adapter.compile(load(modelText().replace("SUM(amount)", formula)), request, "starrocks");
      assertTrue(result.isSuccess(), result.getDiagnostics().toString());
      String sql = result.getValue().getSql();
      assertTrue(
          Pattern.compile(
                  "TIMESTAMP(?:ADD|DIFF)\\s*\\(\\s*MILLISECOND\\s*,", Pattern.CASE_INSENSITIVE)
              .matcher(sql)
              .find(),
          sql);
    }
  }

  @Test
  void convertAndCastPreserveNativeTypeKeywords() throws Exception {
    var request = query("{\"metrics\":[\"orders.total_revenue\"]}");
    for (String formula :
        List.of(
            "MAX(CONVERT(amount, STRING))",
            "SUM(CAST(amount AS SIGNED))",
            "MAX(CAST(amount AS text))")) {
      var model = load(modelText().replace("SUM(amount)", formula));
      var result = adapter.compile(model, request, "starrocks");
      assertTrue(result.isSuccess(), formula + ": " + result.getDiagnostics());
      String sql = result.getValue().getSql();
      assertTrue(
          Pattern.compile("(?:AS|,)\\s*(?:STRING|SIGNED|TEXT)\\s*\\)", Pattern.CASE_INSENSITIVE)
              .matcher(sql)
              .find(),
          sql);
      assertTrue(adapter.explain(model, request, "starrocks").isSuccess());
      assertTrue(
          adapter.listDimensions(model, List.of("orders.total_revenue"), "starrocks").isSuccess());
    }
  }

  @Test
  void nativeMapLambdaKeepsBothValuesInTheBody() throws Exception {
    var request = query("{\"metrics\":[\"orders.total_revenue\"]}");
    var model =
        load(
            modelText()
                .replace(
                    "SUM(amount)", "SUM(MAP_SIZE(MAP_APPLY((k,v) -> (k, v DIV 2), source.m)))"));
    var result = adapter.compile(model, request, "starrocks");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertTrue(
        Pattern.compile("->\\(k,\\(*vDIV\\(*2\\)+,orders\\.m\\)")
            .matcher(sql.replace("`", "").replaceAll("\\s+", ""))
            .find(),
        sql);

    var empty =
        load(modelText().replace("SUM(amount)", "SUM(MAP_SIZE(MAP_APPLY((k,v) -> (), source.m)))"));
    var invalid = adapter.compile(empty, request, "starrocks");
    assertFalse(invalid.isSuccess());
    assertEquals("E_INVALID_EXPRESSION", invalid.getDiagnostics().get(0).getCode());
  }

  @Test
  void nativeCaseAndLogicalOperatorsExposeConditionalOperands() throws Exception {
    String model =
        modelText().replace("expression: amount\n", "expression: 'RAND(1) + RAISE_ERROR(0)'\n");
    var request = query("{\"metrics\":[\"orders.total_revenue\"]}");
    for (String value :
        List.of(
            "CASE WHEN source.amount DIV 2 = 0 THEN amount ELSE 0 END",
            "CASE source.amount DIV 2 WHEN 0 THEN amount ELSE 0 END",
            "CASE WHEN source.amount DIV 2 = 0 AND amount = 0 THEN 1 ELSE 0 END",
            "CASE WHEN source.amount DIV 2 = 0 OR amount = 0 THEN 1 ELSE 0 END",
            "CASE WHEN source.amount DIV 2 = 0 THEN 1 WHEN amount = 0 THEN 2 ELSE 0 END")) {
      var result =
          adapter.compile(
              load(model.replace("SUM(amount)", "SUM(" + value + ")")), request, "starrocks");
      assertFalse(result.isSuccess(), value);
      assertEquals("E_SQL_GENERATION", result.getDiagnostics().get(0).getCode());
      assertTrue(result.getDiagnostics().get(0).getMessage().contains("caller guards"), value);
    }
    for (String value :
        List.of(
            "CASE WHEN amount DIV 2 = 0 THEN 1 END",
            "CASE amount DIV 2 WHEN 0 THEN 1 ELSE 0 END",
            "CASE WHEN amount DIV 2 = 0 AND source.amount > 0 THEN 1 ELSE 0 END")) {
      var result =
          adapter.compile(
              load(model.replace("SUM(amount)", "SUM(" + value + ")")), request, "starrocks");
      assertTrue(result.isSuccess(), value + ": " + result.getDiagnostics());
    }
  }

  @Test
  void volatileArrayFilterDoesNotRequireLateralForEmptyInput() throws Exception {
    var request =
        query(
            "{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\",\"returns.total_returns\"]}");
    for (String aggregate :
        List.of("ARRAY_AGG(amount)", "ARRAY_AGG_DISTINCT(amount ORDER BY amount)")) {
      var model =
          load(modelText().replace("SUM(amount)", aggregate + " FILTER (WHERE RAND() < 0.5)"));
      var result = adapter.compile(model, request, "starrocks");
      assertTrue(result.isSuccess(), result.getDiagnostics().toString());
      assertTrue(result.getValue().getSql().contains("ARRAY_FILTER"), result.getValue().getSql());
      assertFalse(result.getValue().getSql().contains("LATERAL"), result.getValue().getSql());
    }
  }

  @Test
  void complexCastsKeepNestedNativeTypeKeywords() throws Exception {
    var request = query("{\"metrics\":[\"orders.total_revenue\"]}");
    for (String type : List.of("MAP<STRING, INT>", "MAP<INT, LARGEINT>", "MAP<INT, ARRAY<JSON>>")) {
      var model =
          load(modelText().replace("SUM(amount)", "SUM(MAP_SIZE(CAST(source.m AS " + type + ")))"));
      var result = adapter.compile(model, request, "starrocks");
      assertTrue(result.isSuccess(), type + ": " + result.getDiagnostics());
      String sql = result.getValue().getSql();
      assertTrue(sql.contains(type), sql);
    }
  }

  @Test
  void nativeWindowInFilterIsRejectedByBinding() throws Exception {
    var model = load(modelText());
    var request =
        query(
            "{\"metrics\":[\"orders.total_revenue\"],"
                + "\"filter\":\"ROW_NUMBER() OVER (ORDER BY orders.amount DIV 2) = 1\"}");
    assertEquals(
        "E_WINDOW_IN_WHERE",
        adapter.explain(model, request, "starrocks").getDiagnostics().get(0).getCode());
    assertEquals(
        "E_WINDOW_IN_WHERE",
        adapter.compile(model, request, "starrocks").getDiagnostics().get(0).getCode());
  }

  @Test
  void nativeIfKeepsTheConditionUnconditional() throws Exception {
    String model = modelText().replace("expression: amount\n", "expression: 'RAND(1)'\n");
    var request = query("{\"metrics\":[\"orders.total_revenue\"]}");
    var condition = load(model.replace("SUM(amount)", "SUM(IF(amount = 0, 1, 0) DIV 2)"));
    var result = adapter.compile(condition, request, "starrocks");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());

    var branch = load(model.replace("SUM(amount)", "SUM(IF(source.amount = 0, amount, 0) DIV 2)"));
    var guarded = adapter.compile(branch, request, "starrocks");
    assertEquals("E_SQL_GENERATION", guarded.getDiagnostics().get(0).getCode());
    assertTrue(guarded.getDiagnostics().get(0).getMessage().contains("caller guards"));
  }

  @Test
  void arrayFilterCannotSupplyModelMetricHome() throws Exception {
    var model =
        load(
            modelText()
                + "metrics:\n"
                + "  - name: filtered_array\n"
                + "    expression:\n"
                + "      dialects:\n"
                + "        - dialect: STARROCKS\n"
                + "          expression: 'ARRAY_AGG(1) FILTER (WHERE orders.amount > 0)'\n");
    var request = query("{\"metrics\":[\"filtered_array\"]}");
    for (var result :
        List.of(
            adapter.compile(model, request, "starrocks"),
            adapter.explain(model, request, "starrocks"),
            adapter.listDimensions(model, List.of("filtered_array"), "starrocks"))) {
      assertEquals("E_AMBIGUOUS_MEASURE_GRAIN", result.getDiagnostics().get(0).getCode());
    }
  }

  @Test
  void nativeFieldExpressionsBindPhysicalOperands() throws Exception {
    var model =
        load(
            modelText()
                .replace(
                    "expression: amount\n", "expression: \"IF(amount <=> NULL, 0, amount)\"\n"));
    var result =
        adapter.compile(model, query("{\"metrics\":[\"orders.total_revenue\"]}"), "starrocks");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertTrue(sql.contains("`IF`("), sql);
    assertTrue(sql.contains("<=>"), sql);
    assertTrue(sql.contains("`orders`.`amount`"), sql);
  }

  @Test
  void digitLeadingSourceColumnBindsWithOrWithoutQuotes() throws Exception {
    var single = query("{\"metrics\":[\"orders.total_revenue\"]}");
    var joined =
        query("{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\"]}");
    var direct = modelText().replace("SUM(amount)", "MAX(source.COLUMN)");
    var field = modelText().replace("expression: amount\n", "expression: source.COLUMN\n");
    var directSql =
        adapter.compile(load(direct.replace("COLUMN", "`7d_amount`")), single, "starrocks");
    var joinedSql =
        adapter.compile(load(field.replace("COLUMN", "`7d_amount`")), joined, "starrocks");
    var unquotedDirect =
        adapter.compile(load(direct.replace("COLUMN", "7d_amount")), single, "starrocks");
    var unquotedJoined =
        adapter.compile(load(field.replace("COLUMN", "7d_amount")), joined, "starrocks");

    assertTrue(directSql.isSuccess(), directSql.getDiagnostics().toString());
    assertTrue(joinedSql.isSuccess(), joinedSql.getDiagnostics().toString());
    assertTrue(unquotedDirect.isSuccess(), unquotedDirect.getDiagnostics().toString());
    assertTrue(unquotedJoined.isSuccess(), unquotedJoined.getDiagnostics().toString());
    assertEquals(directSql.getValue().getSql(), unquotedDirect.getValue().getSql());
    String sql = unquotedJoined.getValue().getSql();
    assertEquals(joinedSql.getValue().getSql(), sql);
    assertTrue(sql.contains("`orders`.`7d_amount`"), sql);
    assertFalse(sql.contains("`orders`.`source`"), sql);
  }

  @Test
  void digitLeadingFieldPreservesQuotedSourceColumn() throws Exception {
    String model =
        modelText()
            .replace(
                "source: sales.mart.orders",
                "source: SELECT 3 AS `7d_amount`, named_struct('7d_amount', 55) AS `source`");
    var request = query("{\"metrics\":[\"orders.total_revenue\"]}");
    for (String expression : List.of("`source`.7d_amount", "`source`.`7d_amount`")) {
      String sql = compileAmountField(model, request, expression);
      assertTrue(sql.contains("`orders`.`source`.`7d_amount`"), sql);
      assertFalse(sql.contains("`orders`.`7d_amount`"), sql);
    }

    String sql = compileAmountField(model, request, "source.7d_amount");
    assertTrue(sql.contains("`orders`.`7d_amount`"), sql);
    assertFalse(sql.contains("`orders`.`source`.`7d_amount`"), sql);
  }

  private String compileAmountField(String model, SemanticQuery request, String expression)
      throws Exception {
    var result =
        adapter.compile(
            load(model.replace("expression: amount\n", "expression: '" + expression + "'\n")),
            request,
            "starrocks");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    return result.getValue().getSql();
  }

  @Test
  void nativeAggregateCatalogParticipatesInBinding() throws Exception {
    var model = load(modelText().replace("SUM(amount)", "NDV(amount)"));
    var result =
        adapter.compile(model, query("{\"metrics\":[\"orders.total_revenue\"]}"), "starrocks");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    assertTrue(result.getValue().getSql().contains("NDV"), result.getValue().getSql());
  }
}
