/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks;

import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;

/** Adapts native tokens to Calcite without rewriting literals, comments or quoted names. */
final class StarRocksSyntax {
  private StarRocksSyntax() {}

  static String adapt(String sql, String location) {
    if (sql == null) {
      return null;
    }
    StringBuilder result = new StringBuilder();
    String previous = "";
    for (int i = 0; i < sql.length(); ) {
      char c = sql.charAt(i);
      if (sql.startsWith("--", i) || sql.startsWith("/*", i)) {
        boolean block = sql.startsWith("/*", i);
        int end = block ? sql.indexOf("*/", i + 2) : sql.indexOf('\n', i + 2);
        if (end < 0 && block) {
          throw invalid(location, "Unterminated comment");
        }
        end = end < 0 ? sql.length() : end + (block ? 2 : 1);
        result.append(sql, i, end);
        i = end;
      } else if (c == '\'' || c == '"' || c == '`') {
        boolean identifier = c == '`';
        StringBuilder value = new StringBuilder();
        int start = i++;
        boolean closed = false;
        while (i < sql.length()) {
          char next = sql.charAt(i++);
          if (next == c) {
            if (i < sql.length() && sql.charAt(i) == c) {
              value.append(c);
              i++;
            } else {
              closed = true;
              break;
            }
          } else if (!identifier && next == '\\') {
            if (i == sql.length()) {
              throw invalid(location, "Unterminated string escape");
            }
            char escaped = sql.charAt(i++);
            switch (escaped) {
              case '0':
                value.append('\0');
                break;
              case 'b':
                value.append('\b');
                break;
              case 'n':
                value.append('\n');
                break;
              case 'r':
                value.append('\r');
                break;
              case 't':
                value.append('\t');
                break;
              case 'Z':
                value.append((char) 26);
                break;
                // LIKE consumes these escapes, so keep the backslash in the literal value.
              case '%':
              case '_':
                value.append('\\').append(escaped);
                break;
              default:
                value.append(escaped);
            }
          } else {
            value.append(next);
          }
        }
        if (!closed) {
          throw invalid(location, "Unterminated quoted token at character " + start);
        }
        if (identifier) {
          result.append('`').append(value.toString().replace("`", "``")).append('`');
        } else {
          result.append('\'').append(value.toString().replace("'", "''")).append('\'');
        }
        previous = "";
      } else if (sql.startsWith("<=>", i)) {
        result.append(" IS NOT DISTINCT FROM ");
        i += 3;
        previous = "";
      } else if (Character.isLetter(c) || c == '_') {
        int start = i++;
        while (i < sql.length()
            && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
          i++;
        }
        String token = sql.substring(start, i);
        int next = i;
        while (next < sql.length() && Character.isWhitespace(sql.charAt(next))) {
          next++;
        }
        boolean typedLiteral =
            next < sql.length() && (sql.charAt(next) == '\'' || sql.charAt(next) == '"');
        result.append(
            token.equalsIgnoreCase("DATETIME") && (previous.equalsIgnoreCase("AS") || typedLiteral)
                ? "TIMESTAMP"
                : token);
        previous = token;
      } else {
        result.append(c);
        if (!Character.isWhitespace(c)) {
          previous = "";
        }
        i++;
      }
    }
    return result.toString();
  }

  private static DialectException invalid(String location, String message) {
    return new DialectException("E_INVALID_EXPRESSION", message, location, null);
  }
}
