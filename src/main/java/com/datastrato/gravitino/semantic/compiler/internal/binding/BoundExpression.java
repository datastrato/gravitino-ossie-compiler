/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.binding;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import org.apache.calcite.sql.SqlNode;

/** Internal expression with resolved model references and expanded physical columns. */
public final class BoundExpression {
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
