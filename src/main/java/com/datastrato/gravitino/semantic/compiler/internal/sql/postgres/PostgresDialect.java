/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.postgres;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;

import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
import com.google.common.collect.ImmutableSet;
import com.google.common.io.Resources;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.calcite.avatica.util.Casing;
import org.apache.calcite.avatica.util.Quoting;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.dialect.PostgresqlSqlDialect;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.validate.SqlConformanceEnum;

/**
 * PostgreSQL 16 expression parsing and rendering for the shared semantic planner.
 *
 * <p>The target release is PostgreSQL 16. Generated SQL relies on {@code any_value}, which
 * PostgreSQL 16 introduced, so a PostgreSQL 15 session cannot execute the compiler's output.
 */
public final class PostgresDialect implements Dialect {
  private static final Set<String> AGGREGATES = functionNames("aggregate-functions-16.txt");
  private static final Set<String> SCALARS = functionNames("scalar-functions-16.txt");

  // Calcite has no bool_or operator. PostgreSQL stores the name in lower case, and the renderer
  // quotes every identifier, so the lower-case spelling is the one that resolves.
  private static final SqlUnresolvedFunction BOOL_OR =
      new SqlUnresolvedFunction(
          new SqlIdentifier("bool_or", POS),
          null,
          null,
          null,
          null,
          SqlFunctionCategory.SYSTEM);

  // Calcite resolves these as syntax rather than catalog functions, so they never appear in
  // pg_proc. PostgreSQL accepts each in its parenthesized and parenthesis-free spellings.
  private static final Set<String> SCALAR_FORMS =
      ImmutableSet.of(
          "CAST",
          "COALESCE",
          "CURRENT_DATE",
          "CURRENT_TIME",
          "CURRENT_TIMESTAMP",
          "EXTRACT",
          "GREATEST",
          "LEAST",
          "LOCALTIME",
          "LOCALTIMESTAMP",
          "NULLIF",
          "TRIM",
          "CURRENT_USER",
          "SESSION_USER");

  // PostgreSQL re-evaluates these on every call, so one source row can produce several values.
  private static final Set<String> VOLATILE =
      ImmutableSet.of(
          "RANDOM",
          "GEN_RANDOM_UUID",
          "CLOCK_TIMESTAMP",
          "TIMEOFDAY",
          "NEXTVAL",
          "SETVAL",
          "UUID_GENERATE_V4");

  private static Set<String> functionNames(String resource) {
    ImmutableSet.Builder<String> names = ImmutableSet.builder();
    try {
      for (String line :
          Resources.readLines(
              Resources.getResource(PostgresDialect.class, resource), StandardCharsets.UTF_8)) {
        if (!line.startsWith("#") && !line.isEmpty()) {
          names.add(line);
        }
      }
    } catch (IOException failure) {
      throw new ExceptionInInitializerError(failure);
    }
    return names.build();
  }

  // PostgreSQL folds an unquoted identifier to lower case and preserves a quoted one, so the
  // parser must fold before the renderer quotes every output identifier.
  private static final SqlParser.Config CONFIG =
      SqlParser.config()
          .withQuoting(Quoting.DOUBLE_QUOTE)
          .withUnquotedCasing(Casing.TO_LOWER)
          .withQuotedCasing(Casing.UNCHANGED)
          .withCaseSensitive(false)
          .withConformance(SqlConformanceEnum.BABEL);

  private static final PostgresqlSqlDialect SQL_DIALECT =
      new PostgresqlSqlDialect(PostgresqlSqlDialect.DEFAULT_CONTEXT) {
        @Override
        public void quoteStringLiteral(
            StringBuilder buf, @Nullable String charsetName, String val) {
          // PostgreSQL reads a backslash literally under standard_conforming_strings, so the
          // default apostrophe doubling is the whole encoding.
          super.quoteStringLiteral(buf, null, val);
        }

        @Override
        public void unparseCall(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
          if (call.getKind() == SqlKind.CAST && call.operand(1) instanceof SqlDataTypeSpec) {
            SqlDataTypeSpec type = (SqlDataTypeSpec) call.operand(1);
            if (type.getTypeNameSpec() instanceof SqlBasicTypeNameSpec) {
              SqlBasicTypeNameSpec spec = (SqlBasicTypeNameSpec) type.getTypeNameSpec();
              // PostgreSQL has no DOUBLE type name; it spells the type DOUBLE PRECISION.
              if (spec.getTypeName().getSimple().equalsIgnoreCase("DOUBLE")) {
                SqlWriter.Frame frame = writer.startFunCall("CAST");
                call.operand(0).unparse(writer, 0, 0);
                writer.keyword("AS");
                writer.keyword("DOUBLE PRECISION");
                writer.endFunCall(frame);
                return;
              }
            }
          }
          // GREATEST and LEAST are syntax in PostgreSQL, not pg_proc functions, so a quoted name
          // resolves to nothing. Write them as keywords instead.
          String function = call.getOperator().getName();
          if (call.getOperator() instanceof SqlUnresolvedFunction
              && ("GREATEST".equalsIgnoreCase(function) || "LEAST".equalsIgnoreCase(function))) {
            SqlWriter.Frame frame = writer.startFunCall(function.toUpperCase(Locale.ROOT));
            for (SqlNode operand : call.getOperandList()) {
              writer.sep(",");
              operand.unparse(writer, 0, 0);
            }
            writer.endFunCall(frame);
            return;
          }
          super.unparseCall(writer, call, leftPrec, rightPrec);
        }
      };

  /** Shared stateless instance. */
  public static final PostgresDialect INSTANCE = new PostgresDialect();

  private final CalciteExpressions expressions = new CalciteExpressions(CONFIG, SQL_DIALECT);

  private PostgresDialect() {}

  @Override
  public String name() {
    return "postgres";
  }

  @Override
  public boolean supportsNative(SqlFeature feature) {
    // PostgreSQL writes all three constructs natively: LATERAL for a correlated derived table,
    // FILTER on an aggregate, and an explicit NULL placement on a sort key.
    return true;
  }

  @Override
  public boolean isBuiltInScalar(SqlIdentifier name) {
    return name.isSimple() && nativeScalar(name.getSimple().toUpperCase(Locale.ROOT));
  }

  private static boolean nativeScalar(String function) {
    return SCALARS.contains(function) || SCALAR_FORMS.contains(function);
  }

  @Override
  public boolean isBuiltInAggregate(SqlIdentifier name) {
    return name.isSimple() && AGGREGATES.contains(name.getSimple().toUpperCase(Locale.ROOT));
  }

  @Override
  public boolean hasCompleteFunctionCatalog() {
    // Both lists come from pg_proc on PostgreSQL 16, so a name outside them is not a PostgreSQL
    // function. Without this, Calcite's standard table would let the compiler emit SQL that
    // PostgreSQL cannot execute.
    return true;
  }

  @Override
  public boolean samplesWholeFields() {
    // PostgreSQL has no TRY, so a volatile call cannot be deferred behind a NULL marker. The
    // binder samples the whole field once per source row and rejects an unsafe guard instead.
    return true;
  }

  @Override
  public boolean isVolatileFunction(SqlCall call) {
    SqlIdentifier name = call.getOperator().getNameAsId();
    String function = name.names.get(name.names.size() - 1).toUpperCase(Locale.ROOT);
    if (name.isSimple() && VOLATILE.contains(function)) {
      return true;
    }
    if (name.isSimple() && (nativeScalar(function) || AGGREGATES.contains(function))) {
      return false;
    }
    // A field can call a function this compiler does not know, whose determinism is unknown.
    return call.getOperator() instanceof SqlUnresolvedFunction;
  }

  @Override
  public boolean canComputeEmptyAggregateEagerly(SqlNode aggregate) {
    // PostgreSQL writes LATERAL, so an empty aggregate keeps its guarded correlated evaluation.
    return false;
  }

  @Override
  public SqlNode anyTrue(SqlNode predicate) {
    // PostgreSQL has no max(boolean). bool_or reports whether any row satisfies the predicate and
    // returns NULL for an empty group, which is what the branch marker reads.
    return BOOL_OR.createCall(predicate.getParserPosition(), predicate);
  }

  @Override
  public SqlNode parseExpression(String text, String location) {
    return expressions.expression(text, location);
  }

  @Override
  public SqlNode parseInlineQuery(String source) {
    return Dialect.parseReadOnlyQuery(source, CONFIG);
  }

  @Override
  public String quoteIdentifier(String identifier) {
    return "\"" + identifier.replace("\"", "\"\"") + "\"";
  }

  @Override
  public String render(SqlNode node) {
    return expressions.render(node);
  }

  @Override
  public String renderQuery(SqlNode sql) {
    return CalciteSqlBuilder.render(sql, SQL_DIALECT);
  }

  @Override
  public SqlNode sortKey(SqlNode key, boolean descending, @Nullable Boolean nullsFirst) {
    // PostgreSQL places NULLs last for ASC and first for DESC, which is the compiler's default.
    SqlNode sorted = descending ? SqlStdOperatorTable.DESC.createCall(POS, key) : key;
    boolean first = nullsFirst != null ? nullsFirst : descending;
    return (first ? SqlStdOperatorTable.NULLS_FIRST : SqlStdOperatorTable.NULLS_LAST)
        .createCall(POS, sorted);
  }
}
