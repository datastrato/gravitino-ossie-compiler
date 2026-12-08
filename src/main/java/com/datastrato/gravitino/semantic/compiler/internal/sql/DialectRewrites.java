/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;

import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect.SqlFeature;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.fun.SqlCase;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.SqlShuttle;

/** Equivalent SQL operations for dialects without a native spelling. */
final class DialectRewrites {
  private DialectRewrites() {}

  static SqlNode nullableKeyEquality(Dialect dialect, SqlNode left, SqlNode right) {
    if (dialect.supportsNative(SqlFeature.NULL_SAFE_EQUALITY)) {
      return dialect.nullSafeEquals(left, right);
    }
    SqlNode bothNull =
        SqlStdOperatorTable.AND.createCall(
            POS,
            SqlStdOperatorTable.IS_NULL.createCall(POS, left),
            SqlStdOperatorTable.IS_NULL.createCall(POS, right));
    return SqlStdOperatorTable.COALESCE.createCall(
        POS, SqlStdOperatorTable.EQUALS.createCall(POS, left, right), bothNull);
  }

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

  static SqlNode aggregates(Dialect dialect, SqlNode node) {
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
            if (!"SUM".equalsIgnoreCase(aggregate.getOperator().getName())
                || aggregate.operandCount() != 1) {
              throw new DialectException(
                  "E_SQL_GENERATION",
                  dialect.name()
                      + " cannot preserve FILTER for "
                      + aggregate.getOperator().getName(),
                  "sql",
                  null);
            }
            SqlNode conditional =
                SqlCase.createSwitched(
                    POS,
                    null,
                    SqlNodeList.of(call.operand(1)),
                    SqlNodeList.of(aggregate.operand(0)),
                    SqlLiteral.createNull(POS));
            return aggregate
                .getOperator()
                .createCall(aggregate.getFunctionQuantifier(), POS, conditional);
          }
        });
  }
}
