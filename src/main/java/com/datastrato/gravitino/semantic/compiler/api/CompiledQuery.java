/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** One executable statement and its columns in SQL projection order. */
public final class CompiledQuery {
  private final String sql;
  private final List<OutputColumn> columns;

  /**
   * @param sql generated statement
   * @param columns columns in projection order
   */
  public CompiledQuery(String sql, List<OutputColumn> columns) {
    this.sql = Objects.requireNonNull(sql, "sql");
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
