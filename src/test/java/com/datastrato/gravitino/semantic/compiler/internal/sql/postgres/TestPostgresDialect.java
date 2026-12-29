/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import java.util.List;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.junit.jupiter.api.Test;

class TestPostgresDialect {
  private final PostgresDialect dialect = PostgresDialect.INSTANCE;

  private String render(String expression) {
    return dialect.render(dialect.parseExpression(expression, "test"));
  }

  private static SqlIdentifier name(String function) {
    return new SqlIdentifier(function, SqlParserPos.ZERO);
  }

  @Test
  void nameSelectsTheRegisteredDialect() {
    assertEquals("postgres", dialect.name());
  }

  @Test
  void supportsEveryNativeConstructTheCompilerEmits() {
    for (Dialect.SqlFeature feature : Dialect.SqlFeature.values()) {
      assertTrue(dialect.supportsNative(feature), feature.name());
    }
  }

  @Test
  void samplesWholeFieldsBecausePostgresHasNoTry() {
    assertTrue(dialect.samplesWholeFields());
    // Deferred sampling needs a NULL-on-error marker, which PostgreSQL cannot express.
    assertThrows(
        UnsupportedOperationException.class,
        () -> dialect.failedSample(null, java.util.Collections.emptyList()));
  }

  @Test
  void unquotedIdentifiersFoldToLowerCaseAndQuotedOnesKeepTheirSpelling() {
    assertEquals("amount", render("AMOUNT"));
    assertEquals("orders.amount", render("Orders.Amount"));
    assertEquals("\"MyCol\"", render("\"MyCol\""));
  }

  @Test
  void quotesIdentifiersWithDoubledDoubleQuotes() {
    assertEquals("\"region\"", dialect.quoteIdentifier("region"));
    assertEquals("\"a\"\"b\"", dialect.quoteIdentifier("a\"b"));
  }

  @Test
  void doublePrecisionCastKeepsThePostgresTypeName() {
    // Calcite renders DOUBLE PRECISION as DOUBLE, which PostgreSQL rejects.
    assertEquals("CAST(x AS DOUBLE PRECISION)", render("CAST(x AS DOUBLE PRECISION)"));
    assertEquals("CAST(x AS DOUBLE PRECISION)", render("CAST(x AS DOUBLE)"));
  }

  @Test
  void otherCastTypesKeepTheirSpelling() {
    assertEquals("CAST(x AS DECIMAL)", render("CAST(x AS NUMERIC)"));
    assertEquals("CAST(x AS BIGINT)", render("CAST(x AS BIGINT)"));
    assertEquals("CAST(x AS text)", render("CAST(x AS TEXT)"));
  }

  @Test
  void greatestAndLeastAreWrittenUnquoted() {
    // PostgreSQL spells both as syntax, so a quoted name resolves to no function.
    assertEquals("GREATEST(a, b)", render("GREATEST(a, b)"));
    assertEquals("LEAST(a, b)", render("LEAST(a, b)"));
  }

  @Test
  void nativeDatePartsRoundTrip() {
    assertEquals("EXTRACT(ISODOW FROM d)", render("EXTRACT(ISODOW FROM d)"));
    assertEquals("EXTRACT(DOW FROM d)", render("EXTRACT(DOW FROM d)"));
    assertEquals("EXTRACT(DOY FROM d)", render("EXTRACT(DOY FROM d)"));
    assertEquals("EXTRACT(EPOCH FROM d)", render("EXTRACT(EPOCH FROM d)"));
  }

  @Test
  void nativePredicatesAndAggregatesRoundTrip() {
    assertEquals("name ILIKE '%a%'", render("name ILIKE '%a%'"));
    assertEquals("a IS DISTINCT FROM b", render("a IS DISTINCT FROM b"));
    assertEquals("a IS NOT DISTINCT FROM b", render("a IS NOT DISTINCT FROM b"));
    assertEquals("SUM(x) FILTER (WHERE y > 0)", render("SUM(x) FILTER (WHERE y > 0)"));
    assertEquals("ANY_VALUE(x)", render("ANY_VALUE(x)"));
    assertEquals("STRING_AGG(x, ',' ORDER BY x)", render("STRING_AGG(x, ',' ORDER BY x)"));
    assertEquals(
        "PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY x)",
        render("PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY x)"));
  }

  @Test
  void stringLiteralsKeepBackslashesAndDoubleApostrophes() {
    // PostgreSQL reads a backslash literally under standard_conforming_strings.
    assertEquals("'a\\b'", render("'a\\b'"));
    assertEquals("'it''s'", render("'it''s'"));
  }

  @Test
  void recognizesCatalogAggregates() {
    for (String aggregate :
        List.of(
            "ANY_VALUE",
            "ARRAY_AGG",
            "AVG",
            "BOOL_AND",
            "COUNT",
            "MAX",
            "MIN",
            "PERCENTILE_CONT",
            "STDDEV",
            "STRING_AGG",
            "SUM",
            "VAR_SAMP")) {
      assertTrue(dialect.isBuiltInAggregate(name(aggregate)), aggregate);
    }
  }

  @Test
  void rejectsNamesPostgresCannotAggregate() {
    // PostgreSQL has no MEDIAN, and these ordered-set names require WITHIN GROUP or OVER.
    for (String missing : List.of("MEDIAN", "RANK", "DENSE_RANK", "CUME_DIST", "PERCENT_RANK")) {
      assertFalse(dialect.isBuiltInAggregate(name(missing)), missing);
    }
  }

  @Test
  void declaresACompleteCatalogSoTheStandardTableCannotWidenIt() {
    // Calcite's standard table also carries aggregates PostgreSQL lacks. Trusting it would let the
    // compiler emit SQL that fails at execution.
    assertTrue(dialect.hasCompleteFunctionCatalog());
    for (String absent :
        List.of(
            "APPROX_COUNT_DISTINCT",
            "ARG_MAX",
            "ARG_MIN",
            "COLLECT",
            "FUSION",
            "JSON_OBJECTAGG",
            "LISTAGG",
            "SINGLE_VALUE",
            "SOME")) {
      assertFalse(dialect.isBuiltInAggregate(name(absent)), absent);
    }
  }

  @Test
  void recognizesCatalogScalarsAndSyntaxForms() {
    for (String scalar :
        List.of(
            "ABS",
            "CONCAT",
            "DATE_PART",
            "DATE_TRUNC",
            "FLOOR",
            "GEN_RANDOM_UUID",
            "LENGTH",
            "RANDOM",
            "ROUND",
            "SPLIT_PART",
            "STRPOS",
            "TO_CHAR")) {
      assertTrue(dialect.isBuiltInScalar(name(scalar)), scalar);
    }
    for (String form : List.of("COALESCE", "NULLIF", "GREATEST", "LEAST", "TRIM", "CAST")) {
      assertTrue(dialect.isBuiltInScalar(name(form)), form);
    }
  }

  @Test
  void aggregatesAreNotScalars() {
    assertFalse(dialect.isBuiltInScalar(name("SUM")));
    assertFalse(dialect.isBuiltInScalar(name("ANY_VALUE")));
  }

  @Test
  void qualifiedNamesAreNotBuiltIn() {
    SqlIdentifier qualified = new SqlIdentifier(List.of("pg_catalog", "abs"), SqlParserPos.ZERO);
    assertFalse(dialect.isBuiltInScalar(qualified));
    assertFalse(dialect.isBuiltInAggregate(qualified));
  }

  @Test
  void volatileFunctionsAreSampledAndCatalogFunctionsAreNot() {
    assertTrue(dialect.isVolatileFunction(call("RANDOM")));
    assertTrue(dialect.isVolatileFunction(call("GEN_RANDOM_UUID")));
    assertTrue(dialect.isVolatileFunction(call("CLOCK_TIMESTAMP")));
    assertFalse(dialect.isVolatileFunction(call("ABS")));
    assertFalse(dialect.isVolatileFunction(call("SUM")));
  }

  @Test
  void unknownFunctionsAreTreatedAsVolatile() {
    // An undeclared function's determinism is unknown at compile time.
    assertTrue(dialect.isVolatileFunction(call("DEPLOYMENT_UDF")));
  }

  @Test
  void emptyAggregatesKeepTheirCorrelatedEvaluation() {
    SqlNode aggregate = dialect.parseExpression("SUM(x)", "test");
    assertFalse(dialect.canComputeEmptyAggregateEagerly(aggregate));
  }

  @Test
  void branchMarkersUseBoolOrBecausePostgresCannotMaxABoolean() {
    // PostgreSQL rejects max(boolean); bool_or reports whether any row matches and is NULL for
    // an empty group, which the renderer reads as an absent branch.
    SqlNode marker = dialect.anyTrue(parse("branch_id = 1"));
    assertEquals("bool_or(branch_id = 1)", dialect.render(marker));
  }

  @Test
  void sortKeysPlaceNullsLikePostgresDoes() {
    // PostgreSQL puts NULLs last for ASC and first for DESC, which is the compiler's default.
    assertEquals("x NULLS LAST", renderSort("x", false, null));
    assertEquals("x DESC NULLS FIRST", renderSort("x", true, null));
    assertEquals("x NULLS FIRST", renderSort("x", false, Boolean.TRUE));
    assertEquals("x DESC NULLS LAST", renderSort("x", true, Boolean.FALSE));
  }

  @Test
  void unsupportedSyntaxIsRejectedRatherThanRewritten() {
    for (String expression :
        List.of("x::numeric", "name ~ '^a'", "a @> b", "a && b", "j -> 'a'")) {
      DialectException failure =
          assertThrows(
              DialectException.class, () -> dialect.parseExpression(expression, "test"), expression);
      assertEquals("E_INVALID_EXPRESSION", failure.getCode(), expression);
    }
  }

  @Test
  void subqueriesAndParametersAreRejectedInExpressions() {
    for (String expression : List.of("EXISTS (SELECT 1)", "(SELECT MAX(x) FROM t)", "?")) {
      DialectException failure =
          assertThrows(
              DialectException.class, () -> dialect.parseExpression(expression, "test"), expression);
      assertTrue(
          failure.getCode().equals("E_INVALID_QUERY") || failure.getCode().equals("E_INVALID_EXPRESSION"),
          expression + " -> " + failure.getCode());
    }
  }

  private String renderSort(String key, boolean descending, Boolean nullsFirst) {
    return dialect.render(dialect.sortKey(dialect.parseExpression(key, "test"), descending, nullsFirst));
  }

  private static org.apache.calcite.sql.SqlCall call(String function) {
    return (org.apache.calcite.sql.SqlCall) parse(function + "(x)");
  }

  private static SqlNode parse(String text) {
    return PostgresDialect.INSTANCE.parseExpression(text, "test");
  }
}
