/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.calcite;

import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.google.common.collect.ImmutableSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDynamicParam;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLambda;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParseException;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.pretty.SqlPrettyWriter;
import org.apache.calcite.sql.util.SqlShuttle;

/**
 * Reusable expression parsing and validation for Calcite-based dialects.
 *
 * <p>The caller supplies the parser configuration and rendering dialect. This helper enforces the
 * compiler's expression-only contract; native function and type validation remain with the engine.
 * Instances can be reused across requests.
 */
public final class CalciteExpressions {
  private final SqlParser.Config config;
  private final SqlDialect dialect;

  /**
   * Creates an expression parser and formatter.
   *
   * @param config dialect-specific parser configuration, including quoting and identifier casing
   * @param dialect dialect used to render expressions
   */
  public CalciteExpressions(SqlParser.Config config, SqlDialect dialect) {
    this.config = config;
    this.dialect = dialect;
  }

  /**
   * Parses one expression and rejects unsupported query constructs.
   *
   * @param text expression text
   * @param location diagnostic location
   * @return parsed expression
   */
  public SqlNode expression(String text, String location) {
    requireText(text, location);
    try {
      SqlNode result = SqlParser.create(text, config).parseExpression();
      validate(result, location);
      return result;
    } catch (SqlParseException e) {
      throw failure(e, location);
    }
  }

  /**
   * Formats an expression as the dialect writes it.
   *
   * @param node expression to render
   * @return expression text
   */
  public String render(SqlNode node) {
    return new SqlPrettyWriter(
            SqlPrettyWriter.config()
                .withDialect(dialect)
                .withQuoteAllIdentifiers(false)
                .withClauseStartsLine(false))
        .format(node);
  }

  private static void validate(SqlNode node, String location) {
    node.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlCall call) {
            if (call.getKind().belongsTo(SqlKind.QUERY) || call.getKind() == SqlKind.EXISTS) {
              throw new DialectException(
                  "E_INVALID_QUERY", "Subqueries are not supported in expressions", location, null);
            }
            return super.visit(call);
          }

          @Override
          public SqlNode visit(SqlDynamicParam parameter) {
            throw new DialectException(
                "E_INVALID_QUERY",
                "Supply literal values instead of query parameters",
                location,
                null);
          }
        });
  }

  private static void requireText(String text, String location) {
    if (text == null || text.trim().isEmpty()) {
      throw invalid(location, "Expression must not be empty");
    }
  }

  private static DialectException failure(SqlParseException error, String location) {
    return new DialectException("E_INVALID_EXPRESSION", error.getMessage(), location, null);
  }

  private static DialectException invalid(String location, String message) {
    return new DialectException("E_INVALID_QUERY", message, location, null);
  }

  // Calcite parses these parenthesis-free functions as plain identifiers.
  private static final Set<String> NILADIC_FUNCTIONS =
      ImmutableSet.of(
          "CURRENT_CATALOG",
          "CURRENT_DATE",
          "CURRENT_PATH",
          "CURRENT_SCHEMA",
          "CURRENT_TIME",
          "CURRENT_TIMESTAMP",
          "CURRENT_USER",
          "LOCALTIME",
          "LOCALTIMESTAMP");

  private static boolean isNiladicFunction(SqlIdentifier identifier) {
    // A quoted name is a real column.
    return identifier.isSimple()
        && !identifier.getComponentParserPosition(0).isQuoted()
        && NILADIC_FUNCTIONS.contains(identifier.getSimple().toUpperCase(Locale.ROOT));
  }

  /**
   * Rewrites free identifiers without capturing lambda parameters.
   * @param node expression tree
   * @param resolve mapping for each free reference
   * @return rewritten expression
   */
  public static SqlNode mapIdentifiers(SqlNode node, Function<SqlIdentifier, SqlNode> resolve) {
    return node.accept(
        new SqlShuttle() {
          private final Set<String> locals = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

          @Override
          public SqlNode visit(SqlIdentifier identifier) {
            if (identifier.isStar()
                || locals.contains(identifier.names.get(0))
                || isNiladicFunction(identifier)) {
              return identifier;
            }
            return resolve.apply(identifier);
          }

          @Override
          public SqlNode visit(SqlCall call) {
            if (call instanceof SqlLambda) {
              SqlLambda lambda = (SqlLambda) call;
              Set<String> saved = new LinkedHashSet<>(locals);
              for (SqlNode parameter : lambda.getParameters()) {
                locals.add(((SqlIdentifier) parameter).getSimple());
              }
              SqlNode body = lambda.getExpression().accept(this);
              locals.clear();
              locals.addAll(saved);
              return body == lambda.getExpression()
                  ? lambda
                  : new SqlLambda(lambda.getParserPosition(), lambda.getParameters(), body);
            }
            if (call.getKind() == SqlKind.DOT) {
              // The right operand names a member of the row produced by the left operand.
              SqlNode row = call.operand(0).accept(this);
              return row == call.operand(0)
                  ? call
                  : call.getOperator().createCall(call.getParserPosition(), row, call.operand(1));
            }
            return super.visit(call);
          }
        });
  }
}
