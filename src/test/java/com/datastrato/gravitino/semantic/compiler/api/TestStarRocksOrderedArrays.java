/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import static com.datastrato.gravitino.semantic.compiler.internal.TestModels.load;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks.StarRocksDialect;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import org.junit.jupiter.api.Test;

class TestStarRocksOrderedArrays {
  @Test
  void orderedDistinctFiltersCompileThroughBindingAndMultiFactPlanning() throws Exception {
    String yaml;
    try (var input = getClass().getResourceAsStream("/golden/fixtures/retail/model.yaml")) {
      yaml = new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("TRINO", "STARROCKS");
    }
    var compiler = new SemanticCompilerImpl(10000, StarRocksDialect.INSTANCE);
    for (String expression :
        List.of(
            "ARRAY_AGG_DISTINCT(amount ORDER BY amount ASC NULLS FIRST) FILTER (WHERE amount IS"
                + " NULL OR amount > 100)",
            "ARRAY_AGG(DISTINCT amount ORDER BY amount DESC NULLS LAST) FILTER (WHERE FALSE)",
            "ARRAY_AGG_DISTINCT(amount ORDER BY amount DESC NULLS FIRST) FILTER (WHERE NULL)",
            "ARRAY_AGG_DISTINCT(amount DIV 2 ORDER BY source.order_id DESC, amount ASC) FILTER"
                + " (WHERE amount > 0)",
            "ARRAY_AGG_DISTINCT(RAND() ORDER BY amount DESC) FILTER (WHERE amount > 0)")) {
      var model = load(yaml.replaceFirst("SUM\\(amount\\)", Matcher.quoteReplacement(expression)));
      for (String query :
          List.of(
              "{\"metrics\":[\"orders.total_revenue\"]}",
              "{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\",\"returns.total_returns\"]}")) {
        var result =
            compiler.compile(
                model, SemanticQuery.fromJson(new ObjectMapper().readTree(query)), "starrocks");
        assertTrue(result.isSuccess(), expression + ": " + result.getDiagnostics());
        String sql = result.getValue().getSql();
        assertTrue(sql.contains("ORDER BY"), sql);
        assertTrue(sql.contains("ARRAY_POSITION"), sql);
        assertFalse(sql.contains("ARRAY_DISTINCT("), sql);
        assertFalse(sql.contains("FILTER (WHERE"), sql);
        assertFalse(sql.contains("LATERAL"), sql);
      }
    }
  }
}
