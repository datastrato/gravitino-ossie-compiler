/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal;

import com.datastrato.gravitino.semantic.compiler.api.OssieModel;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Reads compiler inputs from shared Ossie fixtures. */
public final class TestModels {
  private TestModels() {}

  public static List<String> longLiteralBodies() {
    return List.of("a".repeat(100_000), "''".repeat(50_000), " ".repeat(100_000));
  }

  public static String longSqlTrivia() {
    return " /* c */".repeat(20_000);
  }

  public static OssieModel load(String yaml) {
    var result = OssieModel.parse(yaml);
    org.junit.jupiter.api.Assertions.assertTrue(
        result.isSuccess(), () -> result.getDiagnostics().toString());
    return result.getValue();
  }

  static String readResource(String name) throws IOException {
    try (InputStream input = TestModels.class.getResourceAsStream(name)) {
      if (input == null) {
        throw new IOException("Missing resource: " + name);
      }
      ByteArrayOutputStream buffer = new ByteArrayOutputStream();
      byte[] chunk = new byte[8192];
      int read;
      while ((read = input.read(chunk)) != -1) {
        buffer.write(chunk, 0, read);
      }
      return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }
  }
}
