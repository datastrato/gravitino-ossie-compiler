/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.google.common.base.CharMatcher;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.apache.calcite.sql.SqlBinaryOperator;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlCharStringLiteral;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLambda;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlNumericLiteral;
import org.apache.calcite.sql.SqlUtil;
import org.apache.calcite.sql.fun.SqlCase;
import org.apache.calcite.sql.fun.SqlLibraryOperators;
import org.apache.calcite.sql.parser.SqlParserUtil;
import org.apache.calcite.sql.util.SqlShuttle;

/**
 * Preserves Trino literals and postfix time zones when parsing expressions and queries in Calcite.
 */
final class TrinoExpressions {
  private static final String STRING = "'(?:[^']++|'')*+'";
  // Possessive repetition keeps long literals from recursing once per character.
  private static final String DOUBLE_QUOTED = "\"(?:[^\"]++|\"\")*+\"";
  private static final String COMMENT = "--[^\\r\\n]*|/\\*[\\s\\S]*?\\*/";
  private static final String QUOTED_OR_COMMENT = String.join("|", STRING, DOUBLE_QUOTED, COMMENT);
  private static final String TRIVIA = "(?:\\s++|" + COMMENT + ")*+";
  private static final Pattern UNICODE_STRINGS =
      Pattern.compile(
          "\\bU&(?<body>"
              + STRING
              + ")(?:"
              + TRIVIA
              + "UESCAPE\\b"
              + TRIVIA
              + "(?<escape>"
              + STRING
              + "))?|"
              + STRING
              + "|"
              + DOUBLE_QUOTED
              + "|"
              + COMMENT,
          Pattern.CASE_INSENSITIVE);
  private static final CharMatcher HEX =
      CharMatcher.inRange('0', '9')
          .or(CharMatcher.inRange('a', 'f'))
          .or(CharMatcher.inRange('A', 'F'));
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
  private static final String TRAILING_POINT = "\\b(?<point>[0-9]++\\.)(?![\\w.])";
  private static final String JSON = "\\bJSON\\b" + TRIVIA + "(?<json>" + STRING + ")";
  // Only a bare DATE_DIFF uses Calcite's special time-unit grammar. A name after a dot
  // is already parsed as an ordinary qualified function and must keep its catalog and schema.
  private static final String DATE_DIFF =
      "(?:\\." + TRIVIA + "DATE_DIFF|\\b(?<datediff>DATE_DIFF))\\b(?=" + TRIVIA + "\\()";
  private static final String BINARY = "\\bX'(?<hex>[a-f0-9\\s]*)'";
  // Calcite reserves these names but accepts them as quoted custom EXTRACT fields.
  private static final String ZONE_FIELD =
      String.join(TRIVIA, "\\bEXTRACT\\b", "\\(", "(?<field>TIMEZONE_(?:HOUR|MINUTE))\\b");
  private static final Pattern TOKEN =
      Pattern.compile(
          String.join(
              "|",
              QUOTED_OR_COMMENT,
              POSTFIX,
              DECIMAL,
              TRAILING_POINT,
              JSON,
              DATE_DIFF,
              BINARY,
              ZONE_FIELD),
          Pattern.CASE_INSENSITIVE);
  private static final SqlBinaryOperator AT_TIME_ZONE =
      new SqlBinaryOperator("AT TIME ZONE", SqlKind.OTHER, 80, true, null, null, null);

  private TrinoExpressions() {}

  static SqlNode parse(
      String text, Function<String, SqlNode> parser, String errorCode, String location) {
    if (text == null) {
      return parser.apply(null);
    }
    String lower = text.toLowerCase(Locale.ROOT);
    if (lower.contains("u&'")) {
      // Normalize before rewriting postfix operators so a Unicode zone is an ordinary string too.
      text =
          normalizeUnicode(
              text,
              () ->
                  new DialectException(errorCode, "Invalid Unicode string escape", location, null));
      lower = text.toLowerCase(Locale.ROOT);
    }
    String prefix = "__ossie_";
    while (lower.contains(prefix)) {
      prefix += "_";
    }
    text = TrinoSyntax.normalizeNumbers(text, prefix + "number");
    if ("E_INVALID_MODEL".equals(errorCode)) {
      // Recognize query clauses before Calcite can accept them with another meaning,
      // such as GROUP BY AUTO interpreted as a reference to a column named "auto".
      TrinoSyntax syntax = TrinoSyntax.adapt(text, prefix, errorCode, location);
      return parseCalcite(syntax == null ? text : syntax.sql(), parser, prefix, syntax);
    }
    try {
      return parseCalcite(text, parser, prefix, null);
    } catch (DialectException failure) {
      TrinoSyntax syntax = TrinoSyntax.adapt(text, prefix, errorCode, location);
      if (syntax == null) {
        throw failure;
      }
      return parseCalcite(syntax.sql(), parser, prefix, syntax);
    }
  }

  private static SqlNode parseCalcite(
      String text, Function<String, SqlNode> parser, String prefix, @Nullable TrinoSyntax syntax) {
    String lower = text.toLowerCase(Locale.ROOT);
    String zoneMarker = prefix + "time_zone";
    String decimalMarker = prefix + "decimal";
    String numberMarker = prefix + "number";
    String jsonMarker = prefix + "json";
    String dateDiffMarker = prefix + "date_diff";
    int prefixLength = prefix.length();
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
      } else if (tokens.group("point") != null) {
        replacement = numberMarker + "('" + tokens.group() + "')";
      } else if (tokens.group("json") != null) {
        replacement = jsonMarker + "(" + tokens.group("json") + ")";
      } else if (tokens.group("datediff") != null) {
        replacement = prefix + tokens.group("datediff");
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
    SqlNode parsed =
        parser.apply(rewritten.length() == 0 ? text : tokens.appendTail(rewritten).toString());
    if (rewritten.length() == 0
        && syntax == null
        && !lower.contains("case")
        && !lower.contains(numberMarker)) {
      return parsed;
    }
    return parsed.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlIdentifier name) {
            // An alias or CTE followed by its column list has the same token prefix as a call.
            if (name.isSimple() && dateDiffMarker.equalsIgnoreCase(name.getSimple())) {
              return name.setName(0, name.getSimple().substring(prefixLength));
            }
            return name;
          }

          @Override
          public SqlNode visit(SqlDataTypeSpec type) {
            return syntax == null ? type : syntax.restoreType(type);
          }

          @Override
          public SqlNode visit(SqlCall call) {
            if (call instanceof SqlCase) {
              call = restoreCase((SqlCase) call);
            }
            if (numberMarker.equalsIgnoreCase(call.getOperator().getName())) {
              // Trino uses the token to distinguish integer, decimal and double, retain
              // negative zero, and round a double from all of its significant digits.
              SqlCharStringLiteral text = call.operand(0);
              String spelling = text.getValueAs(String.class);
              BigDecimal number = new BigDecimal(spelling.replace("_", ""));
              boolean exact = spelling.indexOf('e') < 0 && spelling.indexOf('E') < 0;
              return new SqlNumericLiteral(
                  number, number.precision(), number.scale(), exact, call.getParserPosition()) {
                @Override
                public String toValue() {
                  return spelling;
                }
              };
            }
            if (decimalMarker.equalsIgnoreCase(call.getOperator().getName())) {
              SqlCharStringLiteral spelling = call.operand(1);
              return SqlLiteral.createUnknown(
                  "DECIMAL", spelling.getValueAs(String.class), call.getParserPosition());
            }
            if (jsonMarker.equalsIgnoreCase(call.getOperator().getName())) {
              SqlCharStringLiteral value = call.operand(0);
              return SqlLiteral.createUnknown(
                  "JSON", value.getValueAs(String.class), call.getParserPosition());
            }
            if (dateDiffMarker.equalsIgnoreCase(call.getOperator().getName())) {
              SqlNode[] operands =
                  call.getOperandList().stream()
                      .map(operand -> operand.accept(this))
                      .toArray(SqlNode[]::new);
              return SqlLibraryOperators.DATE_DIFF.createCall(call.getParserPosition(), operands);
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
            return syntax == null ? visited : syntax.restoreCall(visited);
          }
        });
  }

  private static SqlCase restoreCase(SqlCase expression) {
    SqlNodeList conditions = expression.getWhenOperands();
    SqlNode first = conditions.get(0);
    SqlNode selector = null;
    // SqlCase.createSwitched marks each synthetic equality with the position of the whole CASE.
    // A comparison written in a searched WHEN has its own position.
    if (first.getKind() == SqlKind.EQUALS
        && first.getParserPosition().equals(expression.getParserPosition())) {
      selector = ((SqlCall) first).operand(0);
      SqlNodeList values = new SqlNodeList(conditions.getParserPosition());
      for (SqlNode condition : conditions) {
        if (condition.getKind() != SqlKind.EQUALS) {
          return expression;
        }
        values.add(((SqlCall) condition).operand(1));
      }
      conditions = values;
    }
    SqlNode fallback = expression.getElseOperand();
    if (fallback != null
        && SqlUtil.isNullLiteral(fallback, false)
        && fallback.getParserPosition().equals(expression.getParserPosition())) {
      fallback = null;
    }
    return new SqlCase(
        expression.getParserPosition(),
        selector,
        conditions,
        expression.getThenOperands(),
        fallback);
  }

  private static String normalizeUnicode(String text, Supplier<DialectException> invalid) {
    Matcher tokens = UNICODE_STRINGS.matcher(text);
    StringBuffer normalized = new StringBuffer();
    while (tokens.find()) {
      if (tokens.group("body") != null) {
        String escape =
            tokens.group("escape") == null
                ? "\\"
                : SqlParserUtil.parseString(tokens.group("escape"));
        if (escape.length() != 1
            || escape.charAt(0) <= ' '
            || escape.charAt(0) >= 127
            || HEX.matches(escape.charAt(0))
            || "'\"+".indexOf(escape.charAt(0)) >= 0) {
          throw invalid.get();
        }
        String value =
            decodeUnicode(
                SqlParserUtil.parseString(tokens.group("body")), escape.charAt(0), invalid);
        tokens.appendReplacement(
            normalized, Matcher.quoteReplacement("'" + value.replace("'", "''") + "'"));
      }
    }
    return tokens.appendTail(normalized).toString();
  }

  private static String decodeUnicode(
      String body, char escape, Supplier<DialectException> invalid) {
    StringBuilder value = new StringBuilder();
    for (int i = 0; i < body.length(); ) {
      char c = body.charAt(i++);
      if (c != escape) {
        value.append(c);
      } else if (i < body.length() && body.charAt(i) == escape) {
        value.append(escape);
        i++;
      } else {
        boolean longEscape = i < body.length() && body.charAt(i) == '+';
        int start = longEscape ? i + 1 : i;
        i = start + (longEscape ? 6 : 4);
        if (i > body.length() || !HEX.matchesAllOf(body.substring(start, i))) {
          throw invalid.get();
        }
        int codePoint = Integer.parseInt(body.substring(start, i), 16);
        if (!Character.isValidCodePoint(codePoint)
            || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)) {
          throw invalid.get();
        }
        value.appendCodePoint(codePoint);
      }
    }
    return value.toString();
  }
}
