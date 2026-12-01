/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.Properties;
import javax.annotation.Nullable;

/** Build and model provenance. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class CompilationMetadata {
  private static final String VERSION = loadVersion();
  @Nullable private final String ossieVersion;

  /**
   * Creates metadata for one operation.
   *
   * @param ossieVersion declared model version, when known
   */
  public CompilationMetadata(@Nullable String ossieVersion) {
    this.ossieVersion = ossieVersion;
  }

  /**
   * @return the version stamped into the compiler artifact
   */
  public String getCompilerVersion() {
    return VERSION;
  }

  /**
   * @return the model's declared Ossie version, when known
   */
  @Nullable
  public String getOssieVersion() {
    return ossieVersion;
  }

  private static String loadVersion() {
    try (InputStream input = CompilationMetadata.class.getResourceAsStream("compiler.properties")) {
      if (input == null) {
        throw new IllegalStateException("Missing compiler build metadata");
      }
      Properties properties = new Properties();
      properties.load(input);
      return Objects.requireNonNull(properties.getProperty("version"), "compiler version");
    } catch (IOException e) {
      throw new IllegalStateException("Cannot read compiler build metadata", e);
    }
  }
}
