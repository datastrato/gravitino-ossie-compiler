/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;

import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect.SqlFeature;
import com.google.common.collect.ImmutableSet;
import java.util.Locale;
import java.util.Set;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.fun.SqlCase;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.SqlShuttle;

/** Equivalent SQL operations for dialects without a native spelling. */
public final class DialectRewrites {
  private static final Set<String> CONDITIONAL_AGGREGATES =
      ImmutableSet.of("SUM", "COUNT", "AVG", "MIN", "MAX");

  private DialectRewrites() {}

  static void sort(
      Dialect dialect, SqlNodeList keys, SqlNode key, boolean descending, Boolean nullsFirst) {
    if (dialect.supportsNative(SqlFeature.EXPLICIT_NULL_ORDERING)) {
      keys.add(dialect.sortKey(key, descending, nullsFirst));
      return;
    }
    boolean first = nullsFirst == null ? descending : nullsFirst;
    keys.add(
        SqlCase.createSwitched(
            POS,
            null,
            SqlNodeList.of(SqlStdOperatorTable.IS_NULL.createCall(POS, key)),
            SqlNodeList.of(SqlLiteral.createExactNumeric(first ? "0" : "1", POS)),
            SqlLiteral.createExactNumeric(first ? "1" : "0", POS)));
    keys.add(descending ? SqlStdOperatorTable.DESC.createCall(POS, key) : key);
  }

  /**
   * Rewrites aggregate filters when the target lacks a native spelling.
   *
   * @param dialect target capabilities and diagnostic name
   * @param node expression or query tree
   * @return the original tree or an equivalent conditional aggregate tree
   */
  public static SqlNode aggregates(Dialect dialect, SqlNode node) {
    if (dialect.supportsNative(SqlFeature.AGGREGATE_FILTER)) {
      return node;
    }
    return node.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlCall call) {
            if (call.getKind() != SqlKind.FILTER) {
              return super.visit(call);
            }
            SqlCall aggregate = call.operand(0);
            if (dialect.supportsAggregateFilter(aggregate)) {
              return super.visit(call);
            }
            if (!dialect.isBuiltInNamespace(aggregate.getOperator().getNameAsId())
                || !CONDITIONAL_AGGREGATES.contains(
                    aggregate.getOperator().getName().toUpperCase(Locale.ROOT))
                || aggregate.operandCount() != 1) {
              throw new DialectException(
                  "E_SQL_GENERATION",
                  dialect.name()
                      + " cannot preserve FILTER for "
                      + aggregate.getOperator().getName(),
                  "sql",
                  null);
            }
            SqlNode argument = aggregate.operand(0);
            if (argument instanceof SqlIdentifier && ((SqlIdentifier) argument).isStar()) {
              if (!aggregate.getOperator().getName().equalsIgnoreCase("COUNT")) {
                throw new DialectException(
                    "E_SQL_GENERATION", "Only COUNT supports a star argument", "sql", null);
              }
              argument = SqlLiteral.createExactNumeric("1", POS);
            }
            SqlNode conditional =
                SqlCase.createSwitched(
                    POS,
                    null,
                    SqlNodeList.of(call.operand(1)),
                    SqlNodeList.of(argument),
                    SqlLiteral.createNull(POS));
            return aggregate
                .getOperator()
                .createCall(aggregate.getFunctionQuantifier(), POS, conditional);
          }
        });
  }
}
