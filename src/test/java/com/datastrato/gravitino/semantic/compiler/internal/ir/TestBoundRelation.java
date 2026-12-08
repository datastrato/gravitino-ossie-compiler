/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.ir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.apache.calcite.sql.JoinConditionType;
import org.apache.calcite.sql.JoinType;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlJoin;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.junit.jupiter.api.Test;

class TestBoundRelation {
  private final BoundRelation orders =
      BoundRelation.of(new SqlIdentifier("orders", SqlParserPos.ZERO));
  private final BoundRelation customers =
      BoundRelation.of(new SqlIdentifier("customers", SqlParserPos.ZERO));
  private final SqlNode predicate = SqlLiteral.createBoolean(true, SqlParserPos.ZERO);

  @Test
  void buildsAnExplicitCrossJoinWithoutACondition() {
    SqlJoin join = (SqlJoin) orders.join(customers, JoinType.CROSS, null).sql();
    assertEquals(JoinType.CROSS, join.getJoinType());
    assertEquals(JoinConditionType.NONE, join.getConditionType());
    assertNull(join.getCondition());
  }

  @Test
  void preservesTheTypeAndPredicateOfAConditionalJoin() {
    for (JoinType type : List.of(JoinType.INNER, JoinType.LEFT)) {
      SqlJoin join = (SqlJoin) orders.join(customers, type, predicate).sql();
      assertEquals(type, join.getJoinType());
      assertEquals(JoinConditionType.ON, join.getConditionType());
      assertSame(predicate, join.getCondition());
    }
  }

  @Test
  void rejectsInconsistentJoinArguments() {
    assertThrows(
        IllegalArgumentException.class, () -> orders.join(customers, JoinType.INNER, null));
    assertThrows(IllegalArgumentException.class, () -> orders.join(customers, JoinType.LEFT, null));
    assertThrows(
        IllegalArgumentException.class, () -> orders.join(customers, JoinType.CROSS, predicate));
  }
}
