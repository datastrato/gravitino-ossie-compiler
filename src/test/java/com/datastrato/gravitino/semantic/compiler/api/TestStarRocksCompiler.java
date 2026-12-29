/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import static com.datastrato.gravitino.semantic.compiler.internal.TestModels.load;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class TestStarRocksCompiler {
  private final SemanticQueryCompiler compiler = SemanticQueryCompiler.create();

  private OssieModel model() throws Exception {
    try (var input = getClass().getResourceAsStream("/golden/fixtures/retail/model.yaml")) {
      return load(
          new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("TRINO", "STARROCKS"));
    }
  }

  private SemanticQuery query(String json) throws Exception {
    return SemanticQuery.fromJson(new ObjectMapper().readTree(json));
  }

  @Test
  void publicApiIncludesStarRocksAndPreservesTrino() {
    assertEquals(List.of("POSTGRES", "STARROCKS", "TRINO"), compiler.listDialects());
  }

  @Test
  void compilesMultiFactAndExplainsAndDiscoversSharedDimensions() throws Exception {
    var query =
        query(
            """
        {"dimensions":["customers.region"],
         "metrics":["orders.total_revenue","returns.total_returns"]}
        """);
    var result = compiler.compile(model(), query, "StArRoCkS");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    assertTrue(result.getValue().getSql().contains("UNION ALL"), result.getValue().getSql());
    assertTrue(result.getValue().getSql().contains("`orders`"));
    assertTrue(compiler.explain(model(), query, "starrocks").isSuccess());
    var dimensions =
        compiler.listDimensions(
            model(), List.of("orders.total_revenue", "returns.total_returns"), "starrocks");
    assertTrue(dimensions.isSuccess(), dimensions.getDiagnostics().toString());
    assertTrue(dimensions.getValue().stream().anyMatch(d -> d.getDataset().equals("customers")));
  }

  @Test
  void paginationUsesLimitAndOffsetIncludingOffsetOnly() throws Exception {
    for (String suffix : List.of(",\"limit\":2,\"offset\":1", ",\"offset\":1", ",\"limit\":0")) {
      var result =
          compiler.compile(
              model(),
              query("{\"metrics\":[\"orders.total_revenue\"]" + suffix + "}"),
              "starrocks");
      assertTrue(result.isSuccess(), result.getDiagnostics().toString());
      String sql = result.getValue().getSql();
      assertTrue(sql.contains("LIMIT"), sql);
      if (suffix.contains("offset")) {
        assertTrue(sql.contains("OFFSET 1"), sql);
      }
      if (suffix.equals(",\"offset\":1")) {
        assertTrue(sql.contains("LIMIT 9223372036854775806 OFFSET 1"), sql);
      }
    }
  }

  @Test
  void paginationLeavesRoomForTheOffsetInTheEngineCounter() throws Exception {
    var request =
        query(
            """
        {"metrics":["orders.total_revenue"],"limit":9223372036854775807,"offset":1}
        """);
    var result = compiler.compile(model(), request, "starrocks");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    assertTrue(result.getValue().getSql().contains("LIMIT 9223372036854775806 OFFSET 1"));
  }

  @TestFactory
  Stream<DynamicTest> executionCasesCompileWithoutLateral() throws Exception {
    var json = new ObjectMapper();
    String yaml;
    try (var input =
        getClass().getResourceAsStream("/golden/fixtures/starrocks-retail/model.yaml")) {
      yaml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
    var model = load(yaml);
    JsonNode cases;
    try (var input =
        getClass().getResourceAsStream("/golden/fixtures/starrocks-retail/acceptance.json")) {
      cases = json.readTree(input);
    }
    return StreamSupport.stream(cases.spliterator(), false)
        .map(
            c ->
                DynamicTest.dynamicTest(
                    c.get("name").asText(),
                    () -> {
                      var query = SemanticQuery.fromJson(c.get("query"));
                      var compiled = compiler.compile(model, query, "starrocks");
                      assertTrue(compiled.isSuccess(), compiled.getDiagnostics().toString());
                      assertFalse(
                          compiled.getValue().getSql().contains("LATERAL"),
                          compiled.getValue().getSql());
                      var explanation = compiler.explain(model, query, "starrocks");
                      assertTrue(explanation.isSuccess(), explanation.getDiagnostics().toString());
                    }));
  }

  @Test
  void diagnosticsRemainStructured() throws Exception {
    var missing =
        compiler.compile(model(), query("{\"metrics\":[\"orders.unknown\"]}"), "starrocks");
    assertEquals("E_NAME_NOT_FOUND", missing.getDiagnostics().get(0).getCode());
    var unsupported =
        compiler.compile(
            model(),
            query(
                "{\"metrics\":[\"orders.total_revenue\"],\"filter\":\"deployment_udf(orders.amount)"
                    + " > 0.5\"}"),
            "starrocks");
    assertEquals("E_INVALID_EXPRESSION", unsupported.getDiagnostics().get(0).getCode());
    var noStarRocks =
        load(
            """
        version: 0.2.0.dev0
        name: example
        datasets:
          - name: orders
            source: orders
            fields:
              - name: amount
                expression: {dialects: [{dialect: TRINO, expression: amount}]}
            metrics:
              - name: total
                expression: {dialects: [{dialect: TRINO, expression: 'SUM(amount)'}]}
        """);
    var result =
        compiler.compile(noStarRocks, query("{\"metrics\":[\"orders.total\"]}"), "starrocks");
    assertEquals("E_MISSING_EXPRESSION", result.getDiagnostics().get(0).getCode());
  }

  @Test
  void modelDeclaredAggregatesAndScalarFieldsAreNotBlockedByTheBuiltinCatalog() throws Exception {
    String yaml;
    try (var input = getClass().getResourceAsStream("/golden/fixtures/retail/model.yaml")) {
      yaml =
          new String(input.readAllBytes(), StandardCharsets.UTF_8)
              .replace("TRINO", "STARROCKS")
              .replace("expression: amount\n", "expression: deployment_scalar(amount)\n")
              .replace("SUM(amount)", "deployment_sum(amount)");
    }
    yaml +=
        """
        custom_extensions:
          - vendor_name: GRAVITINO
            data: '{"aggregate_functions":{"STARROCKS":["deployment_sum"]}}'
        """;
    var compiled =
        compiler.compile(
            load(yaml), query("{\"metrics\":[\"orders.total_revenue\"]}"), "starrocks");
    assertTrue(compiled.isSuccess(), compiled.getDiagnostics().toString());
    assertTrue(compiled.getValue().getSql().toLowerCase().contains("deployment_sum"));
    assertTrue(compiled.getValue().getSql().toLowerCase().contains("deployment_scalar"));
    assertFalse(compiled.getValue().getSql().contains("TRY("));
  }

  @Test
  void nativeMultiFactAggregatesUseUncorrelatedEmptyInputs() throws Exception {
    String yaml;
    try (var input =
        getClass().getResourceAsStream("/golden/fixtures/starrocks-retail/model.yaml")) {
      yaml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
    var request =
        query(
            """
        {"dimensions":["customers.region"],
         "metrics":["orders.distinct_customers","returns.total_returns"]}
        """);
    var compiled = compiler.compile(load(yaml), request, "starrocks");
    assertTrue(compiled.isSuccess(), compiled.getDiagnostics().toString());
    assertFalse(compiled.getValue().getSql().contains("LATERAL"), compiled.getValue().getSql());
  }

  @Test
  void functionFilterKeepsRowDeduplication() throws Exception {
    var query =
        query(
            """
        {"dimensions":["customers.region"],"metrics":["orders.total_revenue"],
         "filter":"ABS(orders.amount) >= 100"}
        """);
    var result = compiler.compile(model(), query, "starrocks");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    assertTrue(
        result.getValue().getSql().contains("ROW_NUMBER() OVER"), result.getValue().getSql());
  }
}
