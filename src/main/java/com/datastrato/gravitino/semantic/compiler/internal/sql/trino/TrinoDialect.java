/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;

import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
import com.google.common.collect.ImmutableSet;
import com.google.common.io.Resources;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.calcite.avatica.util.Casing;
import org.apache.calcite.avatica.util.Quoting;
import org.apache.calcite.rel.type.RelDataTypeSystem;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlIntervalQualifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.dialect.AnsiSqlDialect;
import org.apache.calcite.sql.dialect.TrinoSqlDialect;
import org.apache.calcite.sql.fun.SqlBetweenOperator;
import org.apache.calcite.sql.fun.SqlCase;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.impl.SqlParserImpl;
import org.apache.calcite.sql.validate.SqlConformanceEnum;
import org.apache.calcite.sql.validate.SqlDelegatingConformance;

/** Built-in Trino expression and rendering support. */
public final class TrinoDialect implements Dialect {
  private static final Set<String> NATIVE_SCALARS = nativeScalarNames();

  private static Set<String> nativeScalarNames() {
    ImmutableSet.Builder<String> names = ImmutableSet.builder();
    try {
      for (String name :
          Resources.readLines(
              Resources.getResource(TrinoDialect.class, "scalar-functions-478.txt"),
              StandardCharsets.UTF_8)) {
        if (!name.startsWith("#")) {
          names.add(name);
        }
      }
    } catch (IOException e) {
      throw new ExceptionInInitializerError(e);
    }
    return names.build();
  }

  private static final Set<String> SAMPLING_FUNCTIONS =
      ImmutableSet.of("RAND", "RANDOM", "SHUFFLE", "UUID", "OBJECTID");
  // Unqualified scalar forms that do not appear in SHOW FUNCTIONS.
  private static final Set<String> SCALAR_FORMS =
      ImmutableSet.of("COALESCE", "FORMAT", "IF", "NULLIF", "TRUNC", "TRY");

  // Unqualified aggregate functions published by SHOW FUNCTIONS in the Trino 478 image.
  private static final Set<String> AGGREGATES =
      ImmutableSet.of(
          "ANY_VALUE",
          "APPROX_DISTINCT",
          "APPROX_MOST_FREQUENT",
          "APPROX_PERCENTILE",
          "APPROX_SET",
          "ARBITRARY",
          "ARRAY_AGG",
          "AVG",
          "BITWISE_AND_AGG",
          "BITWISE_OR_AGG",
          "BITWISE_XOR_AGG",
          "BOOL_AND",
          "BOOL_OR",
          "CHECKSUM",
          "CONVEX_HULL_AGG",
          "CORR",
          "COUNT",
          "COUNT_IF",
          "COVAR_POP",
          "COVAR_SAMP",
          "EVALUATE_CLASSIFIER_PREDICTIONS",
          "EVERY",
          "GEOMETRIC_MEAN",
          "GEOMETRY_UNION_AGG",
          "HISTOGRAM",
          "KURTOSIS",
          "LEARN_CLASSIFIER",
          "LEARN_LIBSVM_CLASSIFIER",
          "LEARN_LIBSVM_REGRESSOR",
          "LEARN_REGRESSOR",
          "LISTAGG",
          "MAKE_SET_DIGEST",
          "MAP_AGG",
          "MAP_UNION",
          "MAX",
          "MAX_BY",
          "MERGE",
          "MERGE_SET_DIGEST",
          "MIN",
          "MIN_BY",
          "MULTIMAP_AGG",
          "NUMERIC_HISTOGRAM",
          "QDIGEST_AGG",
          "REDUCE_AGG",
          "REGR_INTERCEPT",
          "REGR_SLOPE",
          "SKEWNESS",
          "SPATIAL_PARTITIONING",
          "STDDEV",
          "STDDEV_POP",
          "STDDEV_SAMP",
          "SUM",
          "TDIGEST_AGG",
          "VARIANCE",
          "VAR_POP",
          "VAR_SAMP");
  // Calcite treats these Trino EXTRACT fields as user-defined time-frame identifiers.
  private static final Set<String> EXTRACT_FIELDS =
      ImmutableSet.of(
          "DAY_OF_MONTH",
          "DAY_OF_WEEK",
          "DAY_OF_YEAR",
          "YEAR_OF_WEEK",
          "YOW",
          "TIMEZONE_HOUR",
          "TIMEZONE_MINUTE");
  private static final SqlParser.Config CONFIG =
      SqlParser.config()
          .withParserFactory(SqlParserImpl.FACTORY)
          .withQuoting(Quoting.DOUBLE_QUOTE)
          .withUnquotedCasing(Casing.UNCHANGED)
          .withQuotedCasing(Casing.UNCHANGED)
          .withCaseSensitive(false)
          .withConformance(
              new SqlDelegatingConformance(SqlConformanceEnum.BABEL) {
                @Override
                public boolean allowExplicitRowValueConstructor() {
                  return true;
                }
              });

  private static final TrinoSqlDialect SQL_DIALECT =
      new TrinoSqlDialect(TrinoSqlDialect.DEFAULT_CONTEXT) {
        @Override
        public void quoteStringLiteral(
            StringBuilder buf, @Nullable String charsetName, String val) {
          // Trino accepts the decoded value as a UTF-8 literal.
          super.quoteStringLiteral(buf, null, val);
        }

        @Override
        public void unparseSqlIntervalQualifier(
            SqlWriter writer, SqlIntervalQualifier qualifier, RelDataTypeSystem typeSystem) {
          // Trino accepts HOUR TO MINUTE. Calcite's Presto dialect emits MySQL's HOUR_MINUTE.
          AnsiSqlDialect.DEFAULT.unparseSqlIntervalQualifier(writer, qualifier, typeSystem);
        }

        @Override
        public void unparseOffsetFetch(
            SqlWriter writer, @Nullable SqlNode offset, @Nullable SqlNode fetch) {
          if (offset != null) {
            writer.newlineAndIndent();
            writer.keyword("OFFSET");
            offset.unparse(writer, 0, 0);
            writer.keyword("ROWS");
          }
          if (fetch != null) {
            writer.newlineAndIndent();
            writer.keyword("LIMIT");
            fetch.unparse(writer, 0, 0);
          }
        }

        @Override
        public void unparseCall(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
          SqlKind kind = call.getKind();
          int predicatePrec = SqlStdOperatorTable.IS_NULL.getLeftPrec();
          if ((kind == SqlKind.BETWEEN
                  || kind == SqlKind.IN
                  || kind == SqlKind.NOT_IN
                  || kind == SqlKind.IS_DISTINCT_FROM
                  || kind == SqlKind.IS_NOT_DISTINCT_FROM
                  || kind == SqlKind.LIKE)
              && (leftPrec >= predicatePrec || rightPrec >= predicatePrec)) {
            // Trino allows one predicate per value. Keep its grouping under another predicate.
            SqlWriter.Frame frame = writer.startList("(", ")");
            call.unparse(writer, 0, 0);
            writer.endList(frame);
            return;
          }
          if (call.getKind() == SqlKind.EXTRACT
              && call.operand(0) instanceof SqlIntervalQualifier) {
            String field = ((SqlIntervalQualifier) call.operand(0)).timeFrameName;
            if (field != null && EXTRACT_FIELDS.contains(field.toUpperCase(Locale.ROOT))) {
              SqlWriter.Frame frame = writer.startFunCall("EXTRACT");
              writer.keyword(field.toUpperCase(Locale.ROOT));
              writer.keyword("FROM");
              call.operand(1).unparse(writer, 0, 0);
              writer.endFunCall(frame);
              return;
            }
          }
          if (call.getKind() == SqlKind.BETWEEN) {
            SqlBetweenOperator between = (SqlBetweenOperator) call.getOperator();
            if (between.flag == SqlBetweenOperator.Flag.SYMMETRIC) {
              // Trino has no BETWEEN SYMMETRIC, and swapping the bounds would change the query.
              throw new DialectException(
                  "E_SQL_GENERATION", "trino does not support BETWEEN SYMMETRIC", "sql", null);
            }
            // Calcite writes ASYMMETRIC, which Trino cannot parse.
            SqlWriter.Frame frame = writer.startList(SqlWriter.FrameTypeEnum.SIMPLE, "", "");
            // IN and LIKE share BETWEEN's precedence and need parentheses in every operand.
            call.operand(0).unparse(writer, 0, between.getRightPrec());
            writer.sep(between.isNegated() ? "NOT BETWEEN" : "BETWEEN");
            call.operand(1).unparse(writer, 0, between.getRightPrec());
            writer.sep("AND");
            call.operand(2).unparse(writer, 0, between.getRightPrec());
            writer.endList(frame);
          } else if (call.getKind() == SqlKind.TRIM
              && !call.getParserPosition().equals(call.operand(1).getParserPosition())) {
            // Calcite assigns the call position to its implicit space. A supplied trim
            // character, even a single space, has different semantics from default whitespace.
            call.getOperator().unparse(writer, call, leftPrec, rightPrec);
          } else if (call.getOperator() == SqlStdOperatorTable.ROW
              || call.getOperator() == SqlStdOperatorTable.SUBSTRING) {
            // Trino resolves the FROM/FOR form to substr, which also accepts VARBINARY.
            String name = call.getOperator() == SqlStdOperatorTable.ROW ? "ROW" : "SUBSTR";
            SqlWriter.Frame frame = writer.startFunCall(name);
            for (SqlNode operand : call.getOperandList()) {
              writer.sep(",");
              operand.unparse(writer, 0, 0);
            }
            writer.endFunCall(frame);
          } else {
            super.unparseCall(writer, call, leftPrec, rightPrec);
          }
        }
      };

  private final CalciteExpressions expressions = new CalciteExpressions(CONFIG, SQL_DIALECT);

  /** Shared stateless instance. */
  public static final TrinoDialect INSTANCE = new TrinoDialect();

  private TrinoDialect() {}

  @Override
  public boolean isBuiltInNamespace(SqlIdentifier name) {
    return name.isSimple()
        || (name.names.size() == 3
            && name.names.get(0).equalsIgnoreCase("system")
            && name.names.get(1).equalsIgnoreCase("builtin"));
  }

  @Override
  public boolean isBuiltInScalar(SqlIdentifier name) {
    String function = name.names.get(name.names.size() - 1).toUpperCase(Locale.ROOT);
    return isBuiltInNamespace(name) && nativeScalar(name, function);
  }

  private static boolean nativeScalar(SqlIdentifier name, String function) {
    return NATIVE_SCALARS.contains(function)
        || (name.isSimple() && SCALAR_FORMS.contains(function));
  }

  @Override
  public boolean isVolatileFunction(SqlCall call) {
    SqlIdentifier name = call.getOperator().getNameAsId();
    String function = name.names.get(name.names.size() - 1).toUpperCase(Locale.ROOT);
    if (isBuiltInNamespace(name)) {
      if (SAMPLING_FUNCTIONS.contains(function)) {
        // Only the zero-argument OBJECTID overload is non-deterministic.
        return !function.equals("OBJECTID") || call.operandCount() == 0;
      }
      if (nativeScalar(name, function)) {
        return false;
      }
    }
    // A field can call a deployment UDF without declaring its kind. In particular, a two-part
    // function name depends on the current catalog. Its determinism is unknown at compile time.
    return call.getOperator() instanceof SqlUnresolvedFunction;
  }

  @Override
  public SqlNode failedSample(SqlCall call, List<SqlNode> inputs) {
    String function = call.getOperator().getName();
    String message = "Error evaluating sampled " + function + " expression";
    if (function.equalsIgnoreCase("rand") || function.equalsIgnoreCase("random")) {
      message =
          call.operandCount() == 1
              ? "bound must be positive"
              : "start value must be less than stop value";
    }
    SqlNode detail = SqlLiteral.createCharString(message, POS);
    for (SqlNode input : inputs) {
      // If an input conversion failed, evaluating the same deterministic input reports its
      // original Trino error. A volatile argument is never evaluated a second time.
      detail =
          SqlCase.createSwitched(
              POS,
              null,
              SqlNodeList.of(SqlStdOperatorTable.IS_NULL.createCall(POS, input)),
              SqlNodeList.of(
                  SqlLiteral.createCharString("Error evaluating input to " + function, POS)),
              detail);
    }
    // Trino's INVALID_FUNCTION_ARGUMENT is caught by the enclosing native TRY, if present.
    // This expression has the unknown type, so CASE coerces it to the field's actual type.
    SqlUnresolvedFunction fail =
        new SqlUnresolvedFunction(
            new SqlIdentifier("fail", POS), null, null, null, null, SqlFunctionCategory.SYSTEM);
    return fail.createCall(POS, SqlLiteral.createExactNumeric("7", POS), detail);
  }

  @Override
  public boolean isBuiltInAggregate(SqlIdentifier name) {
    return isBuiltInNamespace(name)
        && AGGREGATES.contains(name.names.get(name.names.size() - 1).toUpperCase(Locale.ROOT));
  }

  @Override
  public String name() {
    return "trino";
  }

  @Override
  public SqlNode parseExpression(String text, String location) {
    return TrinoExpressions.parse(
        text, sql -> expressions.expression(sql, location), "E_INVALID_EXPRESSION", location);
  }

  @Override
  public SqlNode parseInlineQuery(String source) {
    return TrinoInlineQuery.parse(source);
  }

  @Override
  public String render(SqlNode node) {
    return TrinoSyntax.formatLineEndings(expressions.render(node));
  }

  @Override
  public String renderQuery(SqlNode sql) {
    return TrinoSyntax.formatLineEndings(CalciteSqlBuilder.render(sql, SQL_DIALECT));
  }

  @Override
  public String quoteIdentifier(String identifier) {
    return "\"" + identifier.replace("\"", "\"\"") + "\"";
  }

  @Override
  public SqlNode nullSafeEquals(SqlNode left, SqlNode right) {
    return SqlStdOperatorTable.IS_NOT_DISTINCT_FROM.createCall(POS, left, right);
  }

  @Override
  public SqlNode sortKey(SqlNode key, boolean descending, @Nullable Boolean nullsFirst) {
    SqlNode result = descending ? SqlStdOperatorTable.DESC.createCall(POS, key) : key;
    boolean first = nullsFirst != null ? nullsFirst : descending;
    return (first ? SqlStdOperatorTable.NULLS_FIRST : SqlStdOperatorTable.NULLS_LAST)
        .createCall(POS, result);
  }
}
