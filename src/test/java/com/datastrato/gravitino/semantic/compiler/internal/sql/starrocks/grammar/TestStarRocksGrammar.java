/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks.grammar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.junit.jupiter.api.Test;

class TestStarRocksGrammar {
  private static final BaseErrorListener ERRORS =
      new BaseErrorListener() {
        @Override
        public void syntaxError(
            Recognizer<?, ?> recognizer,
            Object token,
            int line,
            int column,
            String message,
            RecognitionException cause) {
          throw new IllegalArgumentException(line + ":" + column + ": " + message, cause);
        }
      };

  private static StarRocksLexer lexer(String text) {
    StarRocksLexer lexer = new StarRocksLexer(CharStreams.fromString(text));
    lexer.removeErrorListeners();
    lexer.addErrorListener(ERRORS);
    return lexer;
  }

  private static StarRocksParser parser(String text) {
    StarRocksParser parser = new StarRocksParser(new CommonTokenStream(lexer(text)));
    parser.removeErrorListeners();
    parser.addErrorListener(ERRORS);
    return parser;
  }

  @Test
  void parsesNativeQueriesAndQuotedUnicodeIdentifiers() {
    for (String sql :
        List.of(
            "SELECT `地区`, COUNT(*) FROM `目录`.`库`.`表` GROUP BY `地区` LIMIT 2 OFFSET 1",
            "SELECT ARRAY_MAP(X -> X + 1, [1, 2]), CAST('2026-12-09' AS DATETIME)",
            "SELECT ARRAY_AGG(V ORDER BY K DESC) FROM T",
            "SELECT 1;")) {
      StarRocksParser parser = parser(sql);
      parser.sqlStatements();
      assertEquals(0, parser.getNumberOfSyntaxErrors());
    }
  }

  @Test
  void parsesNativeExpressionsThroughEof() {
    for (String sql :
        List.of(
            "A <=> B",
            "CAST(V AS DECIMAL256(50, 4))",
            "ARRAY_MAP(X -> X + 1, [1, 2])",
            "(5 & 3) | (1 BITSHIFTLEFT 3)")) {
      StarRocksParser parser = parser(sql);
      parser.expressionSingleton();
      assertEquals(0, parser.getNumberOfSyntaxErrors());
    }
  }

  @Test
  void rejectsMalformedSyntaxAndTrailingExpressionTokens() {
    assertThrows(IllegalArgumentException.class, () -> parser("SELECT FROM").sqlStatements());
    assertThrows(IllegalArgumentException.class, () -> parser("CAST(V AS)").expressionSingleton());
    assertThrows(IllegalArgumentException.class, () -> parser("1 2").expressionSingleton());
  }

  @Test
  void preservesDefaultAndExplicitPipesModes() {
    StarRocksLexer defaultMode = lexer("||");
    assertEquals(StarRocksLexer.LOGICAL_OR, defaultMode.nextToken().getType());
    StarRocksLexer concatMode = lexer("||");
    concatMode.setSqlMode(32L | (1L << 1));
    assertEquals(StarRocksParser.CONCAT, concatMode.nextToken().getType());
  }
}
