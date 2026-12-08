/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.ir;

import com.google.common.base.Preconditions;
import java.util.Collections;
import java.util.List;
import javax.annotation.Nullable;
import org.apache.calcite.sql.JoinConditionType;
import org.apache.calcite.sql.JoinType;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlJoin;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.SqlSelectKeyword;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;

/**
 * Bound relational operations shared by front ends after resolving model names and measure homes.
 */
public final class BoundRelation {
  private static final SqlParserPos POS = SqlParserPos.ZERO;
  private final SqlNode input;

  private BoundRelation(SqlNode input) {
    this.input = input;
  }

  /**
   * Wraps a bound table, derived table, or query tree.
   *
   * @param input bound SQL input relation
   * @return bound relation backed by the supplied tree
   */
  public static BoundRelation of(SqlNode input) {
    return new BoundRelation(input);
  }

  /**
   * Applies a relation alias before joining or projecting from a subquery.
   *
   * @param alias relation alias in the outer scope
   * @return aliased relation
   */
  public BoundRelation as(String alias) {
    return of(
        SqlStdOperatorTable.AS.createCall(
            POS, input, new SqlIdentifier(alias, SqlParserPos.QUOTED_ZERO)));
  }

  /**
   * Combines the input rows, retaining duplicates.
   *
   * @param other second relation with matching column positions
   * @return bag union of both inputs
   */
  public BoundRelation unionAll(BoundRelation other) {
    return of(SqlStdOperatorTable.UNION_ALL.createCall(POS, input, other.input));
  }

  /**
   * Joins rows using the specified join type.
   *
   * @param right joined relation
   * @param type use {@link JoinType#CROSS} for a Cartesian product
   * @param condition bound join predicate, or {@code null} for a cross join
   * @return joined relation
   * @throws IllegalArgumentException if a cross join has a predicate or another join lacks one
   */
  public BoundRelation join(BoundRelation right, JoinType type, @Nullable SqlNode condition) {
    boolean crossJoin = type == JoinType.CROSS;
    Preconditions.checkArgument(
        crossJoin == (condition == null),
        "CROSS joins must omit the join condition and other joins require one");
    return of(
        new SqlJoin(
            POS,
            input,
            SqlLiteral.createBoolean(false, POS),
            type.symbol(POS),
            right.input,
            (crossJoin ? JoinConditionType.NONE : JoinConditionType.ON).symbol(POS),
            condition));
  }

  /**
   * Projects, optionally filters, and groups the supplied rows to evaluate bound measures.
   *
   * @param columns ordered projected expressions
   * @param filter row predicate, when present
   * @param grouping grouping expressions, when requested
   * @param distinct whether to remove duplicate projected tuples
   * @return projected relation
   */
  public BoundRelation select(
      List<SqlNode> columns,
      @Nullable SqlNode filter,
      @Nullable List<SqlNode> grouping,
      boolean distinct) {
    SqlNodeList keywords =
        distinct
            ? new SqlNodeList(Collections.singletonList(SqlSelectKeyword.DISTINCT.symbol(POS)), POS)
            : SqlNodeList.EMPTY;
    return of(
        new SqlSelect(
            POS,
            keywords,
            new SqlNodeList(columns, POS),
            input,
            filter,
            grouping == null ? null : new SqlNodeList(grouping, POS),
            null,
            SqlNodeList.EMPTY,
            null,
            null,
            null,
            null,
            null));
  }

  /**
   * Returns the relational SQL tree ready for dialect rendering.
   *
   * @return bound SQL tree
   */
  public SqlNode sql() {
    return input;
  }
}
