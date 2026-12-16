/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;

import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLambda;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.SqlShuttle;

/** Filters array elements without turning excluded rows into NULL elements. */
final class StarRocksArrayFilters {
  private StarRocksArrayFilters() {}

  static SqlNode rewrite(SqlNode expression) {
    return expression.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlCall original) {
            SqlCall call = (SqlCall) super.visit(original);
            if (call.getKind() != SqlKind.FILTER) {
              return call;
            }
            SqlCall aggregate = call.operand(0);
            String name = aggregate.getOperator().getName();
            if (!name.equalsIgnoreCase("ARRAY_AGG")
                && !name.equalsIgnoreCase("ARRAY_AGG_DISTINCT")) {
              return call;
            }
            SqlNode value = StarRocksNative.firstArgument(aggregate);
            SqlNode pair = function("ROW", value, call.operand(1));
            boolean distinct =
                name.equalsIgnoreCase("ARRAY_AGG_DISTINCT")
                    || (aggregate.getFunctionQuantifier() != null
                        && aggregate
                                .getFunctionQuantifier()
                                .symbolValue(org.apache.calcite.sql.SqlSelectKeyword.class)
                            == org.apache.calcite.sql.SqlSelectKeyword.DISTINCT);
            if (distinct
                && aggregate.toString().toUpperCase(java.util.Locale.ROOT).contains("ORDER BY")) {
              throw new com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException(
                  "E_SQL_GENERATION",
                  "StarRocks cannot preserve ordered distinct ARRAY_AGG FILTER",
                  "sql",
                  null);
            }
            SqlNode packed =
                name.equalsIgnoreCase("ARRAY_AGG_DISTINCT")
                    ? function("ARRAY_AGG", pair)
                    : StarRocksNative.replaceFirstArgument(aggregate, pair);
            if (distinct && packed instanceof SqlCall) {
              SqlCall packedCall = (SqlCall) packed;
              packed =
                  packedCall
                      .getOperator()
                      .createCall(null, POS, packedCall.getOperandList().toArray(new SqlNode[0]));
            }
            SqlIdentifier row = new SqlIdentifier("_ossie_filtered_row", POS);
            SqlNode flag =
                SqlStdOperatorTable.ITEM.createCall(
                    POS, row, SqlLiteral.createExactNumeric("2", POS));
            SqlNode element =
                SqlStdOperatorTable.ITEM.createCall(
                    POS, row, SqlLiteral.createExactNumeric("1", POS));
            SqlNode filtered =
                function(
                    "ARRAY_FILTER",
                    new SqlLambda(
                        POS,
                        SqlNodeList.of(row),
                        function("IFNULL", flag, SqlLiteral.createBoolean(false, POS))),
                    packed);
            SqlNode values =
                function("ARRAY_MAP", new SqlLambda(POS, SqlNodeList.of(row), element), filtered);
            if (distinct) {
              values = function("ARRAY_DISTINCT", values);
            }
            // ARRAY_AGG's empty-input result is NULL; [NULL] remains a real retained element.
            return function(
                "NULLIF", values, SqlStdOperatorTable.ARRAY_VALUE_CONSTRUCTOR.createCall(POS));
          }
        });
  }

  private static SqlNode function(String name, SqlNode... arguments) {
    return new SqlUnresolvedFunction(
            new SqlIdentifier(name, POS), null, null, null, null, SqlFunctionCategory.SYSTEM)
        .createCall(POS, arguments);
  }
}
