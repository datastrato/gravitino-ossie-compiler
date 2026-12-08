/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.internal.binding.BoundExpression;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
import io.trino.sql.parser.SqlParser;
import java.util.List;
import java.util.Set;
import org.apache.calcite.sql.SqlNode;
import org.junit.jupiter.api.Test;

class TestTrinoDialect {
  private final SqlParser reference = new SqlParser();

  @Test
  void preservesTheTrinoSyntaxTreeForEachNativeExpression() {
    for (String text :
        List.of(
            "ARRAY[1, 2]",
            "ROW(1, 'a')",
            "TRY_CAST('bad' AS INTEGER)",
            "TIMESTAMP '2024-01-01 23:30:00 America/New_York' AT TIME ZONE 'UTC'",
            "SUM(amount) FILTER (WHERE amount > 0)",
            "any_match(orders.amounts, x -> x > 0)")) {
      assertTrinoRoundTrip(text);
    }
  }

  @Test
  void preservesPostfixZonesInRowsLambdasAndIntervals() {
    for (String text :
        List.of(
            "ROW(t AT TIME ZONE 'UTC', ROW(timestamps[1] AT TIME ZONE 'Asia/Tokyo', 0))",
            "transform(timestamps, x -> x AT TIME ZONE 'UTC')",
            "t AT TIME ZONE INTERVAL '02:30' HOUR TO MINUTE",
            "(t + INTERVAL '1' HOUR) AT TIME ZONE 'UTC' AT TIME ZONE 'Asia/Tokyo'",
            "ROW(\"AT TIME ZONE\", 'text AT TIME ZONE ''GMT''', t AT /* gap */ TIME -- gap\n"
                + " ZONE'UTC')")) {
      assertTrinoRoundTrip(text);
    }
  }

  private void assertTrinoRoundTrip(String text) {
    String rendered =
        TrinoDialect.INSTANCE.render(TrinoDialect.INSTANCE.parseExpression(text, "test"));
    assertEquals(reference.createExpression(text), reference.createExpression(rendered), rendered);
  }

  @Test
  void bindsOnlyFreeColumnsInLambdasAndRowDereferences() {
    String input = "transform(items, X -> x.amount + items[1].amount)";
    SqlNode expression = TrinoDialect.INSTANCE.parseExpression(input, "test");
    SqlNode rewritten =
        CalciteExpressions.mapIdentifiers(
            expression, field -> CalciteSqlBuilder.identifier("orders", field.getSimple()));
    String rendered = TrinoDialect.INSTANCE.render(rewritten);
    String expected = "transform(orders.items, X -> x.amount + orders.items[1].amount)";
    assertEquals(
        reference.createExpression(expected), reference.createExpression(rendered), rendered);
    assertEquals(Set.of(List.of("orders", "items")), BoundExpression.columns(rewritten));
  }

  @Test
  void decodesAndQuotesTrinoUnicodeLiterals() {
    assertTrinoRoundTrip("U&'\\534E\\4E1C'");
    assertTrinoRoundTrip("U&'O!0027Brien' UESCAPE '!'");
  }

  @Test
  void preservesNativeLiteralsTrimCharactersAndExtractFieldsInQueries() {
    for (String expression :
        List.of(
            "DECIMAL '10' / DECIMAL '4'",
            "DECIMAL /* declared type */ '+0012.30'",
            "ROW(__ossie_decimal(amount), 'DECIMAL ''x''', DECIMAL '2')",
            "X'0a FF'",
            "TRIM('abc')",
            "TRIM(BOTH ' ' FROM 'abc')",
            "TRIM(LEADING 'x' FROM 'xyz')",
            "TRIM(TRAILING 'xy' FROM 'xyz')",
            "EXTRACT(DAY_OF_WEEK FROM DATE '2024-01-07')",
            "EXTRACT(YEAR_OF_WEEK FROM DATE '2021-01-01')",
            "EXTRACT(TIMEZONE_HOUR FROM TIMESTAMP '2024-01-07 12:00:00 +02:00')")) {
      String input = "SELECT " + expression;
      String sql = TrinoDialect.INSTANCE.renderQuery(TrinoDialect.INSTANCE.parseSource(input));
      assertEquals(
          reference.createStatement(input),
          reference.createStatement(sql.substring(0, sql.length() - 1)),
          expression);
      assertTrinoRoundTrip(expression);
    }
    assertThrows(
        DialectException.class,
        () -> TrinoDialect.INSTANCE.parseExpression("DECIMAL 'abc'", "test"));
  }

  @Test
  void parsesAndRendersExpressions() {
    SqlNode node = TrinoDialect.INSTANCE.parseExpression("SUM(amount) / COUNT(*)", "test");
    assertEquals("SUM(amount) / COUNT(*)", TrinoDialect.INSTANCE.render(node));
  }

  @Test
  void rejectsSubqueriesAndParameters() {
    assertThrows(
        DialectException.class,
        () -> TrinoDialect.INSTANCE.parseExpression("amount IN (SELECT x FROM t)", "test"));
    assertThrows(
        DialectException.class, () -> TrinoDialect.INSTANCE.parseExpression("amount > ?", "test"));
  }

  @Test
  void requiresASingleReadOnlyStatementForTimeZoneSources() {
    for (String source :
        List.of(
            "DELETE FROM events WHERE event_ts AT TIME ZONE 'UTC' IS NULL",
            "SELECT event_ts AT TIME ZONE 'UTC' FROM events; SELECT 1")) {
      DialectException error =
          assertThrows(DialectException.class, () -> TrinoDialect.INSTANCE.parseSource(source));
      assertEquals("E_INVALID_MODEL", error.getCode(), source);
      assertEquals("source", error.getLocation(), source);
    }
  }

  @Test
  void rendersNullSafeEquality() {
    SqlNode equality =
        TrinoDialect.INSTANCE.nullSafeEquals(
            TrinoDialect.INSTANCE.parseExpression("kr.customer_id", "test"),
            TrinoDialect.INSTANCE.parseExpression("h.customer_id", "test"));
    assertEquals(
        "kr.customer_id IS NOT DISTINCT FROM h.customer_id",
        TrinoDialect.INSTANCE.render(equality));
  }

  @Test
  void rendersExplicitNullPlacement() {
    SqlNode key = TrinoDialect.INSTANCE.parseExpression("revenue", "test");
    assertTrue(
        TrinoDialect.INSTANCE
            .render(TrinoDialect.INSTANCE.sortKey(key, true, null))
            .endsWith("NULLS FIRST"));
    assertTrue(
        TrinoDialect.INSTANCE
            .render(TrinoDialect.INSTANCE.sortKey(key, false, null))
            .endsWith("NULLS LAST"));
    assertTrue(
        TrinoDialect.INSTANCE
            .render(TrinoDialect.INSTANCE.sortKey(key, false, true))
            .endsWith("NULLS FIRST"));
  }
}
