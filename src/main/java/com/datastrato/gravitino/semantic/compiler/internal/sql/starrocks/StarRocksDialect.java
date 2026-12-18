/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;

import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectRewrites;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
import com.google.common.collect.ImmutableSet;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;
import java.util.function.UnaryOperator;
import javax.annotation.Nullable;
import org.apache.calcite.avatica.util.Casing;
import org.apache.calcite.avatica.util.Quoting;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlUnknownLiteral;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.dialect.StarRocksSqlDialect;
import org.apache.calcite.sql.fun.SqlBetweenOperator;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.util.SqlShuttle;
import org.apache.calcite.sql.validate.SqlConformanceEnum;

/** StarRocks SQL parsing and rendering for the shared semantic planner. */
public final class StarRocksDialect implements Dialect {
  private static final Set<String> AGGREGATES = functionNames("aggregate-functions-4.1.4.txt");
  private static final Set<String> SCALARS = functionNames("scalar-functions-4.1.4.txt");
  private static final Set<String> SCALAR_FORMS =
      ImmutableSet.of(
          "CAST",
          "CONVERT",
          "EXTRACT",
          "TIMESTAMPADD",
          "TIMESTAMPDIFF",
          "CHAR",
          "CURRENT_DATE",
          "CURRENT_TIME",
          "CURRENT_TIMESTAMP",
          "LOCALTIME",
          "LOCALTIMESTAMP");
  private static final Set<String> VOLATILE =
      ImmutableSet.of("RAND", "RANDOM", "UUID", "UUID_NUMERIC", "UUID_V7", "UUID_V7_NUMERIC");

  private static Set<String> functionNames(String resource) {
    ImmutableSet.Builder<String> names = ImmutableSet.builder();
    try {
      for (String line :
          com.google.common.io.Resources.readLines(
              com.google.common.io.Resources.getResource(StarRocksDialect.class, resource),
              java.nio.charset.StandardCharsets.UTF_8)) {
        if (!line.startsWith("#") && !line.isEmpty()) {
          names.add(line);
        }
      }
    } catch (java.io.IOException failure) {
      throw new ExceptionInInitializerError(failure);
    }
    return names.build();
  }

  private static final SqlParser.Config CONFIG =
      SqlParser.config()
          .withQuoting(Quoting.BACK_TICK)
          .withUnquotedCasing(Casing.UNCHANGED)
          .withQuotedCasing(Casing.UNCHANGED)
          .withCaseSensitive(false)
          .withConformance(SqlConformanceEnum.MYSQL_5);

  private static final StarRocksSqlDialect SQL_DIALECT =
      new StarRocksSqlDialect(StarRocksSqlDialect.DEFAULT_CONTEXT) {
        @Override
        public void quoteStringLiteral(
            StringBuilder buf, @Nullable String charsetName, String val) {
          // StarRocks interprets backslash escapes in literals. Escape before quoting apostrophes.
          super.quoteStringLiteral(
              buf,
              null,
              val.replace("\\", "\\\\")
                  .replace("\0", "\\0")
                  .replace("\b", "\\b")
                  .replace("\n", "\\n")
                  .replace("\r", "\\r")
                  .replace("\t", "\\t")
                  .replace("\u001a", "\\Z"));
        }

        @Override
        public void unparseOffsetFetch(
            SqlWriter writer, @Nullable SqlNode offset, @Nullable SqlNode fetch) {
          writer.newlineAndIndent();
          writer.keyword("LIMIT");
          // The analyzer adds LIMIT and OFFSET using signed BIGINT arithmetic.
          // Offset-only requests must leave room for the skipped rows.
          BigDecimal skipped =
              offset == null ? BigDecimal.ZERO : ((SqlLiteral) offset).bigDecimalValue();
          BigDecimal maximum = BigDecimal.valueOf(Long.MAX_VALUE).subtract(skipped);
          BigDecimal requested = fetch == null ? maximum : ((SqlLiteral) fetch).bigDecimalValue();
          SqlNode limit =
              SqlLiteral.createExactNumeric(requested.min(maximum).toPlainString(), POS);
          limit.unparse(writer, 0, 0);
          if (offset != null) {
            writer.keyword("OFFSET");
            offset.unparse(writer, 0, 0);
          }
        }

        @Override
        public void unparseCall(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
          if (call.getKind() == SqlKind.IS_NOT_DISTINCT_FROM
              || call.getKind() == SqlKind.IS_DISTINCT_FROM) {
            SqlWriter.Frame frame = writer.startList("(", ")");
            if (call.getKind() == SqlKind.IS_DISTINCT_FROM) {
              writer.keyword("NOT");
              writer.print("(");
            }
            call.operand(0).unparse(writer, 100, 100);
            writer.keyword("<=>");
            call.operand(1).unparse(writer, 100, 100);
            if (call.getKind() == SqlKind.IS_DISTINCT_FROM) {
              writer.print(")");
            }
            writer.endList(frame);
            return;
          }
          if (call.getKind() == SqlKind.BETWEEN) {
            SqlBetweenOperator between = (SqlBetweenOperator) call.getOperator();
            if (between.flag == SqlBetweenOperator.Flag.SYMMETRIC) {
              throw new DialectException(
                  "E_SQL_GENERATION", "StarRocks does not support BETWEEN SYMMETRIC", "sql", null);
            }
            SqlWriter.Frame frame = writer.startList(SqlWriter.FrameTypeEnum.SIMPLE, "", "");
            call.operand(0).unparse(writer, 0, between.getRightPrec());
            writer.sep(between.isNegated() ? "NOT BETWEEN" : "BETWEEN");
            call.operand(1).unparse(writer, 0, between.getRightPrec());
            writer.sep("AND");
            call.operand(2).unparse(writer, 0, between.getRightPrec());
            writer.endList(frame);
            return;
          }
          if (call.getKind() == SqlKind.EXTRACT) {
            SqlWriter.Frame frame = writer.startFunCall("EXTRACT");
            call.operand(0).unparse(writer, 0, 0);
            writer.sep("FROM");
            call.operand(1).unparse(writer, 0, 0);
            writer.endFunCall(frame);
            return;
          }
          if (call.getKind() == SqlKind.CAST && call.operand(1) instanceof SqlDataTypeSpec) {
            SqlDataTypeSpec type = call.operand(1);
            String name = type.getTypeName().getSimple().toUpperCase(Locale.ROOT);
            if (name.equals("TIMESTAMP")
                || name.equals("STRING")
                || name.equals("LARGEINT")
                || name.equals("JSON")) {
              if (type.getTypeNameSpec() instanceof SqlBasicTypeNameSpec
                  && ((SqlBasicTypeNameSpec) type.getTypeNameSpec()).getPrecision() >= 0) {
                throw new DialectException(
                    "E_SQL_GENERATION",
                    "StarRocks temporal precision casts are not supported",
                    "sql",
                    null);
              }
              SqlWriter.Frame frame = writer.startFunCall("CAST");
              call.operand(0).unparse(writer, 0, 0);
              writer.keyword("AS");
              writer.keyword(name.equals("TIMESTAMP") ? "DATETIME" : name);
              writer.endFunCall(frame);
              return;
            }
          }
          super.unparseCall(writer, call, leftPrec, rightPrec);
        }
      };

  /** Shared stateless instance. */
  public static final StarRocksDialect INSTANCE = new StarRocksDialect();

  private final CalciteExpressions expressions = new CalciteExpressions(CONFIG, SQL_DIALECT);

  private StarRocksDialect() {}

  @Override
  public String name() {
    return "starrocks";
  }

  @Override
  public boolean supportsNative(SqlFeature feature) {
    return feature != SqlFeature.LATERAL_SUBQUERY && feature != SqlFeature.AGGREGATE_FILTER;
  }

  @Override
  public boolean isBuiltInScalar(SqlIdentifier name) {
    return name.isSimple()
        && (SCALARS.contains(name.getSimple().toUpperCase(Locale.ROOT))
            || SCALAR_FORMS.contains(name.getSimple().toUpperCase(Locale.ROOT)));
  }

  @Override
  public boolean isBuiltInAggregate(SqlIdentifier name) {
    return name.isSimple() && AGGREGATES.contains(name.getSimple().toUpperCase(Locale.ROOT));
  }

  @Override
  public boolean samplesWholeFields() {
    return true;
  }

  @Override
  public boolean isVolatileFunction(SqlCall call) {
    SqlIdentifier name = call.getOperator().getNameAsId();
    return (name.isSimple() && VOLATILE.contains(name.getSimple().toUpperCase(Locale.ROOT)))
        || (call.getOperator() instanceof SqlUnresolvedFunction
            && !isBuiltInScalar(name)
            && !isBuiltInAggregate(name));
  }

  @Override
  public boolean supportsAggregateFilter(SqlCall aggregate) {
    return isArrayAggregate(aggregate);
  }

  private boolean isArrayAggregate(SqlCall aggregate) {
    SqlIdentifier name = aggregate.getOperator().getNameAsId();
    return isBuiltInAggregate(name)
        && (name.getSimple().equalsIgnoreCase("ARRAY_AGG")
            || name.getSimple().equalsIgnoreCase("ARRAY_AGG_DISTINCT"));
  }

  @Override
  public boolean canComputeEmptyAggregateEagerly(SqlNode aggregate) {
    boolean[] safe = {true};
    aggregate.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlCall call) {
            String name = call.getOperator().getName().toUpperCase(Locale.ROOT);
            if (isArrayAggregate(call)
                || (call.getKind() == SqlKind.FILTER && isArrayAggregate(call.operand(0)))) {
              // Empty groups evaluate none of the array aggregate's arguments or filter.
              return call;
            }
            if (name.equals("RAISE_ERROR")
                || name.equals("ASSERT_TRUE")
                || isVolatileFunction(call)
                || (call.getOperator() instanceof SqlUnresolvedFunction
                    && !isBuiltInAggregate(call.getOperator().getNameAsId())
                    && !isBuiltInScalar(call.getOperator().getNameAsId()))) {
              safe[0] = false;
            }
            return super.visit(call);
          }
        });
    return safe[0];
  }

  @Override
  public SqlNode parseExpression(String text, String location) {
    return parseExpression(text, location, UnaryOperator.identity());
  }

  @Override
  public SqlNode parseExpression(String text, String location, UnaryOperator<String> references) {
    String bound = StarRocksNative.bindReferences(text, location, references);
    org.antlr.v4.runtime.ParserRuleContext nativeExpression =
        StarRocksNative.expression(bound, location);
    if (StarRocksNative.requiresNativeOperators(nativeExpression)) {
      return StarRocksNative.convert(nativeExpression, location);
    }
    try {
      return expressions.expression(StarRocksSyntax.adapt(bound, location), location);
    } catch (DialectException failure) {
      if (!failure.getCode().equals("E_INVALID_EXPRESSION")) {
        throw failure;
      }
      return StarRocksNative.convert(nativeExpression, location);
    }
  }

  @Override
  public SqlNode parseInlineQuery(String source) {
    try {
      return StarRocksNative.query(source);
    } catch (DialectException failure) {
      throw new DialectException("E_INVALID_MODEL", failure.getMessage(), "source", null);
    }
  }

  @Override
  public String quoteIdentifier(String identifier) {
    return "`" + identifier.replace("`", "``") + "`";
  }

  @Override
  public String render(SqlNode node) {
    return expressions.render(rewrite(node));
  }

  @Override
  public String renderQuery(SqlNode sql) {
    String rendered = CalciteSqlBuilder.render(rewrite(sql), SQL_DIALECT);
    try {
      StarRocksNative.query(rendered);
    } catch (DialectException failure) {
      throw new DialectException("E_SQL_GENERATION", failure.getMessage(), "sql", null);
    }
    return rendered;
  }

  @Override
  public SqlNode sortKey(SqlNode key, boolean descending, @Nullable Boolean nullsFirst) {
    SqlNode sorted = descending ? SqlStdOperatorTable.DESC.createCall(POS, key) : key;
    boolean first = nullsFirst != null ? nullsFirst : descending;
    return (first ? SqlStdOperatorTable.NULLS_FIRST : SqlStdOperatorTable.NULLS_LAST)
        .createCall(POS, sorted);
  }

  private static SqlNode rewrite(SqlNode node) {
    // Binding needs the FILTER predicate separate from the aggregate arguments to infer grain.
    return StarRocksArrayFilters.rewrite(DialectRewrites.aggregates(INSTANCE, node))
        .accept(
            new SqlShuttle() {
              @Override
              public SqlNode visit(SqlLiteral literal) {
                if (literal instanceof SqlUnknownLiteral
                    && ((SqlUnknownLiteral) literal).tag.equalsIgnoreCase("TIMESTAMP")) {
                  // Calcite leaves native typed literals unresolved without a validator. Resolve
                  // before rendering so StarRocksSqlDialect can emit DATETIME rather than
                  // TIMESTAMP.
                  try {
                    return ((SqlUnknownLiteral) literal).resolve(SqlTypeName.TIMESTAMP);
                  } catch (IllegalArgumentException failure) {
                    throw new DialectException(
                        "E_SQL_GENERATION", failure.getMessage(), "sql", null);
                  }
                }
                return literal;
              }

              @Override
              public SqlNode visit(SqlCall original) {
                SqlCall call = (SqlCall) super.visit(original);
                if (call.getKind() == SqlKind.LATERAL) {
                  throw new DialectException(
                      "E_SQL_GENERATION",
                      "StarRocks cannot render this correlated aggregate empty-input calculation",
                      "sql",
                      null);
                }
                return call;
              }
            });
  }
}
