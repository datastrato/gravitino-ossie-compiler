/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.grammar.SqlBaseBaseVisitor;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.grammar.SqlBaseLexer;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.grammar.SqlBaseParser;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlCharStringLiteral;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.parser.SqlParserPos;

/** A complete native dataset query embedded as a relation in the outer Calcite tree. */
final class TrinoInlineQuery extends SqlBaseBaseVisitor<Void> {
  // A source query is a relation with its own scope. The compiler only binds columns outside it.
  private static final SqlSpecialOperator INLINE_QUERY =
      new SqlSpecialOperator("TRINO QUERY", SqlKind.SELECT, 0) {
        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
          SqlCharStringLiteral source = call.operand(0);
          writer.print(source.getValueAs(String.class));
        }
      };

  private final CommonTokenStream tokens;

  private TrinoInlineQuery(CommonTokenStream tokens) {
    this.tokens = tokens;
  }

  /** Parse the same query rule that Trino permits between the parentheses of a derived table. */
  static SqlNode parse(String sql) {
    CommonTokenStream tokens = new CommonTokenStream(new SqlBaseLexer(CharStreams.fromString(sql)));
    SqlBaseParser parser = TrinoSyntax.parser(tokens);
    SqlBaseParser.QueryContext query;
    try {
      query = parser.query();
    } catch (ParseCancellationException e) {
      throw invalidSource(parser.getCurrentToken());
    }
    if (parser.getCurrentToken().getType() != Token.EOF) {
      throw invalidSource(parser.getCurrentToken());
    }
    // Trino's grammar recognizes these invalid identifiers to provide a parser diagnostic.
    for (Token token : tokens.getTokens()) {
      int type = token.getType();
      if (type == SqlBaseLexer.BACKQUOTED_IDENTIFIER
          || type == SqlBaseLexer.DIGIT_IDENTIFIER
          || (type == SqlBaseLexer.QUOTED_IDENTIFIER && token.getText().length() == 2)) {
        throw invalidSource(token);
      }
    }
    new TrinoInlineQuery(tokens).visit(query);
    // The parsed interval excludes trailing line comments that could consume the outer alias.
    SqlParserPos pos = SqlParserPos.ZERO;
    return INLINE_QUERY.createCall(pos, SqlLiteral.createCharString(tokens.getText(query), pos));
  }

  private static DialectException invalidSource(Token token) {
    return new DialectException(
        "E_INVALID_MODEL",
        "Expected a single Trino query at line "
            + token.getLine()
            + ", column "
            + (token.getCharPositionInLine() + 1),
        "source",
        null);
  }

  @Override
  public Void visitBinaryLiteral(SqlBaseParser.BinaryLiteralContext ctx) {
    return validateLiteral(ctx);
  }

  @Override
  public Void visitUnicodeStringLiteral(SqlBaseParser.UnicodeStringLiteralContext ctx) {
    return validateLiteral(ctx);
  }

  @Override
  public Void visitTypeConstructor(SqlBaseParser.TypeConstructorContext ctx) {
    if (ctx.identifier() != null && "DECIMAL".equalsIgnoreCase(ctx.identifier().getText())) {
      return validateLiteral(ctx);
    }
    return super.visitTypeConstructor(ctx);
  }

  // The grammar accepts the literal token before checking its payload. Reuse the checks
  // for model fields so the same malformed literal also produces a source diagnostic.
  private Void validateLiteral(ParserRuleContext ctx) {
    try {
      TrinoDialect.INSTANCE.parseExpression(tokens.getText(ctx), "source");
    } catch (DialectException e) {
      throw new DialectException("E_INVALID_MODEL", e.getMessage(), "source", null);
    }
    return null;
  }

  @Override
  public Void visitCast(SqlBaseParser.CastContext ctx) {
    TrinoSyntax.validateTypeArguments(ctx.type(), "E_INVALID_MODEL", "source");
    return visit(ctx.expression());
  }
}
