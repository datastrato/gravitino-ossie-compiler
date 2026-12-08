/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.calcite.sql.SqlBinaryOperator;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlCharStringLiteral;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLambda;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.util.SqlShuttle;

/**
 * Preserves Trino literals and postfix time zones when parsing expressions and queries in Calcite.
 */
final class TrinoExpressions {
  private static final String STRING = "'(?:''|[^'])*'";
  private static final String COMMENT = "--[^\\r\\n]*|/\\*[\\s\\S]*?\\*/";
  private static final String TRIVIA = "(?:\\s++|" + COMMENT + ")*";
  private static final String UNIT = "(?:YEAR|MONTH|DAY|HOUR|MINUTE|SECOND)\\b";
  private static final String INTERVAL =
      String.join(TRIVIA, "INTERVAL\\b", "(?:[+-]" + TRIVIA + ")?" + STRING, UNIT)
          + "(?:"
          + TRIVIA
          + "TO\\b"
          + TRIVIA
          + UNIT
          + ")?";
  private static final String POSTFIX =
      String.join(
          TRIVIA, "\\bAT\\b", "TIME\\b", "ZONE\\b", "(?<zone>" + STRING + "|" + INTERVAL + ")");
  private static final String DECIMAL = "\\bDECIMAL\\b" + TRIVIA + "(?<decimal>" + STRING + ")";
  private static final String BINARY = "\\bX'(?<hex>[a-f0-9\\s]*)'";
  // Calcite reserves these names but accepts them as quoted custom EXTRACT fields.
  private static final String ZONE_FIELD =
      String.join(TRIVIA, "\\bEXTRACT\\b", "\\(", "(?<field>TIMEZONE_(?:HOUR|MINUTE))\\b");
  private static final Pattern TOKEN =
      Pattern.compile(
          String.join(
              "|", STRING, "\"(?:\"\"|[^\"])*\"", COMMENT, POSTFIX, DECIMAL, BINARY, ZONE_FIELD),
          Pattern.CASE_INSENSITIVE);
  private static final SqlBinaryOperator AT_TIME_ZONE =
      new SqlBinaryOperator("AT TIME ZONE", SqlKind.OTHER, 80, true, null, null, null);

  private TrinoExpressions() {}

  static SqlNode parse(String text, Function<String, SqlNode> parser) {
    if (text == null) {
      return parser.apply(null);
    }
    String lower = text.toLowerCase(Locale.ROOT);
    if (!lower.contains("zone") && !lower.contains("decimal") && !lower.contains("x'")) {
      return parser.apply(text);
    }
    String prefix = "__ossie_";
    while (lower.contains(prefix)) {
      prefix += "_";
    }
    String zoneMarker = prefix + "time_zone";
    String decimalMarker = prefix + "decimal";
    Matcher tokens = TOKEN.matcher(text);
    StringBuffer rewritten = new StringBuffer();
    while (tokens.find()) {
      String replacement;
      if (tokens.group("zone") != null) {
        // A subscript has the same postfix binding as the time-zone operator.
        replacement = "[" + zoneMarker + "(" + tokens.group("zone") + ")]";
      } else if (tokens.group("decimal") != null) {
        // Let Calcite validate the number, but keep the original spelling and explicit type.
        replacement = decimalMarker + "(" + tokens.group() + ", " + tokens.group("decimal") + ")";
      } else if (tokens.group("field") != null) {
        replacement =
            tokens.group().substring(0, tokens.start("field") - tokens.start())
                + "\""
                + tokens.group("field")
                + "\"";
      } else if (tokens.group("hex") != null) {
        replacement = "X'" + tokens.group("hex").replaceAll("\\s+", "") + "'";
      } else {
        continue;
      }
      tokens.appendReplacement(rewritten, Matcher.quoteReplacement(replacement));
    }
    if (rewritten.length() == 0) {
      return parser.apply(text);
    }
    tokens.appendTail(rewritten);
    return parser
        .apply(rewritten.toString())
        .accept(
            new SqlShuttle() {
              @Override
              public SqlNode visit(SqlCall call) {
                if (decimalMarker.equalsIgnoreCase(call.getOperator().getName())) {
                  SqlCharStringLiteral spelling = call.operand(1);
                  return SqlLiteral.createUnknown(
                      "DECIMAL", spelling.getValueAs(String.class), call.getParserPosition());
                }
                if (call instanceof SqlLambda) {
                  SqlLambda lambda = (SqlLambda) call;
                  // Calcite's generic shuttle recreates a modified lambda as a plain SqlCall.
                  SqlNode body = lambda.getExpression().accept(this);
                  return body == lambda.getExpression()
                      ? lambda
                      : new SqlLambda(lambda.getParserPosition(), lambda.getParameters(), body);
                }
                SqlCall visited = (SqlCall) super.visit(call);
                if (visited.getKind() == SqlKind.ITEM && visited.operand(1) instanceof SqlCall) {
                  SqlCall subscript = visited.operand(1);
                  if (zoneMarker.equalsIgnoreCase(subscript.getOperator().getName())) {
                    return AT_TIME_ZONE.createCall(
                        visited.getParserPosition(), visited.operand(0), subscript.operand(0));
                  }
                }
                return visited;
              }
            });
  }
}
