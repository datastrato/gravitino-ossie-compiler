/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.spark;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;

import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions;
import javax.annotation.Nullable;
import org.apache.calcite.avatica.util.Casing;
import org.apache.calcite.avatica.util.Quoting;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.dialect.SparkSqlDialect;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.impl.SqlParserImpl;
import org.apache.calcite.sql.validate.SqlConformanceEnum;

/** Built-in Spark SQL support used to prove the dialect interface is not tied to Trino. */
public final class SparkDialect implements Dialect {
  private static final SqlParser.Config CONFIG =
      SqlParser.config()
          .withParserFactory(SqlParserImpl.FACTORY)
          .withQuoting(Quoting.BACK_TICK)
          .withUnquotedCasing(Casing.UNCHANGED)
          .withQuotedCasing(Casing.UNCHANGED)
          .withCaseSensitive(false)
          .withConformance(SqlConformanceEnum.BABEL);

  private final CalciteExpressions expressions =
      new CalciteExpressions(CONFIG, SparkSqlDialect.DEFAULT);

  /** Shared stateless instance. */
  public static final SparkDialect INSTANCE = new SparkDialect();

  private SparkDialect() {}

  @Override
  public String name() {
    return "spark";
  }

  @Override
  public SqlNode parseExpression(String text, String location) {
    return expressions.expression(text, location);
  }

  @Override
  public String render(SqlNode node) {
    return expressions.render(node);
  }

  @Override
  public String quoteIdentifier(String identifier) {
    return "`" + identifier.replace("`", "``") + "`";
  }

  @Override
  public SqlNode nullSafeEquals(SqlNode left, SqlNode right) {
    // Spark accepts the standard null-safe equality operator, rendered as `<=>`.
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
