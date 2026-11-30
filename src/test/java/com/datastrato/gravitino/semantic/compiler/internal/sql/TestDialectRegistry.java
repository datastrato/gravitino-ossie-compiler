/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.internal.CompilerFailure;
import java.util.List;
import javax.annotation.Nullable;
import org.apache.calcite.sql.SqlNode;
import org.junit.jupiter.api.Test;

class TestDialectRegistry {

  private static final class StubDialect implements Dialect {
    private final String name;

    StubDialect(String name) {
      this.name = name;
    }

    @Override
    public String name() {
      return name;
    }

    @Override
    public SqlNode parseExpression(String text, String location) {
      throw new UnsupportedOperationException();
    }

    @Override
    public String render(SqlNode node) {
      throw new UnsupportedOperationException();
    }

    @Override
    public String quoteIdentifier(String identifier) {
      return "\"" + identifier + "\"";
    }

    @Override
    public SqlNode nullSafeEquals(SqlNode left, SqlNode right) {
      throw new UnsupportedOperationException();
    }

    @Override
    public SqlNode sortKey(SqlNode key, boolean descending, @Nullable Boolean nullsFirst) {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  void resolvesDialectsIgnoringCase() {
    Dialect trino = new StubDialect("trino");
    DialectRegistry registry = new DialectRegistry(trino);
    assertSame(trino, registry.require("TRINO", "dialect"));
    assertSame(trino, registry.require("Trino", "dialect"));
    assertEquals(List.of("TRINO"), registry.names());
  }

  @Test
  void reportsUnsupportedDialectWithRegisteredNames() {
    DialectRegistry registry =
        new DialectRegistry(new StubDialect("trino"), new StubDialect("spark"));
    CompilerFailure failure =
        assertThrows(CompilerFailure.class, () -> registry.require("mysql", "dialect"));
    assertEquals("E_UNSUPPORTED_DIALECT", failure.getCode());
    assertTrue(failure.getMessage().contains("SPARK"));
    assertTrue(failure.getMessage().contains("TRINO"));
    assertTrue(failure.getMessage().contains("mysql"));
  }

  @Test
  void rejectsDuplicateDialectIdentifiers() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new DialectRegistry(new StubDialect("trino"), new StubDialect("TRINO")));
  }
}
