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
  void nativeAggregateCatalogParticipatesInBinding() throws Exception {
    var model = load(modelText().replace("SUM(amount)", "NDV(amount)"));
    var result =
        adapter.compile(model, query("{\"metrics\":[\"orders.total_revenue\"]}"), "starrocks");
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    assertTrue(result.getValue().getSql().contains("NDV"), result.getValue().getSql());
  }
}
