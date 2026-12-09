/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Compares compiler outputs with reviewed files, or explicitly updates selected baselines. */
final class GoldenFiles {
  private static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private final Path expectedRoot;
  private final Path actualRoot;
  private final boolean update;

  GoldenFiles(Path expectedRoot, Path actualRoot, boolean update) {
    this.expectedRoot = expectedRoot;
    this.actualRoot = actualRoot;
    this.update = update;
  }

  void check(Path relativePath, String actual) throws IOException {
    Path expectedFile = expectedRoot.resolve(relativePath);
    // SQL is compared exactly as the API returns it. JSON is compared structurally.
    boolean json = relativePath.toString().endsWith(".json");
    byte[] output = (json ? actual + "\n" : actual).getBytes(StandardCharsets.UTF_8);
    if (update) {
      write(expectedFile, output);
      return;
    }

    Path actualFile = actualRoot.resolve(relativePath);
    if (!Files.isRegularFile(expectedFile)) {
      write(actualFile, output);
      fail("Missing golden file: " + expectedFile + "; actual output: " + actualFile);
    }

    byte[] expected = Files.readAllBytes(expectedFile);
    boolean matches;
    if (json) {
      JsonNode expectedJson = JSON.readTree(expected);
      JsonNode actualJson = JSON.readTree(output);
      matches = expectedJson.equals(actualJson);
    } else {
      matches = Arrays.equals(expected, output);
    }
    if (!matches) {
      write(actualFile, output);
      assertArrayEquals(
          expected, output, "Golden mismatch: " + expectedFile + "; actual output: " + actualFile);
    }
  }

  void checkAbsent(Path relativePath) throws IOException {
    Path expectedFile = expectedRoot.resolve(relativePath);
    if (update) {
      Files.deleteIfExists(expectedFile);
    } else {
      assertFalse(
          Files.exists(expectedFile),
          () -> "Unexpected snapshot for failed operation: " + expectedFile);
    }
  }

  private static void write(Path path, byte[] content) throws IOException {
    Files.createDirectories(path.getParent());
    Files.write(path, content);
  }
}
