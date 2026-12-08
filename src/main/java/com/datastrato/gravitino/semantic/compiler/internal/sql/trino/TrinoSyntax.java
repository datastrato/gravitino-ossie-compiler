/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.grammar.SqlBaseBaseVisitor;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.grammar.SqlBaseLexer;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.grammar.SqlBaseParser;
import com.google.common.collect.ImmutableSet;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.antlr.v4.runtime.BailErrorStrategy;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStreamRewriter;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.antlr.v4.runtime.tree.ParseTree;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlCharStringLiteral;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlUserDefinedTypeNameSpec;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.fun.SqlTrimFunction;
import org.apache.calcite.sql.parser.SqlAbstractParserImpl;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.SqlParserPos;

/** Adapts Trino 478 syntax that Calcite rejects or interprets differently. */
final class TrinoSyntax extends SqlBaseBaseVisitor<Void> {
  // Fixed grammar fragments alternate with value expressions. Binding can rewrite every
  // column in the latter without treating a JSON path variable or a type as a column.
  private static final SqlSpecialOperator JSON_CALL =
      new SqlSpecialOperator("SQL/JSON", SqlKind.OTHER_FUNCTION, 100) {
        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
          for (int i = 0; i < call.operandCount(); i++) {
            if (i % 2 == 0) {
              SqlCharStringLiteral syntax = call.operand(i);
              writer.literal(syntax.getValueAs(String.class));
            } else {
              call.operand(i).unparse(writer, 0, 0);
            }
          }
        }
      };

  // Keep Calcite's existing validation for the standard literal forms we already support.
  private static final Set<String> STANDARD_LITERALS =
      ImmutableSet.of("DECIMAL", "DATE", "TIME", "TIMESTAMP", "JSON");

  private static final Pattern NATIVE_NUMBER =
      Pattern.compile("[0-9]_[0-9]|\\b0[xob]|[0-9.]e[+-]?[0-9]", Pattern.CASE_INSENSITIVE);

  private final SqlAbstractParserImpl.Metadata keywords = SqlParser.create("").getMetadata();
  private final CommonTokenStream tokens;
  private final TokenStreamRewriter edits;
  private final String prefix;
  private final String errorCode;
  private final String location;
  private final Map<String, String> castTypes = new HashMap<>();
  private final Map<String, String> literalTypes = new HashMap<>();

  private TrinoSyntax(CommonTokenStream tokens, String prefix, String errorCode, String location) {
    this.tokens = tokens;
    this.edits = new TokenStreamRewriter(tokens);
    this.prefix = prefix;
    this.errorCode = errorCode;
    this.location = location;
  }

  // Calcite can accept the beginning of a Trino integer as a value and the rest as a SELECT alias.
  // Normalize before attempting either parser, including row counts and decimal fractions.
  static String normalizeNumbers(String sql, String numberMarker) {
    if (!NATIVE_NUMBER.matcher(sql).find()) {
      return sql;
    }
    SqlBaseLexer lexer = new SqlBaseLexer(CharStreams.fromString(sql));
    StringBuilder result = new StringBuilder(sql.length());
    for (Token token = lexer.nextToken(); token.getType() != Token.EOF; token = lexer.nextToken()) {
      String value = token.getText();
      if (token.getType() == SqlBaseLexer.DOUBLE_VALUE
          || (token.getType() == SqlBaseLexer.DECIMAL_VALUE && value.indexOf('_') >= 0)) {
        value = numberMarker + "('" + value + "')";
      } else if (token.getType() == SqlBaseLexer.INTEGER_VALUE) {
        value = decimalInteger(value.replace("_", ""));
      }
      result.append(value);
    }
    return result.toString();
  }

  private static String decimalInteger(String value) {
    if (value.length() < 3 || value.charAt(0) != '0') {
      return value;
    }
    int radix;
    switch (Character.toLowerCase(value.charAt(1))) {
      case 'x':
        radix = 16;
        break;
      case 'b':
        radix = 2;
        break;
      case 'o':
        radix = 8;
        break;
      default:
        return value;
    }
    return new BigInteger(value.substring(2), radix).toString();
  }

  static SqlBaseParser parser(CommonTokenStream tokens) {
    SqlBaseParser parser = new SqlBaseParser(tokens);
    parser.removeErrorListeners();
    parser.setErrorHandler(new BailErrorStrategy());
    return parser;
  }

  /** Only adapt an expression that the native grammar recognizes. */
  @Nullable
  static TrinoSyntax adapt(String sql, String prefix, String errorCode, String location) {
    CommonTokenStream tokens = new CommonTokenStream(new SqlBaseLexer(CharStreams.fromString(sql)));
    SqlBaseParser parser = parser(tokens);
    ParseTree tree;
    try {
      tree = parser.standaloneExpression();
    } catch (ParseCancellationException e) {
      return null;
    }
    TrinoSyntax syntax = new TrinoSyntax(tokens, prefix, errorCode, location);
    syntax.visit(tree);
    return syntax.edits.getText().equals(sql) ? null : syntax;
  }

  String sql() {
    return edits.getText();
  }

  @Override
  public Void visitJsonValue(SqlBaseParser.JsonValueContext ctx) {
    return jsonCall(ctx);
  }

  @Override
  public Void visitJsonQuery(SqlBaseParser.JsonQueryContext ctx) {
    return jsonCall(ctx);
  }

  @Override
  public Void visitJsonExists(SqlBaseParser.JsonExistsContext ctx) {
    return jsonCall(ctx);
  }

  @Override
  public Void visitJsonArray(SqlBaseParser.JsonArrayContext ctx) {
    return jsonCall(ctx);
  }

  @Override
  public Void visitJsonObject(SqlBaseParser.JsonObjectContext ctx) {
    return jsonCall(ctx);
  }

  private Void jsonCall(ParserRuleContext ctx) {
    List<SqlBaseParser.ExpressionContext> args = new ArrayList<>();
    new SqlBaseBaseVisitor<Void>() {
      @Override
      public Void visitExpression(SqlBaseParser.ExpressionContext arg) {
        args.add(arg);
        return null;
      }
    }.visitChildren(ctx);
    int start = ctx.start.getTokenIndex();
    String separator = prefix + "json_call(";
    for (SqlBaseParser.ExpressionContext arg : args) {
      int end = arg.start.getTokenIndex() - 1;
      edits.replace(start, end, separator + quotedFragment(start, end) + ", ");
      visit(arg);
      start = arg.stop.getTokenIndex() + 1;
      separator = ", ";
    }
    int end = ctx.stop.getTokenIndex();
    edits.replace(start, end, separator + quotedFragment(start, end) + ")");
    return null;
  }

  private String quotedFragment(int start, int end) {
    return "'" + tokens.getText(Interval.of(start, end)).replace("'", "''") + "'";
  }

  @Override
  public Void visitArrayConstructor(SqlBaseParser.ArrayConstructorContext ctx) {
    if (ctx.ARRAY() == null) {
      edits.insertBefore(ctx.start, "ARRAY");
    }
    return super.visitArrayConstructor(ctx);
  }

  @Override
  public Void visitUnquotedIdentifier(SqlBaseParser.UnquotedIdentifierContext ctx) {
    String identifier = ctx.getText();
    String keyword = identifier.toUpperCase(Locale.ROOT);
    if (!keywords.isReservedWord(keyword)
        || ctx.getParent() instanceof SqlBaseParser.ExtractContext) {
      return null;
    }
    if (ctx.getParent() instanceof SqlBaseParser.QualifiedNameContext) {
      SqlBaseParser.QualifiedNameContext name =
          (SqlBaseParser.QualifiedNameContext) ctx.getParent();
      if (name.getParent() instanceof SqlBaseParser.FunctionCallContext
          && name.start == name.stop
          && keywords.isReservedFunctionName(keyword)) {
        // COUNT(*) and SUM(DISTINCT v) need their Calcite operators. Other reserved
        // words, such as DAY and FILTER, are ordinary function names in this position.
        return null;
      }
    }
    edits.replace(ctx.start, "\"" + identifier + "\"");
    return null;
  }

  @Override
  public Void visitTypeConstructor(SqlBaseParser.TypeConstructorContext ctx) {
    // The native grammar has already separated the type name from its string literal.
    String type = ctx.identifier() == null ? "DOUBLE PRECISION" : ctx.identifier().getText();
    if (STANDARD_LITERALS.contains(type.toUpperCase(Locale.ROOT))) {
      return null;
    }
    String marker = prefix + "literal" + literalTypes.size();
    literalTypes.put(marker, type);
    edits.replace(ctx.start, ctx.stop, marker + "(" + ctx.string().getText() + ")");
    return null;
  }

  @Override
  public Void visitTrim(SqlBaseParser.TrimContext ctx) {
    if (ctx.FROM() == null && ctx.trimChar != null) {
      edits.replace(ctx.start, prefix + "trim");
    }
    return super.visitTrim(ctx);
  }

  @Override
  public Void visitNormalize(SqlBaseParser.NormalizeContext ctx) {
    // Trino lowers this special form to normalize(value, 'form'), defaulting to NFC.
    edits.replace(ctx.start, "\"normalize\"");
    if (ctx.normalForm() == null) {
      edits.replace(ctx.stop, ", 'NFC')");
    } else {
      edits.replace(ctx.normalForm().start, "'" + ctx.normalForm().getText() + "'");
    }
    return super.visitNormalize(ctx);
  }

  @Override
  public Void visitCast(SqlBaseParser.CastContext ctx) {
    visit(ctx.expression());
    SqlBaseParser.TypeContext type = ctx.type();
    // All collection and row field types have been parsed as types, including anonymous fields.
    String name = type.start.getText();
    if (type instanceof SqlBaseParser.RowTypeContext
        || "ARRAY".equalsIgnoreCase(name)
        || "MAP".equalsIgnoreCase(name)
        || type instanceof SqlBaseParser.ArrayTypeContext) {
      validateCollections(type, errorCode, location);
      String marker = prefix + "type" + castTypes.size();
      StringBuilder spelling = new StringBuilder();
      for (int i = type.start.getTokenIndex(); i <= type.stop.getTokenIndex(); i++) {
        Token token = tokens.get(i);
        if (token.getChannel() == Token.DEFAULT_CHANNEL) {
          if (spelling.length() > 0) {
            spelling.append(' ');
          }
          spelling.append(token.getText());
        }
      }
      castTypes.put(marker, spelling.toString());
      edits.replace(type.start, type.stop, marker);
    }
    return null;
  }

  static void validateCollections(ParseTree node, String errorCode, String location) {
    if (node instanceof SqlBaseParser.GenericTypeContext) {
      SqlBaseParser.GenericTypeContext type = (SqlBaseParser.GenericTypeContext) node;
      String name = type.identifier().getText();
      int count = type.typeParameter().size();
      if (("ARRAY".equalsIgnoreCase(name) && count != 1)
          || ("MAP".equalsIgnoreCase(name) && count != 2)) {
        throw new DialectException(
            errorCode, "Invalid number of type arguments for " + name, location, null);
      }
    }
    for (int i = 0; i < node.getChildCount(); i++) {
      validateCollections(node.getChild(i), errorCode, location);
    }
  }

  SqlDataTypeSpec restoreType(SqlDataTypeSpec dataType) {
    String type =
        dataType.getTypeName().isSimple()
            ? castTypes.get(dataType.getTypeName().getSimple())
            : null;
    if (type == null) {
      return dataType;
    }
    SqlParserPos pos = dataType.getParserPosition();
    return new SqlDataTypeSpec(
        new SqlUserDefinedTypeNameSpec(type, pos) {
          @Override
          public void unparse(SqlWriter writer, int leftPrec, int rightPrec) {
            writer.print(type);
          }
        },
        pos);
  }

  SqlNode restoreCall(SqlCall call) {
    String name = call.getOperator().getName();
    SqlParserPos pos = call.getParserPosition();
    if ((prefix + "json_call").equals(name)) {
      return JSON_CALL.createCall(pos, call.getOperandList());
    }
    if ((prefix + "trim").equals(name)) {
      return SqlStdOperatorTable.TRIM.createCall(
          pos,
          SqlLiteral.createSymbol(SqlTrimFunction.Flag.BOTH, pos),
          call.operand(1),
          call.operand(0));
    }
    String type = literalTypes.get(name);
    if (type != null) {
      SqlCharStringLiteral literal = call.operand(0);
      return SqlLiteral.createUnknown(
          type, literal.getValueAs(String.class), call.getParserPosition());
    }
    return call;
  }
}
