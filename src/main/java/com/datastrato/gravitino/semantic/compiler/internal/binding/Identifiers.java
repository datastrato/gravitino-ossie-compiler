/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.binding;

import java.util.Locale;
import java.util.regex.Pattern;

/** Ossie identifier comparison rules shared by model loading and binding. */
public final class Identifiers {
  private static final Pattern OUTPUT_IDENTIFIER =
      Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_$]*|\"(?:[^\"]|\"\")+\"");

  /**
   * @param alias an explicit output identifier, including any SQL delimiters
   * @return whether the spelling names a nonempty Layer 1 identifier of at most 128 characters
   */
  public static boolean validAlias(String alias) {
    // A supplementary character or an escaped quote uses two UTF-16 code units in its spelling.
    if (alias.length() > 258 || !OUTPUT_IDENTIFIER.matcher(alias).matches()) {
      return false;
    }
    String label = alias.startsWith("\"") ? normalize(alias) : alias;
    return label.codePointCount(0, label.length()) <= 128;
  }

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
