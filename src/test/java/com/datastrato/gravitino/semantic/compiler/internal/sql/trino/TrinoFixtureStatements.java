/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.grammar.SqlBaseLexer;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.grammar.SqlBaseParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.antlr.v4.runtime.BailErrorStrategy;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Token;

/** Reads complete Trino statements from fixture setup files for the target-engine runner. */
public final class TrinoFixtureStatements {
  private TrinoFixtureStatements() {}

  public static void main(String[] files) throws IOException {
    List<String> statements = new ArrayList<>();
    for (String file : files) {
      SqlBaseLexer lexer = new SqlBaseLexer(CharStreams.fromPath(Path.of(file)));
      CommonTokenStream tokens = new CommonTokenStream(lexer);
      SqlBaseParser parser = new SqlBaseParser(tokens);
      parser.setErrorHandler(new BailErrorStrategy());
      while (tokens.LA(1) != Token.EOF) {
        if (tokens.LA(1) == SqlBaseLexer.SEMICOLON) {
          tokens.consume();
          continue;
        }
        statements.add(tokens.getText(parser.statement()));
        if (tokens.LA(1) != SqlBaseLexer.SEMICOLON && tokens.LA(1) != Token.EOF) {
          throw new IllegalArgumentException("Expected statement delimiter in " + file);
        }
      }
    }
    new ObjectMapper().writeValue(System.out, statements);
  }
}
