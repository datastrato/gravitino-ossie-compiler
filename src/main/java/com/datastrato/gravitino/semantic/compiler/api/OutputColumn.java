/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.google.common.base.Preconditions;
import javax.annotation.Nullable;

/** Metadata for a projected dimension or metric. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class OutputColumn {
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
    Preconditions.checkArgument(name != null, "name must not be null");
    this.name = name;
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
