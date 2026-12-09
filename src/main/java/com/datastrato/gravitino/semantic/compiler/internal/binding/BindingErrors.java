/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.binding;

import com.datastrato.gravitino.semantic.compiler.internal.CompilerFailure;
import com.google.common.collect.ImmutableList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import javax.annotation.Nullable;

/** Bind independent selections and keep the first applicable diagnostic in spec order. */
public final class BindingErrors {
  private static final List<String> ORDER =
      ImmutableList.of(
          "E_INVALID_QUERY",
          "E_EMPTY_AGGREGATION_QUERY",
          "E_NAME_NOT_FOUND",
          "E_METRIC_IN_DIMENSIONS",
          "E_FIELD_IN_METRICS",
          "E_AGGREGATE_IN_WHERE",
          "E_WINDOW_IN_WHERE",
          "E_CROSS_DATASET_FILTER",
          "E_NAME_COLLISION",
          "E_INVALID_MODEL",
          "E_MISSING_EXPRESSION",
          "E_DUPLICATE_EXPRESSION",
          "E_INVALID_EXPRESSION",
          "E_AMBIGUOUS_PATH");
  @Nullable private CompilerFailure first;

  /**
   * @param action independent binding to attempt
   * @param <T> bound value type
   * @return the value or null if the binding reported a diagnostic
   */
  @Nullable
  public <T> T bind(Supplier<T> action) {
    try {
      return action.get();
    } catch (CompilerFailure failure) {
      record(failure);
      return null;
    }
  }

  /**
   * @param action independent validation to attempt
   */
  public void check(Runnable action) {
    try {
      action.run();
    } catch (CompilerFailure failure) {
      record(failure);
    }
  }

  /**
   * @param failure diagnostic from binding a member or query entry
   */
  public void record(CompilerFailure failure) {
    int rank = ORDER.indexOf(failure.getCode());
    // No later binding or graph search can outrank a known malformed request.
    if (rank <= 0) {
      throw failure;
    }
    if (first == null || rank < ORDER.indexOf(first.getCode())) {
      first = failure;
    }
  }

  /**
   * @param names normalized output names already in use
   * @param name output identifier as written
   * @param location query location
   */
  public void claim(Set<String> names, String name, String location) {
    if (!names.add(Identifiers.normalize(name))) {
      record(
          new CompilerFailure("E_NAME_COLLISION", "Duplicate output name " + name, location, null));
    }
  }

  /** Throws the first diagnostic at the highest applicable priority. */
  public void throwIfPresent() {
    if (first != null) {
      throw first;
    }
  }
}
