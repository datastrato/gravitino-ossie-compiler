/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.calcite.sql.SqlBinaryOperator;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLambda;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.util.SqlShuttle;

/** Maps Trino's postfix time-zone production into the Calcite expression tree. */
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
      String.join(TRIVIA, "\\bAT\\b", "TIME\\b", "ZONE\\b", "(" + STRING + "|" + INTERVAL + ")");
  private static final Pattern TOKEN =
      Pattern.compile(
          String.join("|", STRING, "\"(?:\"\"|[^\"])*\"", COMMENT, POSTFIX),
          Pattern.CASE_INSENSITIVE);
  private static final SqlBinaryOperator AT_TIME_ZONE =
      new SqlBinaryOperator("AT TIME ZONE", SqlKind.OTHER, 80, true, null, null, null);

  private TrinoExpressions() {}

  static SqlNode parse(CalciteExpressions parser, String text, String location) {
    if (text == null || !text.toUpperCase(Locale.ROOT).contains("ZONE")) {
      return parser.expression(text, location);
    }
    // A subscript has the same postfix binding here. Its synthetic operand distinguishes it
    // from genuine array subscripts, including nested ones. No model text is used as an operator.
    String marker = "__ossie_time_zone";
    String lower = text.toLowerCase(Locale.ROOT);
    while (lower.contains(marker)) {
      marker += "_";
    }
    Matcher tokens = TOKEN.matcher(text);
    StringBuffer rewritten = new StringBuffer();
    while (tokens.find()) {
      if (tokens.group(1) != null) {
        tokens.appendReplacement(
            rewritten, Matcher.quoteReplacement("[" + marker + "(" + tokens.group(1) + ")]"));
      }
    }
    if (rewritten.length() == 0) {
      return parser.expression(text, location);
    }
    tokens.appendTail(rewritten);
    final String zoneMarker = marker;
    return parser
        .expression(rewritten.toString(), location)
        .accept(
            new SqlShuttle() {
              @Override
              public SqlNode visit(SqlCall call) {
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
