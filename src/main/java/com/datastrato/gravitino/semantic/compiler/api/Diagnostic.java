/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.google.common.base.Preconditions;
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
    Preconditions.checkArgument(code != null, "code must not be null");
    Preconditions.checkArgument(message != null, "message must not be null");
    Preconditions.checkArgument(location != null, "location must not be null");
    this.code = code;
    this.message = message;
    this.location = location;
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

  @Override
  public String toString() {
    return code + ": " + message + " (" + location + ")";
  }
}
