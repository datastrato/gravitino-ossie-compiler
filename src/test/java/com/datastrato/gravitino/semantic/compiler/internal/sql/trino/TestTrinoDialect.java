/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import static com.datastrato.gravitino.semantic.compiler.internal.TestModels.longLiteralBodies;
import static com.datastrato.gravitino.semantic.compiler.internal.TestModels.longSqlTrivia;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.api.OssieModel;
import com.datastrato.gravitino.semantic.compiler.api.Result;
import com.datastrato.gravitino.semantic.compiler.internal.binding.BoundExpression;
import com.datastrato.gravitino.semantic.compiler.internal.binding.ModelIndex;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
import io.trino.sql.parser.SqlParser;
import java.util.List;
import java.util.Set;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlLambda;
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
  void preservesTheBinaryOverloadOfSubstring() {
    assertTrinoRoundTrip("SUBSTRING(X'010203' FROM 2 FOR 1)");
    assertTrinoRoundTrip("SUBSTRING(source.payload FROM source.offset_bytes)");
    assertTrinoRoundTrip("substring('abc', 2, 1)");
  }

  @Test
  void preservesQuantileDigestTypeArguments() {
    assertTrinoRoundTrip("value_at_quantile(CAST(source.sketch AS qdigest(bigint)), 0.5)");
    assertTrinoRoundTrip("TRY_CAST(source.sketch AS qdigest(double))");
    for (String type : List.of("qdigest(3)", "qdigest(bigint, bigint)")) {
      DialectException error =
          assertThrows(
              DialectException.class,
              () -> TrinoDialect.INSTANCE.parseExpression("CAST(x AS " + type + ")", "field"));
      assertEquals("E_INVALID_EXPRESSION", error.getCode());
    }
  }

  @Test
  void rejectsBooleanTestsOutsideTrinoGrammar() {
    for (String predicate : List.of("IS TRUE", "IS NOT TRUE", "IS FALSE", "IS NOT FALSE")) {
      DialectException error =
          assertThrows(
              DialectException.class,
              () -> TrinoDialect.INSTANCE.parseExpression("orders.paid " + predicate, "filter"));
      assertEquals("E_INVALID_EXPRESSION", error.getCode());
      assertEquals("filter", error.getLocation());
    }
    assertTrinoRoundTrip("orders.paid IS NOT DISTINCT FROM TRUE");
  }

  @Test
  void distinguishesIntegerNegationFromASignedLiteral() {
    for (String text :
        List.of(
            "TRY(-(-2147483648))",
            "- -9223372036854775808",
            "-(2147483648)",
            "-2147483648",
            "1 - -(-2147483648)",
            "ARRAY_AGG(-(-2147483648) ORDER BY ts)",
            "2 * -(-3)")) {
      assertTrinoRoundTrip(text);
    }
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
  void avoidsCapturingAQualifiedColumnInsideNestedLambdas() {
    String text =
        "transform(items, facts -> transform(items, facts_ -> facts.id + facts_.id + id))";
    SqlCall bound =
        (SqlCall)
            CalciteExpressions.mapIdentifiers(
                TrinoDialect.INSTANCE.parseExpression(text, "test"),
                field -> CalciteSqlBuilder.identifier("facts", field.getSimple()));
    SqlLambda outer = bound.operand(1);
    String parameter = ((SqlIdentifier) outer.getParameters().get(0)).getSimple();
    assertFalse(parameter.equalsIgnoreCase("facts"));
    String expected =
        "transform(facts.items, "
            + parameter
            + " -> transform(facts.items, facts_ -> "
            + parameter
            + ".id + facts_.id + facts.id))";
    assertEquals(
        reference.createExpression(expected),
        reference.createExpression(TrinoDialect.INSTANCE.render(bound)));
    assertEquals(
        Set.of(List.of("facts", "items"), List.of("facts", "id")), BoundExpression.columns(bound));
  }

  @Test
  void rendersBetweenWithoutACalciteOnlyKeyword() {
    for (String text :
        List.of(
            "a BETWEEN 1 AND 2",
            "a NOT BETWEEN 1 AND 2",
            "a BETWEEN 1 AND 2 AND b > 0 OR NOT c NOT BETWEEN 3 AND 4",
            "NOT (a BETWEEN 1 AND 2)",
            "a + 1 BETWEEN b * 2 AND c - 1",
            "(a = b) BETWEEN (c IS NULL) AND (d OR e)",
            "a BETWEEN (b BETWEEN 1 AND 2) AND (c AND d)",
            "(a BETWEEN 1 AND 2) = (b BETWEEN 3 AND 4)",
            "(a BETWEEN 1 AND 2) IS NULL",
            "a IN (1, 2) AND (b BETWEEN 1 AND 2) IN (true)")) {
      assertTrinoRoundTrip(text);
    }
    String query = "SELECT a BETWEEN 1 AND 2 FROM t WHERE b NOT BETWEEN 3 AND 4";
    String sql = TrinoDialect.INSTANCE.renderQuery(TrinoDialect.INSTANCE.parseSource(query));
    assertEquals(
        reference.createStatement(query),
        reference.createStatement(sql.substring(0, sql.length() - 1)),
        sql);
    DialectException error =
        assertThrows(
            DialectException.class,
            () ->
                TrinoDialect.INSTANCE.render(
                    org.apache.calcite.sql.parser.SqlParser.create("a BETWEEN SYMMETRIC 2 AND 1")
                        .parseExpression()));
    assertEquals("E_SQL_GENERATION", error.getCode());
  }

  @Test
  void preservesPredicateOperandsOfBetween() {
    for (String text :
        List.of(
            "(x IN (1, 2)) BETWEEN FALSE AND TRUE",
            "(x LIKE 'a%') NOT BETWEEN FALSE AND TRUE",
            "TRUE BETWEEN (x IN (1, 2)) AND (s LIKE 'a%')")) {
      assertTrinoRoundTrip(text);
    }
  }

  @Test
  void preservesPredicatesUsedAsBooleanComparisonOperands() {
    for (String text :
        List.of(
            "(x IN (1, 2)) = TRUE",
            "FALSE = (x NOT IN (1, 2))",
            "(s LIKE 'a%') = TRUE",
            "FALSE IS DISTINCT FROM (s NOT LIKE 'a!%' ESCAPE '!')")) {
      assertTrinoRoundTrip(text);
    }
  }

  @Test
  void preservesNullSafePredicatesInsideComparisons() {
    for (String text :
        List.of(
            "(i IS DISTINCT FROM 2) = TRUE", "(i IS NOT DISTINCT FROM 2) = TRUE",
            "TRUE = (a IS DISTINCT FROM b)", "(a IS DISTINCT FROM b) IS DISTINCT FROM FALSE")) {
      assertTrinoRoundTrip(text);
    }
  }

  @Test
  void leavesNiladicFunctionsUnboundButResolvesQuotedColumns() {
    SqlNode expression =
        TrinoDialect.INSTANCE.parseExpression(
            "ROW(order_date >= current_date, CURRENT_TIMESTAMP, localtime, current_user,"
                + " transform(xs, x -> x))",
            "test");
    SqlNode rewritten =
        CalciteExpressions.mapIdentifiers(
            expression, field -> CalciteSqlBuilder.identifier("orders", field.getSimple()));
    assertEquals(
        reference.createExpression(
            "ROW(orders.order_date >= current_date, CURRENT_TIMESTAMP, localtime, current_user,"
                + " transform(orders.xs, x -> x))"),
        reference.createExpression(TrinoDialect.INSTANCE.render(rewritten)));
    assertEquals(
        Set.of(List.of("orders", "order_date"), List.of("orders", "xs")),
        BoundExpression.columns(rewritten));
    // A quoted name is a column.
    assertEquals(
        Set.of(List.of("orders", "current_date")),
        BoundExpression.columns(
            CalciteExpressions.mapIdentifiers(
                TrinoDialect.INSTANCE.parseExpression("\"current_date\"", "test"),
                field -> CalciteSqlBuilder.identifier("orders", field.getSimple()))));
  }

  @Test
  void keepsAllThreeDateDiffArguments() {
    for (String text :
        List.of(
            "date_diff('day', orders.a, orders.b)",
            "DATE_DIFF('day', order_date, ship_date)",
            "date_diff /* gap */ ('hour', date_diff('day', a, b), c)",
            "transform(xs, x -> date_diff('day', x, d))",
            "date_diff('second', a AT TIME ZONE 'UTC', b AT TIME ZONE 'Asia/Tokyo')",
            "ROW('date_diff(''day'', a, b)', \"date_diff\", -- date_diff(x)\n"
                + " date_diff('day', a, b))")) {
      assertTrinoRoundTrip(text);
    }
    String source = "SELECT date_diff('day', a, b) AS n FROM t";
    String sql = TrinoDialect.INSTANCE.renderQuery(TrinoDialect.INSTANCE.parseSource(source));
    assertEquals(
        reference.createStatement(source),
        reference.createStatement(sql.substring(0, sql.length() - 1)),
        sql);
    SqlNode rewritten =
        CalciteExpressions.mapIdentifiers(
            TrinoDialect.INSTANCE.parseExpression("date_diff('day', order_date, ship_date)", "t"),
            field -> CalciteSqlBuilder.identifier("orders", field.getSimple()));
    assertEquals(
        Set.of(List.of("orders", "order_date"), List.of("orders", "ship_date")),
        BoundExpression.columns(rewritten));
    assertEquals(
        "DATE_DIFF('day', orders.order_date, orders.ship_date)",
        TrinoDialect.INSTANCE.render(rewritten).replace("\"", ""));
  }

  @Test
  void preservesQualifiedDateDiffCalls() {
    assertTrinoRoundTrip("sales.custom.date_diff('day', a, b)");
    assertTrinoRoundTrip("sales.custom . /* gap */ DaTe_DiFf('day', a, b)");
    assertTrinoRoundTrip("sales.custom.\"date_diff\"('day', a, b)");
    assertTrinoRoundTrip("sales.custom.date_diff('day', a, b) + date_diff('day', a, b)");
  }

  @Test
  void preservesDateDiffAsARelationNameWithAColumnList() {
    for (String query :
        List.of(
            "SELECT date_diff.days FROM (SELECT 3) AS date_diff(days)",
            "WITH DaTe_DiFf(days) AS (SELECT 3) SELECT days FROM DaTe_DiFf")) {
      String sql = TrinoDialect.INSTANCE.renderQuery(TrinoDialect.INSTANCE.parseSource(query));
      assertEquals(
          reference.createStatement(query),
          reference.createStatement(sql.substring(0, sql.length() - 1)),
          sql);
    }
  }

  @Test
  void rewritesVeryLongLiteralsWithoutOverflowingTheStack() {
    for (String body : longLiteralBodies()) {
      String literal = "'" + body + "'";
      String text = "ROW(" + literal + ", t AT TIME ZONE 'UTC', date_diff('day', a, b))";
      assertTrinoRoundTrip(text);
    }
    // Calcite limits an identifier's length, but the rewrite must still scan one safely.
    DialectException error =
        assertThrows(
            DialectException.class,
            () ->
                TrinoDialect.INSTANCE.parseExpression(
                    "ROW(\"" + "a".repeat(100_000) + "\", DECIMAL '1')", "test"));
    assertTrue(error.getMessage().contains("Length of identifier"), error.getMessage());
    assertTrinoRoundTrip("t AT" + longSqlTrivia() + " TIME ZONE 'UTC'");
  }

  @Test
  void decodesAndQuotesTrinoUnicodeLiterals() {
    assertTrinoRoundTrip("U&'\\534E\\4E1C'");
    assertTrinoRoundTrip("U&'O!0027Brien' UESCAPE '!'");
  }

  @Test
  void preservesSixDigitUnicodeEscapes() {
    for (String text :
        List.of(
            "U&'\\+01F600'",
            "U&'O!+000027Brien !! !+01f600' UESCAPE '!'",
            "ROW('U&''\\+01F600''', U&'\\\\+01F600', U&'\\+000055\\0054C')")) {
      assertTrinoRoundTrip(text);
    }
    for (String invalid : List.of("U&'\\+12345'", "U&'\\+110000'", "U&'\\+00D800'")) {
      assertThrows(
          DialectException.class, () -> TrinoDialect.INSTANCE.parseExpression(invalid, "test"));
    }
  }

  @Test
  void acceptsUnicodeTimeZoneStrings() {
    assertTrinoRoundTrip("ts AT TIME ZONE U&'UTC'");
    assertTrinoRoundTrip("ts AT TIME ZONE U&'!+000055TC' /* gap */ UESCAPE '!'");
    assertTrinoRoundTrip("transform(xs, x -> x AT TIME ZONE U&'\\0055TC')");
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
  void preservesDecimalsWithATrailingPoint() {
    for (String text : List.of("1. / 2", "-1.", "ROW(0001., 1.0, 0.25, 1.e2, 1, '1.')")) {
      assertTrinoRoundTrip(text);
    }
  }

  @Test
  void preservesJsonLiteralsInExpressionsAndInlineSources() {
    String literal = "JSON /* payload */ '{\"name\":\"O''Brien\"}'";
    assertTrinoRoundTrip(literal);
    String query = "SELECT " + literal + " AS item";
    String sql = TrinoDialect.INSTANCE.renderQuery(TrinoDialect.INSTANCE.parseSource(query));
    assertEquals(
        reference.createStatement(query),
        reference.createStatement(sql.substring(0, sql.length() - 1)));
  }

  @Test
  void parsesNativeArrayTypesInCasts() {
    for (String text :
        List.of(
            "element_at(CAST(xs AS ARRAY(BIGINT)), 1)",
            "TRY_CAST(xs AS ARRAY /* element */ (ARRAY(DECIMAL(8, 2))))",
            "CAST(items AS ARRAY(MAP(VARCHAR, ARRAY(BIGINT))))",
            "CAST(x AS ROW(items ARRAY(BIGINT), label VARCHAR))",
            "CAST(ARRAY[CAST(x AS ARRAY(BIGINT))] AS ARRAY(ARRAY(BIGINT)))",
            "ROW('AS ARRAY(BIGINT)', map(ARRAY[1], ARRAY[2]), CAST(x AS ARRAY(BIGINT)))")) {
      assertTrinoRoundTrip(text);
    }
    assertThrows(
        DialectException.class,
        () -> TrinoDialect.INSTANCE.parseExpression("CAST(x AS ARRAY(BIGINT, INTEGER))", "test"));
  }

  private void assertQueryRoundTrip(String query) {
    String sql = TrinoDialect.INSTANCE.renderQuery(TrinoDialect.INSTANCE.parseSource(query));
    assertEquals(
        reference.createStatement(query),
        reference.createStatement(sql.substring(0, sql.length() - 1)),
        sql);
  }

  @Test
  void preservesNativeInlineSourceClausesAndTableFunctionArguments() {
    for (String source :
        List.of(
            "SELECT 1 AS x WHERE FALSE",
            "SELECT sequential_number FROM TABLE(sequence(start => 1, stop => 2))",
            "SELECT LISTAGG(x, ',' ON OVERFLOW TRUNCATE WITHOUT COUNT) WITHIN GROUP (ORDER BY x) "
                + "FROM (VALUES 'a', 'b') t(x)")) {
      String sql = TrinoDialect.INSTANCE.renderQuery(TrinoDialect.INSTANCE.parseSource(source));
      assertEquals(source + ";", sql);
    }
  }

  @Test
  void evaluatesTheSimpleCaseOperandOnce() {
    String switched =
        "CASE CAST(floor(rand() * 2) AS INTEGER) " + "WHEN 0 THEN 11 WHEN 1 THEN 22 ELSE 99 END";
    assertTrinoRoundTrip(switched);
    assertTrinoRoundTrip("CASE x WHEN 1 THEN CASE y WHEN 2 THEN 3 END ELSE 4 END");
    assertTrinoRoundTrip("CASE WHEN a = 1 THEN a WHEN b = 2 THEN b ELSE 0 END");
    assertQueryRoundTrip("SELECT " + switched);
  }

  @Test
  void keepsTrinoNumbersTogetherInExpressionsAndInlineSelects() {
    for (String number : List.of("1_000", "0xFF", "0o17", "0b_10", "0x7fffffffffffffff")) {
      assertTrinoRoundTrip(number);
      assertQueryRoundTrip("SELECT 10 AS amount UNION ALL SELECT " + number);
    }
    // The test parser predates Trino 478's negative radix literals.
    assertEquals(
        reference.createExpression("-9223372036854775808"),
        reference.createExpression(
            TrinoDialect.INSTANCE.render(
                TrinoDialect.INSTANCE.parseExpression("-0x8000000000000000", "test"))));
    assertTrinoRoundTrip("ROW(1_000.2_5, 0_1., '1_000', \"0xFF\")");
  }

  @Test
  void preservesSignedZeroAndDoubleRoundingInScientificLiterals() {
    String roundedUp = "1.000000000000000111022302462515654042363166809082031250001e0";
    for (String expression :
        List.of("1e0 / -0e0 < 0e0", "ROW(-.0e-2, -0.0E+0, 1.e2)", roundedUp + " > 1e0")) {
      assertTrinoRoundTrip(expression);
      assertQueryRoundTrip("SELECT " + expression);
    }
  }

  @Test
  void supportsTrino478ArrayConstructorsAndColumnNames() {
    String input = "SELECT [[1, 2], [3, 4]][2][1], cardinality([]), execute FROM t";
    assertEquals(
        input + ";", TrinoDialect.INSTANCE.renderQuery(TrinoDialect.INSTANCE.parseSource(input)));
    // The test parser predates the shorthand. The packaged conformance test also runs on 478.
    assertEquals(
        reference.createExpression("ARRAY[1, 2][2]"),
        reference.createExpression(
            TrinoDialect.INSTANCE.render(
                TrinoDialect.INSTANCE.parseExpression("[1, 2][2]", "test"))));
  }

  @Test
  void distinguishesAutomaticGroupingColumnListsAndRowValues() {
    String query = "SELECT COUNT(*) FROM t GROUP BY AUTO";
    String sql = TrinoDialect.INSTANCE.renderQuery(TrinoDialect.INSTANCE.parseSource(query));
    assertTrue(sql.contains("GROUP BY AUTO"), sql);
    assertQueryRoundTrip("SELECT COUNT(*) FROM t GROUP BY \"auto\"");
    assertQueryRoundTrip("SELECT a, b FROM t GROUP BY (a, b)");
    assertQueryRoundTrip("SELECT ROW(a, b) FROM t GROUP BY ROW(a, b)");
  }

  @Test
  void distinguishesArrayFilterAndIdentifiersFromAggregateKeywords() {
    assertTrinoRoundTrip("filter(xs, x -> x > 0)");
    assertTrinoRoundTrip("count(*) FILTER (WHERE cardinality(filter(xs, x -> x > 0)) > 0)");
    assertQueryRoundTrip("SELECT count(*) AS count, 'paid' AS filter FROM t");
    assertQueryRoundTrip("WITH filter(count) AS (SELECT 1) SELECT filter.count FROM filter");
  }

  @Test
  void bindsQuotedAndUnquotedDateFieldsToDifferentPhysicalColumns() {
    Result<OssieModel> model =
        OssieModel.parse(
            """
            version: 0.3.0.dev0
            name: sales
            datasets:
              - name: orders
                source: sales.orders
                fields:
                  - name: date
                    expression: {dialects: [{dialect: TRINO, expression: source.order_day}]}
                  - name: '"date"'
                    expression: {dialects: [{dialect: TRINO, expression: source.snapshot_day}]}
            """);
    assertTrue(model.isSuccess(), () -> model.getDiagnostics().toString());
    ModelIndex index = new ModelIndex(model.getValue());
    TrinoDialect dialect = TrinoDialect.INSTANCE;
    SqlNode expression = dialect.parseExpression("ROW(orders.date, orders.\"date\")", "test");
    SqlNode bound =
        CalciteExpressions.mapIdentifiers(
            expression,
            id -> {
              String name = id.names.get(1);
              String spelling = id.isComponentQuoted(1) ? dialect.quoteIdentifier(name) : name;
              OssieModel.Member field = index.field(id.names.get(0), spelling);
              assertNotNull(field, spelling);
              return dialect.parseExpression(field.expressions().get(0).expression(), "field");
            });
    assertEquals(
        reference.createExpression("ROW(source.order_day, source.snapshot_day)"),
        reference.createExpression(dialect.render(bound)));
  }

  @Test
  void preservesNamedAndUnnamedFieldsInNativeCastTypes() {
    assertTrinoRoundTrip("CAST(ROW(1, 2) AS ROW(BIGINT, BIGINT))[2]");
    assertTrinoRoundTrip("TRY_CAST(xs AS ARRAY(ROW(INTEGER, named ROW(BIGINT, VARCHAR))))");
    assertTrinoRoundTrip(
        "CAST(xs AS MAP(VARCHAR, ROW(TIMESTAMP(6) WITH TIME ZONE, " + "\"ROW\" ARRAY(BIGINT))))");
  }

  @Test
  void preservesNativeTypeConstructors() {
    for (String literal :
        List.of(
            "BIGINT '42'",
            "DOUBLE 'NaN'",
            "REAL '1.23'",
            "VARCHAR 'a'",
            "CHAR 'xy '",
            "DOUBLE PRECISION '1.25'")) {
      assertTrinoRoundTrip(literal);
      assertQueryRoundTrip("SELECT " + literal + " AS v");
    }
  }

  @Test
  void preservesTiedAndOrdinaryFetchesAtTheirQueryLevel() {
    assertQueryRoundTrip("SELECT x FROM t ORDER BY x FETCH FIRST 1 ROW WITH TIES");
    assertQueryRoundTrip(
        "SELECT x FROM (SELECT x FROM t ORDER BY x "
            + "OFFSET 1 ROW FETCH NEXT ROW WITH TIES) s "
            + "ORDER BY x DESC FETCH FIRST 2 ROWS WITH TIES");
    assertQueryRoundTrip("SELECT x FROM t ORDER BY x OFFSET 1 ROW FETCH FIRST ROW ONLY");
  }

  @Test
  void preservesTiesAfterTypedLiteralSortKeys() {
    assertQueryRoundTrip("SELECT n FROM t ORDER BY n + BIGINT '0' FETCH FIRST ROW WITH TIES");
    assertQueryRoundTrip("SELECT n FROM t ORDER BY CHAR 'a'FETCH FIRST ROW WITH TIES");
  }

  @Test
  void quotesReservedAliasesWithoutChangingFunctionsOrExtractFields() {
    assertQueryRoundTrip("SELECT sum(v) AS sum, count(*) AS value FROM t");
    assertQueryRoundTrip(
        "WITH t(date) AS (SELECT DATE '2024-03-14') "
            + "SELECT EXTRACT(DAY FROM date) AS day FROM t");
  }

  @Test
  void callsTimeFunctionsWhoseNamesAreReservedInCalcite() {
    for (String function : List.of("day", "timezone_hour", "timezone_minute")) {
      assertTrinoRoundTrip(function + "(event_time)");
      assertQueryRoundTrip("SELECT " + function + "(event_time) AS " + function + " FROM t");
    }
    assertQueryRoundTrip(
        "SELECT count(*), sum(DISTINCT day(ts)), EXTRACT(TIMEZONE_HOUR FROM ts) FROM t GROUP BY"
            + " ts");
  }

  @Test
  void parsesNativeStringFunctionsAndEngineDefinedTypeLiterals() {
    for (String expression :
        List.of(
            "trim(' abca ', 'a ')",
            "trim(items[1], trim(chars, 'x'))",
            "normalize(s)",
            "normalize(s, nfkc)",
            "normalize(trim(s, 'x'), NFD)",
            "IPADDRESS '192.0.2.1'")) {
      assertTrinoRoundTrip(expression);
    }
  }

  @Test
  void preservesSqlJsonOptionsAndBindsOnlyValueOperands() {
    for (String expression :
        List.of(
            "JSON_OBJECT()",
            "JSON_ARRAY()",
            "JSON_VALUE(s, 'lax $A' PASSING v AS a RETURNING INTEGER DEFAULT d ON EMPTY)",
            "JSON_QUERY(s, 'lax $.k' OMIT QUOTES)",
            "JSON_EXISTS(s, 'lax $V' PASSING v AS v FALSE ON ERROR)",
            "JSON_ARRAY(JSON_OBJECT('k' : v ABSENT ON NULL) FORMAT JSON)")) {
      assertTrinoRoundTrip(expression);
    }
    String exp = "JSON_VALUE(s, 'lax $A' PASSING v AS a RETURNING INTEGER DEFAULT d ON EMPTY)";
    SqlNode bound =
        CalciteExpressions.mapIdentifiers(
            TrinoDialect.INSTANCE.parseExpression(exp, "test"),
            id -> CalciteSqlBuilder.identifier("facts", id.getSimple()));
    assertEquals(
        Set.of(List.of("facts", "s"), List.of("facts", "v"), List.of("facts", "d")),
        BoundExpression.columns(bound));
    assertEquals(
        reference.createExpression(
            "JSON_VALUE(facts.s, 'lax $A' PASSING facts.v AS a RETURNING INTEGER DEFAULT facts.d ON"
                + " EMPTY)"),
        reference.createExpression(TrinoDialect.INSTANCE.render(bound)));
  }

  @Test
  void bindsArgumentsAndSortKeysInsideOrderedAggregates() {
    for (String expression :
        List.of(
            "LISTAGG(DISTINCT v, ',' ON OVERFLOW TRUNCATE '...' WITH COUNT) WITHIN GROUP (ORDER BY"
                + " v DESC)",
            "MAP_AGG(k, v ORDER BY n DESC NULLS LAST)",
            "ARRAY_AGG(v ORDER BY n) FILTER (WHERE k > 0)",
            "ARRAY_AGG(v ORDER BY n) OVER (PARTITION BY k)")) {
      assertTrinoRoundTrip(expression);
    }
    SqlNode aggregate = TrinoDialect.INSTANCE.parseExpression("MAP_AGG(k, v ORDER BY n)", "test");
    assertTrue(((SqlCall) aggregate).getOperator().isAggregator());
    SqlNode bound =
        CalciteExpressions.mapIdentifiers(
            aggregate, id -> CalciteSqlBuilder.identifier("facts", id.getSimple()));
    assertEquals(
        Set.of(List.of("facts", "v"), List.of("facts", "k"), List.of("facts", "n")),
        BoundExpression.columns(bound));
    assertEquals(
        reference.createExpression("MAP_AGG(facts.k, facts.v ORDER BY facts.n)"),
        reference.createExpression(TrinoDialect.INSTANCE.render(bound)));
  }

  @Test
  void embedsOneCompleteTrinoQuery() {
    String source = "/* input */ SELECT '--;😀' AS x -- trailing comment";
    assertEquals(
        "SELECT '--;😀' AS x;",
        TrinoDialect.INSTANCE.renderQuery(TrinoDialect.INSTANCE.parseSource(source)));
    for (String invalid :
        List.of(
            "SELECT 1; SELECT 2",
            "DELETE FROM t",
            "SELECT x FROM",
            "SELECT `x`",
            "SELECT 1abc",
            "SELECT \"\"",
            "WITH SESSION task_concurrency = 2 SELECT 1")) {
      DialectException error =
          assertThrows(
              DialectException.class, () -> TrinoDialect.INSTANCE.parseSource(invalid), invalid);
      assertEquals("E_INVALID_MODEL", error.getCode());
      assertEquals("source", error.getLocation());
    }
  }

  @Test
  void checksLiteralPayloadsAndCollectionArityInInlineSources() {
    for (String invalid :
        List.of(
            "U&'\\+00D800'", "X'XY'", "DECIMAL 'abc'", "CAST(NULL AS ARRAY(INTEGER, INTEGER))")) {
      DialectException error =
          assertThrows(
              DialectException.class,
              () -> TrinoDialect.INSTANCE.parseSource("SELECT " + invalid),
              invalid);
      assertEquals("E_INVALID_MODEL", error.getCode());
    }
    assertQueryRoundTrip("SELECT DECIMAL '1_000' FROM t");
    String number = "1e2147483648";
    String sql =
        TrinoDialect.INSTANCE.render(TrinoDialect.INSTANCE.parseExpression(number, "test"));
    assertEquals("DOUBLE '" + number + "'", sql);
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
