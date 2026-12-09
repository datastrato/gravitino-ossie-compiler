/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

/** SQL tokens shared by expression rewrites before parsing. */
public final class SqlTokenPatterns {
  /** String literal with doubled quotes. Possessive repetitions scan long tokens iteratively. */
  public static final String STRING = "'(?:[^']++|'')*+'";

  /** Delimited identifier with doubled quotes. */
  public static final String DOUBLE_QUOTED = "\"(?:[^\"]++|\"\")*+\"";

  /** Line or block comment. */
  public static final String COMMENT = "--[^\\r\\n]*|/\\*[\\s\\S]*?\\*/";

  /** Whitespace and comments between SQL tokens. */
  public static final String TRIVIA = "(?:\\s++|" + COMMENT + ")*+";

  private SqlTokenPatterns() {}
}
