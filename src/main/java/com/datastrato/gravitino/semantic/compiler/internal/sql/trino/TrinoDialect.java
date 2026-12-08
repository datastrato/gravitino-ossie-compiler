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
import java.util.Locale;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.calcite.avatica.util.Casing;
import org.apache.calcite.avatica.util.Quoting;
import org.apache.calcite.rel.type.RelDataTypeSystem;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIntervalQualifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.dialect.AnsiSqlDialect;
import org.apache.calcite.sql.dialect.TrinoSqlDialect;
import org.apache.calcite.sql.fun.SqlBetweenOperator;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.impl.SqlParserImpl;
import org.apache.calcite.sql.validate.SqlConformanceEnum;
import org.apache.calcite.sql.validate.SqlDelegatingConformance;

/** Built-in Trino expression and rendering support. */
public final class TrinoDialect implements Dialect {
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
            if (fetch instanceof SqlCall
                && ((SqlCall) fetch).getOperator() == TrinoSyntax.WITH_TIES) {
              writer.keyword("FETCH FIRST");
              SqlCall tied = (SqlCall) fetch;
              if (tied.operandCount() != 0) {
                tied.operand(0).unparse(writer, 0, 0);
              }
              writer.keyword("ROWS WITH TIES");
            } else {
              writer.keyword("LIMIT");
              fetch.unparse(writer, 0, 0);
            }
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
          } else if (call.getOperator() == SqlStdOperatorTable.ROW) {
            SqlWriter.Frame frame = writer.startFunCall("ROW");
            for (SqlNode field : call.getOperandList()) {
              writer.sep(",");
              field.unparse(writer, 0, 0);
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
    return TrinoExpressions.parse(
        source, sql -> Dialect.parseReadOnlyQuery(sql, CONFIG), "E_INVALID_MODEL", "source");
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
