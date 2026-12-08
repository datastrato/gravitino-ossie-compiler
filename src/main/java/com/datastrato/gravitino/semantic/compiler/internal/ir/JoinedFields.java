/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.ir;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.identifier;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.fun.SqlCase;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;

/** Binds named fields of one optionally matched table occurrence. */
public final class JoinedFields {
  private final String alias;
  private final List<String> columns;
  private final String marker;
  private boolean markerUsed;

  /**
   * @param alias SQL alias assigned to this relationship path
   * @param columns physical input columns read from this occurrence
   */
  public JoinedFields(String alias, Collection<String> columns) {
    this.alias = alias;
    this.columns = new ArrayList<>(columns);
    String name = "_matched";
    while (columns.stream().anyMatch(name::equalsIgnoreCase)) {
      name += "_";
    }
    this.marker = name;
  }

  /**
   * @param expression a named field's physical formula, qualified for this table occurrence
   * @return its value on a matched row, or NULL on the padded side of a LEFT JOIN
   */
  public SqlNode value(SqlNode expression) {
    // A bare name such as CURRENT_DATE is a function, not a column of this occurrence.
    if (expression instanceof SqlIdentifier && ((SqlIdentifier) expression).names.size() > 1) {
      return expression;
    }
    markerUsed = true;
    return SqlCase.createSwitched(
        POS,
        null,
        SqlNodeList.of(identifier(alias, marker)),
        SqlNodeList.of(expression),
        SqlLiteral.createNull(POS));
  }

  /**
   * @return the source projection needed by the bound fields, or empty for an ordinary join
   */
  public List<SqlNode> projection() {
    if (!markerUsed) {
      return Collections.emptyList();
    }
    List<SqlNode> projection = new ArrayList<>();
    for (String column : columns) {
      projection.add(identifier(alias, column));
    }
    projection.add(
        SqlStdOperatorTable.AS.createCall(
            POS, SqlLiteral.createBoolean(true, POS), identifier(marker)));
    return projection;
  }
}
