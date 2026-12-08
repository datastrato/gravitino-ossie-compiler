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
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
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
  void parsesNamedSourcesWithoutDroppingCharacters() {
    Dialect dialect = new StubDialect("test");
    for (String name : List.of("orders", "order-items", "2024_orders", "select-items", "_a$b")) {
      SqlIdentifier table = (SqlIdentifier) dialect.parseSource("sales.mart." + name);
      assertEquals(List.of("sales", "mart", name), table.names);
    }
    for (String part : List.of("` order.items `", "\" order.items \"")) {
      SqlIdentifier table = (SqlIdentifier) dialect.parseSource("sales." + part);
      assertEquals(List.of("sales", " order.items "), table.names);
    }
    assertEquals(
        List.of("a`b", "c\"d"),
        ((SqlIdentifier) dialect.parseSource("`a``b`.\"c\"\"d\"")).names);
    for (String bad : List.of(" orders", "orders ", "sales .orders", "sales. orders",
        "sales.\"orders\" ", "sales..orders", "sales.", "a/b", "-orders")) {
      DialectException error = assertThrows(DialectException.class, () -> dialect.parseSource(bad));
      assertEquals("E_INVALID_MODEL", error.getCode(), bad);
    }
  }

  @Test
  void rejectsPaddingAroundTableNamesThatLookLikeQueries() {
    Dialect dialect = new StubDialect("test");
    SqlIdentifier table = (SqlIdentifier) dialect.parseSource("select-1");
    assertEquals(List.of("select-1"), table.names);
    for (String padded : List.of(" select-1", "select-1 ", " select-1 ")) {
      DialectException error =
          assertThrows(DialectException.class, () -> dialect.parseSource(padded));
      assertEquals("E_INVALID_MODEL", error.getCode(), padded);
      assertEquals("source", error.getLocation(), padded);
    }
    assertEquals(SqlKind.SELECT, dialect.parseSource("  SELECT 1  ").getKind());
  }

  @Test
  void parsesInlineSourcesByQueryKind() {
    Dialect dialect = new StubDialect("test");
    for (String comment : List.of("/* daily snapshot */ ", "-- daily snapshot\n")) {
      SqlNode query = dialect.parseSource(comment + "SELECT * FROM orders");
      assertEquals(SqlKind.SELECT, query.getKind(), comment);
    }
    assertEquals(SqlKind.EXPLICIT_TABLE, dialect.parseSource("TABLE orders").getKind());
  }

  @Test
  void rejectsACommentedDeleteAsADatasetSource() {
    Dialect dialect = new StubDialect("test");
    DialectException error =
        assertThrows(
            DialectException.class,
            () -> dialect.parseSource("/* daily snapshot */ DELETE FROM orders"));
    assertEquals("E_INVALID_MODEL", error.getCode());
    assertEquals("source", error.getLocation());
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
