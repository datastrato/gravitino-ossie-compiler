/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import javax.annotation.Nullable;

/**
 * A dialect diagnostic that the compiler returns to its caller without falling back to a dialect.
 */
public class DialectException extends RuntimeException {
  /** Stable diagnostic code. */
  private final String code;
  /** Query or model location. */
  private final String location;
  /** Related model member, when available. */
  @Nullable private final String member;

  /**
   * Creates a diagnostic for an unsupported or invalid expression or SQL representation.
   *
   * @param code stable diagnostic code
   * @param message human-readable explanation
   * @param location request or model location, or {@code sql} during generation
   * @param member related model member, or null
   */
  public DialectException(String code, String message, String location, @Nullable String member) {
    super(message);
    this.code = code;
    this.location = location;
    this.member = member;
  }

  /**
   * @return stable diagnostic code
   */
  public String getCode() {
    return code;
  }

  /**
   * @return diagnostic location
   */
  public String getLocation() {
    return location;
  }

  /**
   * @return related model member, or null
   */
  @Nullable
  public String getMember() {
    return member;
  }
}
