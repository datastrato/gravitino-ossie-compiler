/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.binding;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.util.SqlShuttle;

/** Internal expression with resolved model references and expanded physical columns. */
public final class BoundExpression {
  /**
   * @param expression bound expression
   * @return qualified columns in encounter order
   */
  public static Set<List<String>> columns(SqlNode expression) {
    Set<List<String>> columns = new LinkedHashSet<>();
    expression.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlIdentifier field) {
            if (field.names.size() == 2) {
              columns.add(field.names);
            }
            return field;
          }
        });
    return columns;
  }

  /**
   * @param node bound expression
   * @return whether this bound expression can be evaluated before deduplication
   */
  public static boolean deterministic(SqlNode node) {
    if (node instanceof SqlIdentifier || node instanceof SqlLiteral) {
      return true;
    }
    if (!(node instanceof SqlCall)) {
      return false;
    }
    SqlCall call = (SqlCall) node;
    if (call.getOperator() instanceof SqlUnresolvedFunction
        || !call.getOperator().isDeterministic()
        || call.getOperator().isDynamicFunction()) {
      return false;
    }
    return call.getOperandList().stream().allMatch(arg -> arg == null || deterministic(arg));
  }

  private final SqlNode semantic;
  private final SqlNode physical;
  private final Set<String> datasets;

  /**
   * Creates a bound expression.
   *
   * @param semantic expression using canonical model Field names
   * @param physical expression with Field definitions expanded when requested
   * @param datasets normalized names of referenced datasets, in encounter order
   */
  public BoundExpression(SqlNode semantic, SqlNode physical, Set<String> datasets) {
    this.semantic = semantic;
    this.physical = physical;
    this.datasets = Collections.unmodifiableSet(new LinkedHashSet<>(datasets));
  }

  /**
   * @return expression using model Field names
   */
  public SqlNode getSemantic() {
    return semantic;
  }

  /**
   * @return expression with Field definitions expanded when requested
   */
  public SqlNode getPhysical() {
    return physical;
  }

  /**
   * @return referenced dataset names in encounter order
   */
  public Set<String> getDatasets() {
    return datasets;
  }
}
