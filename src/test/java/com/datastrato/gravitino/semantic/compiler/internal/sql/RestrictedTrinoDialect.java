/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.TrinoDialect;
import javax.annotation.Nullable;
import org.apache.calcite.sql.SqlNode;

/** Exercises SQL generation with native syntax disabled on an otherwise Trino-compatible engine. */
public final class RestrictedTrinoDialect implements Dialect {
  @Override
  public boolean supportsNative(SqlFeature feature) {
    return false;
  }

  @Override
  public String name() {
    return TrinoDialect.INSTANCE.name();
  }

  @Override
  public String render(SqlNode node) {
    return TrinoDialect.INSTANCE.render(node);
  }

  @Override
  public String renderQuery(SqlNode sql) {
    return TrinoDialect.INSTANCE.renderQuery(sql);
  }

  @Override
  public SqlNode parseExpression(String text, String location) {
    return TrinoDialect.INSTANCE.parseExpression(text, location);
  }

  @Override
  public String quoteIdentifier(String name) {
    return TrinoDialect.INSTANCE.quoteIdentifier(name);
  }

  @Override
  public SqlNode nullSafeEquals(SqlNode left, SqlNode right) {
    throw new AssertionError("native null-safe equals");
  }

  @Override
  public SqlNode sortKey(SqlNode key, boolean descending, @Nullable Boolean first) {
    throw new AssertionError("native null ordering");
  }
}
