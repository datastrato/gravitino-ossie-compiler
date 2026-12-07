/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.google.common.base.Preconditions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** One executable statement and its columns in SQL projection order. */
public final class CompiledQuery {
  private final String sql;
  private final List<OutputColumn> columns;

  /**
   * @param sql generated statement
   * @param columns columns in projection order
   */
  public CompiledQuery(String sql, List<OutputColumn> columns) {
    Preconditions.checkArgument(sql != null, "sql must not be null");
    Preconditions.checkArgument(columns != null, "columns must not be null");
    this.sql = sql;
    this.columns = Collections.unmodifiableList(new ArrayList<>(columns));
  }

  /** @return the generated SQL statement */
  public String getSql() {
    return sql;
  }

  /** @return immutable projected columns, including the final output names */
  public List<OutputColumn> getColumns() {
    return columns;
  }
}
