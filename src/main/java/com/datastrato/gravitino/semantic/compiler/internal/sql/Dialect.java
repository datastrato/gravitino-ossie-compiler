/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import java.util.List;
import javax.annotation.Nullable;
import org.apache.calcite.avatica.util.Casing;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.parser.SqlParseException;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.SqlParserPos;

/**
 * Target-engine dialect support for expression parsing and SQL rendering.
 *
 * <p>Implementations must be stateless and safe to reuse across requests. Dialect-specific
 * limitations are reported with {@link DialectException} during parsing or rendering, never by
 * silently changing the query's semantics.
 */
public interface Dialect {
  /** SQL constructs that admit a native spelling or an equivalent shared rewrite. */
  enum SqlFeature {
    /** Equality of nullable keys. */
    NULL_SAFE_EQUALITY,
    /** Explicit ordering of nulls. */
    EXPLICIT_NULL_ORDERING,
    /** FILTER on an aggregate call. */
    AGGREGATE_FILTER
  }

  /**
   * @param name function identifier as parsed
   * @return whether a built-in function can be resolved under this qualifier
   */
  default boolean isBuiltInNamespace(SqlIdentifier name) {
    return name.isSimple();
  }

  /**
   * @param name native function, with its catalog and schema when qualified
   * @return whether this dialect recognizes the function as scalar
   */
  default boolean isBuiltInScalar(SqlIdentifier name) {
    return false;
  }

  /**
   * @param call parsed native function
   * @return whether the function can produce a new value on every call with the same arguments
   */
  default boolean isVolatileFunction(SqlCall call) {
    return false;
  }

  /**
   * Protects a volatile sample computed before the caller's condition. SQL NULL marks a failure
   * that is raised only if the caller reads the sample.
   *
   * @param value wrapped row whose value may raise an evaluation error
   * @return native expression returning NULL on an evaluation error
   */
  default SqlNode tryValue(SqlNode value) {
    SqlParserPos pos = value.getParserPosition();
    SqlUnresolvedFunction op =
        new SqlUnresolvedFunction(
            new SqlIdentifier("TRY", pos), null, null, null, null, SqlFunctionCategory.SYSTEM);
    return op.createCall(pos, value);
  }

  /**
   * @param call original volatile computation
   * @param inputs deterministic input expressions whose native errors can be preserved
   * @return a scalar expression that raises a catchable evaluation error without resampling
   */
  default SqlNode failedSample(SqlCall call, List<SqlNode> inputs) {
    throw new UnsupportedOperationException(
        "Dialect does not support reporting failures in volatile samples");
  }

  /**
   * @param name function identifier as parsed, including its qualifiers
   * @return whether this dialect provides this aggregate
   */
  default boolean isBuiltInAggregate(SqlIdentifier name) {
    return false;
  }

  /**
   * Reports native support for a SQL operation.
   *
   * @param feature SQL construct to render
   * @return whether the native spelling preserves the requested semantics
   */
  default boolean supportsNative(SqlFeature feature) {
    return true;
  }

  /**
   * Parses a declared source as one table identifier or one read-only query.
   *
   * @param source declared table identifier or inline query
   * @return table identifier or derived query tree
   */
  default SqlNode parseSource(String source) {
    String trimmed = source.trim();
    SqlIdentifier table = OssieSource.parseIdentifier(trimmed);
    if (table != null) {
      if (!trimmed.equals(source)) {
        throw new DialectException(
            "E_INVALID_MODEL", "Invalid table identifier: " + source, "source", null);
      }
      return table;
    }
    return parseInlineQuery(source);
  }

  /**
   * Parses a dataset's inline query using this dialect's syntax.
   *
   * @param source SQL text after named tables have been handled
   * @return a single read-only query
   */
  default SqlNode parseInlineQuery(String source) {
    SqlParser.Config config =
        SqlParser.config().withUnquotedCasing(Casing.UNCHANGED).withQuotedCasing(Casing.UNCHANGED);
    return parseReadOnlyQuery(source, config);
  }

  /**
   * Parses one complete statement and validates its kind before using it as a dataset source.
   *
   * @param source inline SQL text
   * @param config parser configuration for the source dialect
   * @return the parsed query
   */
  static SqlNode parseReadOnlyQuery(String source, SqlParser.Config config) {
    try {
      SqlNode statement = SqlParser.create(source, config).parseStmt();
      if (!statement.isA(SqlKind.QUERY)) {
        throw new DialectException(
            "E_INVALID_MODEL",
            "Expected a dataset query, found " + statement.getKind(),
            "source",
            null);
      }
      return statement;
    } catch (SqlParseException ex) {
      throw new DialectException(
          "E_INVALID_MODEL", "Invalid dataset source: " + ex.getMessage(), "source", null);
    }
  }

  /**
   * Returns the dialect identifier used to select model expression variants.
   *
   * @return dialect identifier, matched ignoring case
   */
  String name();

  /**
   * Parses a scalar expression and rejects unsupported constructs.
   *
   * @param text expression text in this dialect
   * @param location diagnostic location
   * @return parsed expression
   */
  SqlNode parseExpression(String text, String location);

  /**
   * Renders a node as this dialect writes it.
   *
   * @param node expression node
   * @return expression text in this dialect
   */
  String render(SqlNode node);

  /**
   * Formats the complete query as a SQL statement.
   *
   * @param sql complete SQL syntax tree
   * @return complete SQL statement
   */
  default String renderQuery(SqlNode sql) {
    return render(sql) + ";";
  }

  /**
   * Quotes an identifier for this dialect, escaping embedded quote characters.
   *
   * @param identifier dataset or field name
   * @return quoted identifier text
   */
  String quoteIdentifier(String identifier);

  /**
   * Builds a NULL-safe equality between two operands, such as {@code IS NOT DISTINCT FROM} or its
   * dialect-specific equivalent.
   *
   * @param left left operand
   * @param right right operand
   * @return predicate that is true when both operands are NULL
   */
  SqlNode nullSafeEquals(SqlNode left, SqlNode right);

  /**
   * Builds a sort key with explicit direction and NULL placement, so the order does not depend on
   * engine defaults.
   *
   * @param key sort expression
   * @param descending whether to sort descending
   * @param nullsFirst explicit NULL placement, or null for the compiler's default
   * @return sort key with direction and NULL placement applied
   */
  SqlNode sortKey(SqlNode key, boolean descending, @Nullable Boolean nullsFirst);
}
