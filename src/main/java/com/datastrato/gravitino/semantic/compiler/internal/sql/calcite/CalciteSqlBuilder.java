/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.calcite;

import java.util.Arrays;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.pretty.SqlPrettyWriter;

/** Shared SQL AST helpers for Calcite-based rendering. */
public final class CalciteSqlBuilder {
  /** Parser position shared by generated nodes. */
  public static final SqlParserPos POS = SqlParserPos.ZERO;

  private CalciteSqlBuilder() {}

  /**
   * Creates a qualified identifier.
   *
   * @param parts identifier parts, such as {@code o, amount}
   * @return qualified identifier
   */
  public static SqlIdentifier identifier(String... parts) {
    // An output or relation named CURRENT_DATE is an identifier even when it has only one part.
    return new SqlIdentifier(Arrays.asList(parts), SqlParserPos.QUOTED_ZERO);
  }

  /**
   * Formats an AST as one SQL statement using the supplied dialect.
   *
   * @param sql query AST, treated as read-only
   * @param dialect dialect responsible for identifier quoting, types, and pagination syntax
   * @return SQL with quoted identifiers and a terminating semicolon
   */
  public static String render(SqlNode sql, SqlDialect dialect) {
    return new SqlPrettyWriter(
                SqlPrettyWriter.config()
                    .withDialect(dialect)
                    .withQuoteAllIdentifiers(true)
                    .withClauseStartsLine(true))
            .format(sql)
        + ";";
  }
}
