/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.internal.binding.ExpressionBinder;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
import java.util.List;
import java.util.stream.Stream;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class TestStarRocksDialect {
  private final StarRocksDialect dialect = StarRocksDialect.INSTANCE;

  private String render(String expression) {
    return dialect.render(dialect.parseExpression(expression, "test"));
  }

  @Test
  void nativeFilteredAggregatesExposeLogicalArguments() {
    for (String expression :
        List.of(
            "COUNT(*) FILTER (WHERE amount DIV 2 > 100)",
            "SUM(amount DIV 2) FILTER (WHERE amount > 0)",
            "COUNT(DISTINCT amount DIV 2) FILTER (WHERE amount > 0)")) {
      String sql = render(expression);
      assertTrue(sql.contains("CASE WHEN"), sql);
      assertTrue(sql.contains("DIV"), sql);
      assertFalse(sql.contains("FILTER"), sql);
    }
    assertTrue(render("COUNT(*) FILTER (WHERE amount DIV 2 > 100)").contains("THEN 1"));
    assertTrue(
        render("COUNT(DISTINCT amount DIV 2) FILTER (WHERE amount > 0)").contains("DISTINCT CASE"));
  }

  @Test
  void unorderedDistinctArrayFiltersPackRowsWithPlainArrayAgg() {
    for (String function : List.of("ARRAY_AGG_DISTINCT(", "ARRAY_AGG(DISTINCT ")) {
      String sql = render(function + "amount) FILTER (WHERE amount > 100)");
      assertTrue(sql.contains("ARRAY_AGG(ROW("), sql);
      assertTrue(sql.contains("ARRAY_DISTINCT("), sql);
      assertFalse(sql.contains("ARRAY_AGG_DISTINCT("), sql);
      assertFalse(sql.contains("ARRAY_AGG(DISTINCT"), sql);
    }
  }

  @Test
  void orderedDistinctArrayFiltersPreserveOrderingAndStableDeduplication() {
    for (String function : List.of("ARRAY_AGG_DISTINCT(", "ARRAY_AGG(DISTINCT ")) {
      for (String direction : List.of("ASC", "DESC")) {
        for (String nulls : List.of("FIRST", "LAST")) {
          String sql =
              render(
                  function
                      + "amount ORDER BY amount "
                      + direction
                      + " NULLS "
                      + nulls
                      + ") FILTER (WHERE amount IS NULL OR amount > 100)");
          StarRocksNative.query("SELECT " + sql + " FROM t");
          assertTrue(sql.contains("ORDER BY"), sql);
          assertTrue(sql.contains(direction), sql);
          assertTrue(sql.contains("NULLS " + nulls), sql);
          assertTrue(sql.contains("ARRAY_POSITION"), sql);
          assertTrue(sql.contains("ARRAY_GENERATE"), sql);
          assertFalse(sql.contains("ARRAY_DISTINCT("), sql);
          assertFalse(sql.contains(" FILTER "), sql);
          assertEquals(1, sql.split("ARRAY_AGG\\(", -1).length - 1, sql);
        }
      }
    }
    String sql =
        render(
            "ARRAY_AGG_DISTINCT(amount ORDER BY rank DESC NULLS LAST, amount ASC NULLS FIRST) "
                + "FILTER (WHERE keep = TRUE)");
    assertTrue(sql.replaceAll("\\s+", " ").contains("rank DESC NULLS LAST"), sql);
    assertTrue(sql.replaceAll("\\s+", " ").contains("amount ASC NULLS FIRST"), sql);
  }

  @Test
  void distinguishesSortKeysFromLiteralTextAndPreservesImplicitAscendingOrder() {
    String ordered = render("ARRAY_AGG_DISTINCT(amount ORDER BY amount) FILTER (WHERE TRUE)");
    assertTrue(ordered.contains("ARRAY_POSITION"), ordered);
    assertTrue(ordered.contains("ORDER BY"), ordered);
    String literal = render("ARRAY_AGG_DISTINCT('ORDER BY') FILTER (WHERE TRUE)");
    assertFalse(literal.contains("ARRAY_POSITION"), literal);
  }

  @TestFactory
  Stream<DynamicTest> nativeExpressions() {
    // Native expression forms from the official StarRocks 4.1 SQL reference.
    return List.of(
            "a <=> b",
            "a BETWEEN 1 AND 3",
            "CAST(a AS DECIMAL(18, 2))",
            "CAST(a AS DATETIME)",
            "CAST(a AS STRING)",
            "IFNULL(a, 0)",
            "DATE_TRUNC('month', a)",
            "CASE WHEN a > 0 THEN a ELSE 0 END",
            "SUM(a)",
            "COUNT(DISTINCT a)",
            "BITMAP_UNION_COUNT(TO_BITMAP(a))",
            "SUM(a) FILTER (WHERE a > 0)",
            "COUNT(*) FILTER (WHERE a > 0)")
        .stream()
        .map(
            expression ->
                DynamicTest.dynamicTest(
                    expression,
                    () -> {
                      String sql = render(expression);
                      assertFalse(sql.isBlank());
                      assertFalse(sql.contains("ASYMMETRIC"), sql);
                    }));
  }

  @TestFactory
  Stream<DynamicTest> officialNativeFormsBeyondCalcite() {
    return List.of(
            "[1, 2, NULL]",
            "ARRAY<INT>[1, 2]",
            "MAP{'x': 1, 'y': 2}",
            "MAP<VARCHAR,INT>{'x': 1}",
            "ARRAY_MAP(x -> x + 1, [1, 2])",
            "ARRAY_FILTER(x -> x > 0, [-1, 1])",
            "ARRAY_SLICE([1, 2, 3], 1, 2)",
            "PARSE_JSON('{\"a\":1}') -> 'a'",
            "CAST(1 AS DECIMAL256(50, 2))",
            "ARRAY_AGG(amount ORDER BY amount DESC)",
            "GROUP_CONCAT(CAST(amount AS STRING) ORDER BY amount SEPARATOR ';')",
            "CAST('2026-01-02 03:04:05.123456' AS DATETIME)",
            "RAND()",
            "UUID()",
            "3 DIV 2",
            "TRUE || FALSE AND FALSE",
            "(5 & 3) | (1 BITSHIFTLEFT 3)")
        .stream()
        .map(
            expression ->
                DynamicTest.dynamicTest(
                    expression,
                    () -> {
                      String sql = render(expression);
                      StarRocksNative.expression(sql, "rendered");
                    }));
  }

  @Test
  void nullSafeEqualityUsesNativeOperator() {
    var equal =
        SqlStdOperatorTable.IS_NOT_DISTINCT_FROM.createCall(
            CalciteSqlBuilder.POS,
            CalciteSqlBuilder.identifier("a"),
            CalciteSqlBuilder.identifier("b"));
    assertTrue(dialect.render(equal).contains("<=>"));
    var different =
        SqlStdOperatorTable.IS_DISTINCT_FROM.createCall(
            CalciteSqlBuilder.POS,
            CalciteSqlBuilder.identifier("a"),
            CalciteSqlBuilder.identifier("b"));
    assertTrue(dialect.render(different).contains("NOT"));
  }

  @Test
  void conditionalAggregatesKeepNullAndDistinctSemantics() {
    for (String aggregate : List.of("SUM", "COUNT", "AVG", "MIN", "MAX")) {
      String sql = render(aggregate + "(DISTINCT a) FILTER (WHERE b > 0)");
      assertTrue(sql.contains("DISTINCT CASE"), sql);
      assertTrue(sql.contains("ELSE NULL"), sql);
      assertFalse(sql.contains("FILTER"), sql);
    }
    assertTrue(render("COUNT(*) FILTER (WHERE b > 0)").contains("THEN 1"));
    assertThrows(DialectException.class, () -> render("ANY_VALUE(a) FILTER (WHERE b > 0)"));
  }

  @Test
  void quotesIdentifiersAndLiteralValues() {
    assertEquals("`a``b`", dialect.quoteIdentifier("a`b"));
    var literal = SqlLiteral.createCharString("a\\b'c", CalciteSqlBuilder.POS);
    assertEquals("'a\\\\b''c'", dialect.render(literal));
    assertEquals("'a\\\\b'", render("'a\\\\b'"));
    assertEquals("'a''b'", render("'a\\'b'"));
    assertEquals("'hello'", render("\"hello\""));
  }

  @Test
  void modelReferencesInsideNativeEscapedStringsRemainData() {
    var parsed =
        ExpressionBinder.parseUnbound(
            "customers.region = 'a\\'orders.amount'", "filter", dialect, name -> true);
    String sql = dialect.render(parsed);
    assertTrue(sql.contains("'a''orders.amount'"), sql);
    assertFalse(sql.contains("__ossie_reference_"), sql);
    var quoted =
        ExpressionBinder.parseUnbound(
            "customers.region = \"a\\\"orders.amount\"", "filter", dialect, name -> true);
    assertTrue(dialect.render(quoted).contains("orders.amount"));
  }

  @Test
  void nativeTypeNamesAreNotQuotedAndPrecisionIsNotSilentlyDiscarded() {
    assertTrue(render("CAST(a AS STRING)").endsWith("AS STRING)"));
    assertTrue(render("CAST(a AS LARGEINT)").endsWith("AS LARGEINT)"));
    assertTrue(render("CAST(a AS DATETIME)").endsWith("AS DATETIME)"));
    assertEquals("DATETIME '2026-01-02 03:04:05'", render("DATETIME '2026-01-02 03:04:05'"));
    assertThrows(DialectException.class, () -> render("CAST(a AS DATETIME(3))"));
  }

  @Test
  void literalAndCommentContentsAreNeverRewrittenAsSyntax() {
    assertEquals("'<=> DATETIME'", render("'<=> DATETIME'"));
    assertEquals("'a\\n'", render("'a\\n'"));
    assertEquals("'中文'", render("\"中文\""));
    assertTrue(render("a /* <=> DATETIME */ + 1").contains("+ 1"));
    assertThrows(DialectException.class, () -> render("'unterminated"));
    assertThrows(DialectException.class, () -> render("a /* unterminated"));
  }

  @Test
  void rejectsUnsupportedExpressionsAndTrailingStatements() {
    for (String expression : List.of("a > ?", "a IN (SELECT x FROM t)", "a; SELECT 1")) {
      assertThrows(DialectException.class, () -> render(expression), expression);
    }
  }

  @Test
  void inlineSourcesAreSingleReadOnlyQueries() {
    assertTrue(
        dialect.renderQuery(dialect.parseSource("SELECT a FROM `db`.`t`")).contains("SELECT"));
    for (String source : List.of("DELETE FROM t", "SELECT 1; DROP TABLE t", "SELECT (")) {
      assertThrows(DialectException.class, () -> dialect.parseSource(source), source);
    }
  }
}
