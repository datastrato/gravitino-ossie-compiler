/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.junit.jupiter.api.Test;

class TestDialectRewrites {
  private final Dialect dialect = new RestrictedTrinoDialect();

  @Test
  void rejectsQualifiedAggregateWhoseNullBehaviorIsUnknown() {
    SqlNode custom = dialect.parseExpression("custom.count(v) FILTER (WHERE v > 0)", "metrics");
    assertEquals(
        "E_SQL_GENERATION",
        assertThrows(DialectException.class, () -> DialectRewrites.aggregates(dialect, custom))
            .getCode());
  }

  @Test
  void rejectsNonCountStarRatherThanInventingAnArgument() {
    for (String name : java.util.List.of("SUM", "AVG", "MIN", "MAX")) {
      SqlNode expression = dialect.parseExpression(name + "(*) FILTER (WHERE v > 0)", "metrics");
      assertEquals(
          "E_SQL_GENERATION",
          assertThrows(
                  DialectException.class, () -> DialectRewrites.aggregates(dialect, expression))
              .getCode());
    }
  }

  @Test
  void descendingNullPlacement() {
    SqlNode key = dialect.parseExpression("k", "test");
    SqlNodeList sort = new SqlNodeList(POS);
    DialectRewrites.sort(dialect, sort, key, true, null);
    assertTrue(dialect.render(sort.get(0)).contains("THEN 0 ELSE 1"), dialect.render(sort.get(0)));
    assertEquals("k DESC", dialect.render(sort.get(1)));
  }

  @Test
  void preservesDistinctAndCountStarForConditionalAggregates() {
    for (String name : java.util.List.of("SUM", "COUNT", "AVG", "MIN", "MAX")) {
      SqlNode expression =
          dialect.parseExpression(name + "(DISTINCT v) FILTER (WHERE v > 0)", "metrics");
      String sql = dialect.render(DialectRewrites.aggregates(dialect, expression));
      assertTrue(sql.contains("DISTINCT CASE WHEN"), sql);
      assertTrue(sql.contains("ELSE NULL"), sql);
    }
    SqlNode expression = dialect.parseExpression("COUNT(*) FILTER (WHERE v > 0)", "metrics");
    assertTrue(dialect.render(DialectRewrites.aggregates(dialect, expression)).contains("THEN 1"));
  }

  @Test
  void rewritesOnlyNullIgnoringAggregatesWithAnEquivalentRule() {
    SqlNode sum = dialect.parseExpression("SUM(v) FILTER (WHERE v > 0)", "metrics");
    assertTrue(
        dialect.render(DialectRewrites.aggregates(dialect, sum)).contains("CASE WHEN"),
        dialect.render(sum));
    SqlNode array = dialect.parseExpression("array_agg(v) FILTER (WHERE v > 0)", "metrics");
    assertEquals(
        "E_SQL_GENERATION",
        assertThrows(DialectException.class, () -> DialectRewrites.aggregates(dialect, array))
            .getCode());
  }
}
