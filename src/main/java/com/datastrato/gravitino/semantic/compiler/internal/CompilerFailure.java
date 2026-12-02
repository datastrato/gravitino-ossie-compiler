/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal;

import com.datastrato.gravitino.semantic.compiler.api.Diagnostic;
import javax.annotation.Nullable;

/** Internal diagnostic carrier shared by the compiler's processing stages. */
public final class CompilerFailure extends RuntimeException {
  /** Stable diagnostic code. */
  private final String code;
  /** Query or model location. */
  private final String location;
  /** Related model member, when available. */
  @Nullable private final String member;

  /**
   * Creates a failure that the compiler entry point converts to a diagnostic result.
   *
   * @param code stable diagnostic code
   * @param message diagnostic description
   * @param location request or model location
   * @param member related model member, or null
   */
  public CompilerFailure(String code, String message, String location, @Nullable String member) {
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

  /**
   * @return the diagnostic reported by this failure
   */
  public Diagnostic diagnostic() {
    return new Diagnostic(getCode(), getMessage(), getLocation(), getMember());
  }
}
