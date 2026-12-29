/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import java.util.List;
import java.util.function.UnaryOperator;
import javax.annotation.Nullable;
import org.apache.calcite.avatica.util.Casing;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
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
    /** Explicit ordering of nulls. */
    EXPLICIT_NULL_ORDERING,
    /** FILTER on an aggregate call. */
    AGGREGATE_FILTER,
    /** Correlated derived tables introduced with LATERAL. */
    LATERAL_SUBQUERY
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
   * Keeps conditional guards with volatile field computations during source projection.
   *
   * @return whether the dialect samples a complete field instead of extracting volatile calls
   */
  default boolean samplesWholeFields() {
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
   * Reports whether {@link #isBuiltInScalar} and {@link #isBuiltInAggregate} enumerate the whole
   * function catalog of the target engine.
   *
   * <p>When true, the binder does not widen those answers with Calcite's standard operator table,
   * so a name the engine lacks is rejected while compiling instead of failing at execution. A
   * dialect whose lists are only a subset must leave this false. Window detection keeps consulting
   * the standard table either way, because rejecting a window-only name as an unknown function
   * would hide the accurate window diagnostic.
   *
   * @return whether the dialect's own lists are the complete catalog
   */
  default boolean hasCompleteFunctionCatalog() {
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
   * Reports native FILTER support for a specific aggregate, including its modifiers.
   *
   * @param aggregate aggregate before applying the filter
   * @return whether native FILTER preserves this aggregate's semantics
   */
  default boolean supportsAggregateFilter(SqlCall aggregate) {
    return supportsNative(SqlFeature.AGGREGATE_FILTER);
  }

  /**
   * Allows an empty-input aggregate to be computed in an uncorrelated one-row relation. A dialect
   * must only enable this for aggregates whose empty evaluation cannot introduce an error when the
   * missing-branch value is not read.
   *
   * @param aggregate bound aggregate component
   * @return whether it is safe to compute its empty result eagerly
   */
  default boolean canComputeEmptyAggregateEagerly(SqlNode aggregate) {
    return false;
  }

  /**
   * Aggregates a boolean over the rows of one group, so a group reports whether any row satisfies
   * the predicate. An empty group yields NULL, which the caller reads as absent.
   *
   * @param predicate boolean expression evaluated per row
   * @return aggregate call that is true when at least one row satisfies the predicate
   */
  default SqlNode anyTrue(SqlNode predicate) {
    return SqlStdOperatorTable.MAX.createCall(predicate.getParserPosition(), predicate);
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
   * Parses an expression while allowing the binder to protect model references. Dialects may
   * normalize native literal tokens before invoking the rewrite so data is never read as a name.
   *
   * @param text expression in the target dialect
   * @param location diagnostic location
   * @param references rewrite of model references outside literal tokens
   * @return parsed expression tree
   */
  default SqlNode parseExpression(String text, String location, UnaryOperator<String> references) {
    return parseExpression(references.apply(text), location);
  }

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
