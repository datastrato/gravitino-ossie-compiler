/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestGoldenFiles {
  @TempDir Path directory;

  @Test
  void missingAndChangedBaselinesFailWithoutWritingExpectedFiles() throws Exception {
    Path expected = directory.resolve("expected");
    Path actual = directory.resolve("actual");
    Path relative = Paths.get("monthly", "trino", "expected.sql");
    GoldenFiles files = new GoldenFiles(expected, actual, false);
    assertThrows(AssertionError.class, () -> files.check(relative, "SELECT 1;"));
    assertFalse(Files.exists(expected.resolve(relative)));
    assertEquals("SELECT 1;", read(actual.resolve(relative)));

    Files.createDirectories(expected.resolve(relative).getParent());
    write(expected.resolve(relative), "SELECT 2;\n");
    assertThrows(AssertionError.class, () -> files.check(relative, "SELECT 1;"));
    assertEquals("SELECT 2;\n", read(expected.resolve(relative)));
  }

  @Test
  void sqlSnapshotsPreserveAllOutputBytes() throws Exception {
    Path name = Paths.get("expected", "trino.sql");
    Path expected = directory.resolve(name);
    String sql = "  SELECT 'a  b'\r\nAS \"Amount\";  \n";
    GoldenFiles update = new GoldenFiles(directory, directory.resolve("actual"), true);
    GoldenFiles compare = new GoldenFiles(directory, directory.resolve("actual"), false);
    update.check(name, sql);
    assertEquals(sql, read(expected));
    compare.check(name, sql);
    for (String changed :
        Arrays.asList(
            sql.trim(),
            sql.replace("\r\n", "\n"),
            sql.substring(0, sql.length() - 1),
            sql.replace("a  b", "a b"),
            sql.replace("Amount", "amount"))) {
      assertThrows(AssertionError.class, () -> compare.check(name, changed));
    }
    write(expected, sql + "\n");
    assertThrows(AssertionError.class, () -> compare.check(name, sql));
  }

  @Test
  void jsonComparisonIgnoresObjectKeyOrderButPreservesArrayOrder() throws Exception {
    Path relative = directory.resolve("explain.json");
    write(relative, "{\"type\":\"OUTPUT\",\"outputs\":[\"a\",\"b\"]}");
    GoldenFiles files = new GoldenFiles(directory, directory.resolve("actual"), false);
    Path name = directory.relativize(relative);
    files.check(name, "{\"outputs\":[\"a\",\"b\"],\"type\":\"OUTPUT\"}");
    assertThrows(
        AssertionError.class,
        () -> files.check(name, "{\"type\":\"OUTPUT\",\"outputs\":[\"b\",\"a\"]}"));
  }

  @Test
  void malformedJsonBaselinesCannotPassByIgnoringContent() throws Exception {
    Path relative = directory.resolve("explain.json");
    GoldenFiles files = new GoldenFiles(directory, directory.resolve("actual"), false);
    for (String invalid :
        Arrays.asList("{\"type\":\"OUTPUT\"} {}", "{\"type\":\"SCAN\",\"type\":\"OUTPUT\"}")) {
      write(relative, invalid);
      assertThrows(
          IOException.class,
          () -> files.check(directory.relativize(relative), "{\"type\":\"OUTPUT\"}"));
    }
  }

  @Test
  void malformedQueryDocumentsCannotMatchSemanticErrors() throws Exception {
    Path query = directory.resolve("query.json");
    for (String invalid :
        Arrays.asList("", "{", "{\"filter\":\"FALSE\",\"filter\":null}", "{\"filter\":null} {}")) {
      write(query, invalid);
      assertThrows(IOException.class, () -> CompilerGoldenCases.readQuery(query), invalid);
    }
    write(query, "{\"filter\":null}");
    assertThrows(IllegalArgumentException.class, () -> CompilerGoldenCases.readQuery(query));
  }

  @Test
  void updateReplacesOnlyTheRequestedFile() throws Exception {
    Path first = directory.resolve("first/trino/expected.sql");
    Path second = directory.resolve("second/trino/expected.sql");
    GoldenFiles update = new GoldenFiles(directory, directory.resolve("actual"), true);
    update.check(directory.relativize(first), "SELECT 1;");
    update.check(directory.relativize(second), "SELECT 2;");
    update.check(directory.relativize(first), "SELECT 3;");
    assertEquals("SELECT 3;", read(first));
    assertEquals("SELECT 2;", read(second));
    assertFalse(Files.exists(directory.resolve("actual")));
  }

  @Test
  void updatingAnExpectedErrorRemovesOnlyItsSnapshot() throws Exception {
    Path sql = Paths.get("trino.sql");
    Path plan = directory.resolve("plan.json");
    write(directory.resolve(sql), "SELECT 1;");
    write(plan, "{}");
    GoldenFiles compare = new GoldenFiles(directory, directory.resolve("actual"), false);
    GoldenFiles update = new GoldenFiles(directory, directory.resolve("actual"), true);

    assertThrows(AssertionError.class, () -> compare.checkAbsent(sql));
    assertEquals("SELECT 1;", read(directory.resolve(sql)));
    update.checkAbsent(sql);
    assertFalse(Files.exists(directory.resolve(sql)));
    update.checkAbsent(sql);
    compare.checkAbsent(sql);
    assertEquals("{}", read(plan));
  }

  @Test
  void selectionsAreExactAndRequireAModel() throws Exception {
    Path dir = directory.resolve("cases/first");
    Files.createDirectories(dir);
    write(
        dir.resolve("case.yaml"), "description: example\ncovers: [selection]\ndialects: [trino]\n");
    write(dir.resolve("query.json"), "{\"metrics\":[\"revenue\"]}");
    assertThrows(AssertionError.class, () -> CompilerGoldenCases.load(directory, "all", "all"));
    write(dir.resolve("model.yaml"), "name: test");
    assertEquals("first", CompilerGoldenCases.load(directory, "all", "all").get(0).id());
    assertThrows(AssertionError.class, () -> CompilerGoldenCases.load(directory, "typo", "all"));
    assertThrows(AssertionError.class, () -> CompilerGoldenCases.load(directory, "first", "spark"));
    write(dir.resolve("query.json"), "{\"unknown\":true}");
    assertThrows(
        IllegalArgumentException.class,
        () -> CompilerGoldenCases.load(directory, "all", "all").get(0).query());
  }

  private static String read(Path path) throws IOException {
    return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
  }

  private static void write(Path path, String content) throws IOException {
    Files.write(path, content.getBytes(StandardCharsets.UTF_8));
  }
}
