/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.calcite;

import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.google.common.collect.ImmutableSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDynamicParam;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLambda;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.parser.SqlParseException;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.pretty.SqlPrettyWriter;
import org.apache.calcite.sql.util.SqlBasicVisitor;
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
    List<SqlNode> replacements = new ArrayList<>();
    Set<String> captured = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    SqlNode result =
        node.accept(
            new ScopedIdentifiers(
                Collections.emptyMap(),
                (id, locals) -> {
                  SqlNode replacement = resolve.apply(id);
                  replacements.add(replacement);
                  if (replacement != id && !locals.isEmpty()) {
                    collectCapturedNames(replacement, locals, captured);
                  }
                  return replacement;
                }));
    if (captured.isEmpty()) {
      return result;
    }

    Set<String> occupied = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    result.accept(
        new SqlBasicVisitor<Void>() {
          @Override
          public Void visit(SqlIdentifier id) {
            occupied.add(id.names.get(0));
            return null;
          }
        });
    Map<String, String> renames = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    for (String name : captured) {
      String fresh = name + "_";
      while (!occupied.add(fresh)) {
        fresh += "_";
      }
      renames.put(name, fresh);
    }
    // Rename the original bound references before inserting the already-resolved free ones.
    Iterator<SqlNode> values = replacements.iterator();
    return node.accept(new ScopedIdentifiers(renames, (id, locals) -> values.next()));
  }

  // An expanded field can itself contain lambdas. Only its free references can be captured.
  private static void collectCapturedNames(
      SqlNode replacement, Set<String> locals, Set<String> captured) {
    replacement.accept(
        new ScopedIdentifiers(
            Collections.emptyMap(),
            (id, ignored) -> {
              String name = id.names.get(0);
              if (locals.contains(name)) {
                captured.add(name);
              }
              return id;
            }));
  }

  private static final class ScopedIdentifiers extends SqlShuttle {
    private final Set<String> locals = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    private final Map<String, String> renames;
    private final BiFunction<SqlIdentifier, Set<String>, SqlNode> resolve;

    ScopedIdentifiers(
        Map<String, String> renames, BiFunction<SqlIdentifier, Set<String>, SqlNode> resolve) {
      this.renames = renames;
      this.resolve = resolve;
    }

    private SqlIdentifier rename(SqlIdentifier id) {
      String name = renames.get(id.names.get(0));
      return name == null ? id : id.setName(0, name);
    }

    @Override
    public SqlNode visit(SqlIdentifier id) {
      if (locals.contains(id.names.get(0))) {
        return rename(id);
      }
      return id.isStar() || isNiladicFunction(id) ? id : resolve.apply(id, locals);
    }

    @Override
    public SqlNode visit(SqlCall call) {
      if (call instanceof SqlLambda) {
        SqlLambda lambda = (SqlLambda) call;
        Set<String> saved = new LinkedHashSet<>(locals);
        SqlNodeList parameters = lambda.getParameters();
        for (SqlNode parameter : parameters) {
          locals.add(((SqlIdentifier) parameter).getSimple());
        }
        SqlNodeList names = renames.isEmpty() ? parameters : (SqlNodeList) parameters.accept(this);
        SqlNode body = lambda.getExpression().accept(this);
        locals.clear();
        locals.addAll(saved);
        return body == lambda.getExpression() && names == parameters
            ? lambda
            : new SqlLambda(lambda.getParserPosition(), names, body);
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
  }
}
