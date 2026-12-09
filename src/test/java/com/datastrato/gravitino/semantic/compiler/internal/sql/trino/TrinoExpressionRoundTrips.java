/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import com.datastrato.gravitino.semantic.compiler.internal.binding.ExpressionBinder;
import com.datastrato.gravitino.semantic.compiler.internal.binding.Identifiers;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.grammar.SqlBaseLexer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.trino.sql.ReservedIdentifiers;
import io.trino.sql.parser.SqlParser;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStreamRewriter;
import org.apache.calcite.sql.SqlNode;

/** Runs the same native-expression comparisons with the unit-test or target-engine parser. */
public final class TrinoExpressionRoundTrips {
  private TrinoExpressionRoundTrips() {}

  static void verify(SqlParser parser) {
    TrinoDialect adapter = TrinoDialect.INSTANCE;
    for (String source :
        List.of(
            "ARRAY[1, 2]",
            "ROW(1, 'a')",
            "TRY_CAST('bad' AS INTEGER)",
            "TIMESTAMP '2024-01-01 23:30:00 America/New_York' AT TIME ZONE 'UTC'",
            "SUM(amount) FILTER (WHERE amount > 0)",
            "any_match(orders.amounts, x -> x > 0)",
            "filter(ARRAY[-1, 2], x -> x > 0)",
            "1e0 / -0e0 < 0e0",
            "1.00000000000000011103e0 > 1e0",
            "IPADDRESS '192.0.2.1'",
            "timezone_hour(t)",
            "day(t)",
            "normalize(trim(s, 'x'), NFD)",
            "CAST(ROW(1, 2) AS ROW(BIGINT, BIGINT))[2]",
            "CASE floor(rand() * 2) WHEN 0 THEN 11 WHEN 1 THEN 22 ELSE 99 END")) {
      String rendered = adapter.render(adapter.parseExpression(source, "test"));
      assertSameTree(parser, source, rendered, "native expression");
    }
  }

  private static void assertSameTree(
      SqlParser parser, String source, String rendered, String origin) {
    if (!parser.createExpression(source).equals(parser.createExpression(rendered))) {
      throw new AssertionError(origin + ": expression tree changed: " + source + " -> " + rendered);
    }
  }

  // A logical member can use a reserved Trino word. Delimit just those names on both
  // sides before the native parser compares the original and rendered expressions.
  private static String quoteModelKeywords(String sql, Set<String> datasets) {
    CommonTokenStream tokens = new CommonTokenStream(new SqlBaseLexer(CharStreams.fromString(sql)));
    TokenStreamRewriter result = new TokenStreamRewriter(tokens);
    while (tokens.LA(1) != Token.EOF) {
      Token first = tokens.LT(1);
      Token previous = tokens.LT(-1);
      if ((previous == null || !".".equals(previous.getText()))
          && datasets.contains(Identifiers.normalize(first.getText()))
          && ".".equals(tokens.LT(2).getText())) {
        for (Token name : List.of(first, tokens.LT(3))) {
          if (ReservedIdentifiers.reserved(name.getText())) {
            result.replace(name, TrinoDialect.INSTANCE.quoteIdentifier(name.getText()));
          }
        }
      }
      tokens.consume();
    }
    return result.getText();
  }

  public static void main(String[] args) throws IOException {
    String parserJar =
        SqlParser.class.getProtectionDomain().getCodeSource().getLocation().getPath();
    if (!parserJar.endsWith("/io.trino_trino-parser-478.jar")) {
      throw new AssertionError("Expected the engine's Trino 478 parser, loaded " + parserJar);
    }
    SqlParser parser = new SqlParser();
    verify(parser);
    TrinoDialect dialect = TrinoDialect.INSTANCE;
    // Exercise the compiler alongside the target engine's parser.
    for (String query :
        List.of(
            "SELECT 10 AS amount UNION ALL SELECT 1_000",
            "SELECT 10 AS amount UNION ALL SELECT 0xFF",
            "WITH t(date) AS (SELECT DATE '2024-03-14') SELECT EXTRACT(DAY FROM date) AS day FROM"
                + " t",
            "SELECT a, b FROM t GROUP BY (a, b)",
            "SELECT n FROM t ORDER BY n + BIGINT '0' FETCH FIRST ROW WITH TIES",
            "SELECT [[1, 2], [3, 4]][2][1], execute FROM t",
            "SELECT count(*) FROM t GROUP BY AUTO")) {
      String sql = dialect.renderQuery(dialect.parseInlineQuery(query));
      if (!parser
          .createStatement(query)
          .equals(parser.createStatement(sql.substring(0, sql.length() - 1)))) {
        throw new AssertionError(query + " rendered as " + sql);
      }
    }
    int matched = 0, rejected = 0;
    for (JsonNode entry : new ObjectMapper().readTree(System.in)) {
      String source = entry.get("sql").asText();
      String origin = entry.get("origin").asText();
      String location = entry.get("location").asText();
      String expectedError = entry.path("error").asText("");
      Set<String> datasets = new HashSet<>();
      entry.get("datasets").forEach(name -> datasets.add(Identifiers.normalize(name.asText())));
      SqlNode tree;
      try {
        tree =
            ExpressionBinder.parseUnbound(
                source, location, dialect, name -> datasets.contains(Identifiers.normalize(name)));
      } catch (DialectException e) {
        if (!e.getCode().equals(expectedError) || !e.getLocation().equals(location)) {
          throw new AssertionError(origin + ": " + source, e);
        }
        rejected++;
        continue;
      }
      if (!expectedError.isEmpty()) {
        throw new AssertionError(origin + ": expected " + expectedError + " for " + source);
      }
      assertSameTree(
          parser,
          quoteModelKeywords(source, datasets),
          quoteModelKeywords(dialect.render(tree), datasets),
          origin);
      matched++;
    }
    if (matched == 0) {
      throw new AssertionError("Empty Trino expression corpus");
    }
    System.out.println(
        "Trino 478 matched "
            + matched
            + " expression trees and verified "
            + rejected
            + " expected parser diagnostics");
  }
}
