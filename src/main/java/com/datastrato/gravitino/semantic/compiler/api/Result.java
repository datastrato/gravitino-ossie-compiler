/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import javax.annotation.Nullable;

/**
 * Either a successful value or one or more diagnostics, never both.
 *
 * @param <T> value type
 */
public final class Result<T> {
  @Nullable private final T value;
  private final List<Diagnostic> diagnostics;

  private final CompilationMetadata metadata;

  private Result(@Nullable T value, List<Diagnostic> diagnostics, CompilationMetadata metadata) {
    this.metadata = Objects.requireNonNull(metadata, "metadata");
    this.value = value;
    this.diagnostics = Collections.unmodifiableList(new ArrayList<>(diagnostics));
  }

  /**
   * Creates a success.
   *
   * @param value non-null result
   * @param <T> value type
   * @return successful result
   */
  public static <T> Result<T> success(T value) {
    return success(value, new CompilationMetadata(null));
  }

  /**
   * Returns a successful value together with provenance.
   *
   * @param <T> result value type
   * @param value successful value
   * @param metadata metadata of this operation
   * @return successful result
   */
  public static <T> Result<T> success(T value, CompilationMetadata metadata) {
    return new Result<>(Objects.requireNonNull(value, "value"), Collections.emptyList(), metadata);
  }

  /**
   * Creates a failure.
   *
   * @param diagnostic failure description
   * @param <T> value type
   * @return failed result without a value
   */
  public static <T> Result<T> failure(Diagnostic diagnostic) {
    return failure(diagnostic, new CompilationMetadata(null));
  }

  /**
   * Returns the diagnostic and the provenance of the failed operation.
   *
   * @param <T> result value type
   * @param diagnostic failure diagnostic
   * @param metadata metadata of this operation
   * @return failed result
   */
  public static <T> Result<T> failure(Diagnostic diagnostic, CompilationMetadata metadata) {
    return new Result<>(
        null,
        Collections.singletonList(Objects.requireNonNull(diagnostic, "diagnostic")),
        metadata);
  }

  /**
   * @return metadata independently of the result value
   */
  public CompilationMetadata getMetadata() {
    return metadata;
  }

  /**
   * @return whether the operation produced a non-null value
   */
  public boolean isSuccess() {
    return value != null;
  }

  /**
   * @return the value on success, or null on failure. Check {@link #isSuccess()} first.
   */
  @Nullable
  public T getValue() {
    return value;
  }

  /**
   * @return immutable diagnostics; empty on success
   */
  public List<Diagnostic> getDiagnostics() {
    return diagnostics;
  }
}
