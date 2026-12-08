/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Translates collection types in CAST and TRY_CAST to syntax shared by Calcite and Trino. */
final class TrinoCastTypes {
  private static final Pattern TOKENS =
      Pattern.compile(
          TrinoExpressions.QUOTED_OR_COMMENT
              + "|\\b(?<call>TRY_CAST|CAST|ARRAY|MAP)\\b"
              + TrinoExpressions.TRIVIA
              + "\\(|\\bAS\\b|[()<>,]",
          Pattern.CASE_INSENSITIVE);

  private enum Context {
    EXPRESSION,
    CAST_VALUE,
    TYPE,
    ARRAY,
    MAP,
    ANGLE;

    boolean isType() {
      return this != EXPRESSION && this != CAST_VALUE;
    }
  }

  private TrinoCastTypes() {}

  static String normalize(String sql, String errorCode, String location) {
    Matcher tokens = TOKENS.matcher(sql);
    Deque<Context> scopes = new ArrayDeque<>();
    StringBuffer result = new StringBuffer();
    while (tokens.find()) {
      String token = tokens.group();
      String call = tokens.group("call");
      Context scope = scopes.peek();
      boolean inType = scope != null && scope.isType();
      if ("AS".equalsIgnoreCase(token) && scope == Context.CAST_VALUE) {
        scopes.pop();
        scopes.push(Context.TYPE);
      } else if (inType && "ARRAY".equalsIgnoreCase(call)) {
        // ARRAY(T) -> T ARRAY, including nested arrays and row element types.
        tokens.appendReplacement(result, " ");
        scopes.push(Context.ARRAY);
      } else if (inType && "MAP".equalsIgnoreCase(call)) {
        tokens.appendReplacement(result, "MAP<");
        scopes.push(Context.MAP);
      } else if ("CAST".equalsIgnoreCase(call) || "TRY_CAST".equalsIgnoreCase(call)) {
        scopes.push(Context.CAST_VALUE);
      } else if (inType && "<".equals(token)) {
        scopes.push(Context.ANGLE);
      } else if (call != null || "(".equals(token)) {
        scopes.push(inType ? Context.TYPE : Context.EXPRESSION);
      } else if (")".equals(token) || (scope == Context.ANGLE && ">".equals(token))) {
        scopes.poll();
        if (scope == Context.ARRAY) {
          tokens.appendReplacement(result, " ARRAY ");
        } else if (scope == Context.MAP) {
          tokens.appendReplacement(result, "> ");
        }
      } else if (scope == Context.ARRAY && ",".equals(token)) {
        throw new DialectException(errorCode, "ARRAY requires one element type", location, null);
      }
    }
    return result.length() == 0 ? sql : tokens.appendTail(result).toString();
  }
}
