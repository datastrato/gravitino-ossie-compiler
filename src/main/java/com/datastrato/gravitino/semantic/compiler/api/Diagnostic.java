/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import java.util.Objects;
import javax.annotation.Nullable;

/** A stable compiler failure with an input location and optional model member. */
public final class Diagnostic {
  private final String code;
  private final String message;
  private final String location;
  @Nullable private final String member;

  /**
   * Creates a diagnostic.
   *
   * @param code stable machine-readable code
   * @param message actionable description
   * @param location query or model input path
   * @param member relevant model member, if any
   */
  public Diagnostic(String code, String message, String location, @Nullable String member) {
    this.code = Objects.requireNonNull(code, "code");
    this.message = Objects.requireNonNull(message, "message");
    this.location = Objects.requireNonNull(location, "location");
    this.member = member;
  }
  /**
   * @return stable machine-readable code
   */
  public String getCode() {
    return code;
  }
  /**
   * @return actionable description
   */
  public String getMessage() {
    return message;
  }
  /**
   * @return query or model input path
   */
  public String getLocation() {
    return location;
  }
  /**
   * @return relevant member, or null
   */
  @Nullable
  public String getMember() {
    return member;
  }
}
