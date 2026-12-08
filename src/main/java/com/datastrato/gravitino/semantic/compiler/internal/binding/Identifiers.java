/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.binding;

import java.util.Locale;

/** Ossie identifier comparison rules shared by model loading and binding. */
public final class Identifiers {
  private Identifiers() {}

  /**
   * @param name a single identifier as written in a declaration or reference
   * @return its comparison key, preserving case and unescaping doubled quotes in quoted identifiers
   */
  public static String normalize(String name) {
    if (name.length() >= 2 && name.startsWith("\"") && name.endsWith("\"")) {
      return name.substring(1, name.length() - 1).replace("\"\"", "\"");
    }
    return name.toUpperCase(Locale.ROOT);
  }
}
