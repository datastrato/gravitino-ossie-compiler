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
  void nullableJoinAndDescendingNullPlacement() {
    SqlNode key = dialect.parseExpression("k", "test");
    String equality = dialect.render(DialectRewrites.nullableKeyEquality(dialect, key, key));
    assertTrue(equality.contains("COALESCE") && equality.contains("IS NULL"), equality);
    SqlNodeList sort = new SqlNodeList(POS);
    DialectRewrites.sort(dialect, sort, key, true, null);
    assertTrue(dialect.render(sort.get(0)).contains("THEN 0 ELSE 1"), dialect.render(sort.get(0)));
    assertEquals("k DESC", dialect.render(sort.get(1)));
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
