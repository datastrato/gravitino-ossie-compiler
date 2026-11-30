/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import javax.annotation.Nullable;

/** Build and model provenance with output columns in projection order. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class CompilationMetadata {
  private static final String VERSION = loadVersion();
  @Nullable private final String ossieVersion;
  @Nullable private final List<OutputColumn> columns;

  /**
   * Creates metadata for one operation. Only successful compilation supplies columns.
   *
   * @param ossieVersion declared model version, when known
   * @param columns output columns of a successful compilation
   */
  public CompilationMetadata(@Nullable String ossieVersion, @Nullable List<OutputColumn> columns) {
    this.ossieVersion = ossieVersion;
    this.columns = columns == null ? null : Collections.unmodifiableList(new ArrayList<>(columns));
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

  /**
   * @return successful compile output columns, or null for other outcomes
   */
  @Nullable
  public List<OutputColumn> getColumns() {
    return columns;
  }

  /** Metadata for a projected dimension or metric. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static final class OutputColumn {
    private final String name;
    @Nullable private final String member;
    @Nullable private final String declaredType;

    /**
     * Creates a named output, optionally linked to its original model member and declared type.
     *
     * @param name final output name
     * @param member original model member, when available
     * @param declaredType type declared by the model
     */
    public OutputColumn(String name, @Nullable String member, @Nullable String declaredType) {
      this.name = Objects.requireNonNull(name, "name");
      this.member = member;
      this.declaredType = declaredType;
    }

    /**
     * @return the final SQL output name
     */
    public String getName() {
      return name;
    }

    /**
     * @return the unaliased model reference for a directly selected member
     */
    @Nullable
    public String getMember() {
      return member;
    }

    /**
     * @return the Ossie datatype when declared by the member
     */
    @Nullable
    public String getDeclaredType() {
      return declaredType;
    }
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
