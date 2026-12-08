/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;

import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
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
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.impl.SqlParserImpl;
import org.apache.calcite.sql.validate.SqlConformanceEnum;
import org.apache.calcite.sql.validate.SqlDelegatingConformance;

/** Built-in Trino expression and rendering support. */
public final class TrinoDialect implements Dialect {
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
          // Calcite has already decoded Unicode escapes. Trino accepts the value as a UTF-8
          // literal.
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
          if (call.getKind() == SqlKind.ROW) {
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
    return TrinoExpressions.parse(text, sql -> expressions.expression(sql, location));
  }

  @Override
  public SqlNode parseInlineQuery(String source) {
    return TrinoExpressions.parse(source, sql -> Dialect.parseReadOnlyQuery(sql, CONFIG));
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
