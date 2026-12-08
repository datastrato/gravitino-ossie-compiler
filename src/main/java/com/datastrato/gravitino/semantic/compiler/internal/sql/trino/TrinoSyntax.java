/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.trino;

import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.google.common.collect.ImmutableSet;
import io.trino.grammar.sql.SqlBaseBaseVisitor;
import io.trino.grammar.sql.SqlBaseLexer;
import io.trino.grammar.sql.SqlBaseParser;
import java.math.BigInteger;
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
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStreamRewriter;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.antlr.v4.runtime.tree.ParseTree;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlCharStringLiteral;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlOrderBy;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlUserDefinedTypeNameSpec;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.parser.SqlParserPos;

/** Adapts native syntax that Calcite cannot parse, using the Java 8 Trino grammar. */
final class TrinoSyntax extends SqlBaseBaseVisitor<Void> {
  static final SqlSpecialOperator WITH_TIES = new SqlSpecialOperator("WITH TIES", SqlKind.OTHER);

  private static final Set<String> TYPE_CONSTRUCTORS =
      ImmutableSet.of(
          "BIGINT",
          "INT",
          "INTEGER",
          "TINYINT",
          "SMALLINT",
          "REAL",
          "DOUBLE",
          "DOUBLE PRECISION",
          "BOOLEAN",
          "VARCHAR",
          "CHAR",
          "VARBINARY");

  private static final Pattern NONSTANDARD_NUMBER =
      Pattern.compile("[0-9]_[0-9]|\\b0[xob]", Pattern.CASE_INSENSITIVE);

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
  static String normalizeNumbers(String sql, String pointMarker) {
    if (!NONSTANDARD_NUMBER.matcher(sql).find()) {
      return sql;
    }
    SqlBaseLexer lexer = new SqlBaseLexer(CharStreams.fromString(sql));
    StringBuilder result = new StringBuilder(sql.length());
    for (Token token = lexer.nextToken(); token.getType() != Token.EOF; token = lexer.nextToken()) {
      String value = token.getText();
      if (token.getType() == SqlBaseLexer.DECIMAL_VALUE && value.indexOf('_') >= 0) {
        value = pointMarker + "('" + value + "')";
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

  /** Only retry a rejected input when the native grammar recognizes its structure. */
  @Nullable
  static TrinoSyntax adapt(String sql, String prefix, String errorCode, String location) {
    CommonTokenStream tokens = new CommonTokenStream(new SqlBaseLexer(CharStreams.fromString(sql)));
    SqlBaseParser parser = new SqlBaseParser(tokens);
    parser.removeErrorListeners();
    parser.setErrorHandler(new BailErrorStrategy());
    ParseTree tree;
    try {
      tree =
          "E_INVALID_MODEL".equals(errorCode)
              ? parser.singleStatement()
              : parser.standaloneExpression();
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
  public Void visitUnquotedIdentifier(SqlBaseParser.UnquotedIdentifierContext ctx) {
    int type = ctx.start.getType();
    if (type == SqlBaseLexer.COUNT || type == SqlBaseLexer.FILTER) {
      // COUNT as a function must retain its aggregate operator, including COUNT(*).
      if (type == SqlBaseLexer.COUNT
          && ctx.getParent() instanceof SqlBaseParser.QualifiedNameContext) {
        SqlBaseParser.QualifiedNameContext name =
            (SqlBaseParser.QualifiedNameContext) ctx.getParent();
        if (name.getParent() instanceof SqlBaseParser.FunctionCallContext
            && name.stop == ctx.stop) {
          return null;
        }
      }
      edits.replace(ctx.start, "\"" + ctx.getText() + "\"");
    }
    return null;
  }

  @Override
  public Void visitTypeConstructor(SqlBaseParser.TypeConstructorContext ctx) {
    // The native grammar has already separated the type name from its string literal.
    String type = ctx.identifier() == null ? "DOUBLE PRECISION" : ctx.identifier().getText();
    if (!TYPE_CONSTRUCTORS.contains(type.toUpperCase(Locale.ROOT))) {
      return null;
    }
    String marker = prefix + "literal" + literalTypes.size();
    literalTypes.put(marker, type);
    edits.replace(ctx.start, tokens.get(ctx.string().start.getTokenIndex() - 1), marker + "(");
    edits.insertAfter(ctx.stop, ")");
    return null;
  }

  @Override
  public Void visitCast(SqlBaseParser.CastContext ctx) {
    visit(ctx.expression());
    SqlBaseParser.TypeContext type = ctx.type();
    // All collection and row field types have been parsed as types, including anonymous fields.
    int kind = type.start.getType();
    if (kind == SqlBaseLexer.ROW
        || kind == SqlBaseLexer.ARRAY
        || "MAP".equalsIgnoreCase(type.start.getText())
        || type instanceof SqlBaseParser.ArrayTypeContext) {
      validateCollections(type);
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

  private void validateCollections(ParseTree node) {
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
      validateCollections(node.getChild(i));
    }
  }

  @Override
  public Void visitQueryNoWith(SqlBaseParser.QueryNoWithContext ctx) {
    if (ctx.FETCH() != null && ctx.fetchFirst == null) {
      edits.insertAfter((ctx.FIRST() == null ? ctx.NEXT() : ctx.FIRST()).getSymbol(), " 1");
    }
    if (ctx.TIES() != null) {
      // Attach the flag to this query's ORDER BY, so nested FETCH clauses stay independent.
      String marker = prefix + (ctx.fetchFirst == null ? "ties_default" : "ties");
      List<SqlBaseParser.SortItemContext> order = ctx.sortItem();
      if (order.isEmpty()) {
        edits.insertAfter(ctx.queryTerm().stop, " ORDER BY " + marker + "()");
      } else {
        edits.insertAfter(order.get(order.size() - 1).stop, ", " + marker + "()");
      }
      edits.replace(ctx.WITH().getSymbol(), ctx.TIES().getSymbol(), "ONLY");
    }
    return super.visitQueryNoWith(ctx);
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
    String type = literalTypes.get(call.getOperator().getName());
    if (type != null) {
      SqlCharStringLiteral literal = call.operand(0);
      return SqlLiteral.createUnknown(
          type, literal.getValueAs(String.class), call.getParserPosition());
    }
    if (call instanceof SqlOrderBy) {
      SqlOrderBy order = (SqlOrderBy) call;
      List<SqlNode> keys = order.orderList.getList();
      if (!keys.isEmpty()) {
        SqlNode last = keys.get(keys.size() - 1);
        if (last instanceof SqlCall) {
          String marker = ((SqlCall) last).getOperator().getName();
          boolean implicitCount = (prefix + "ties_default").equals(marker);
          if (implicitCount || (prefix + "ties").equals(marker)) {
            SqlParserPos pos = order.getParserPosition();
            SqlCall fetch =
                implicitCount ? WITH_TIES.createCall(pos) : WITH_TIES.createCall(pos, order.fetch);
            SqlNodeList orderList =
                keys.size() == 1
                    ? SqlNodeList.EMPTY
                    : new SqlNodeList(keys.subList(0, keys.size() - 1), pos);
            return new SqlOrderBy(pos, order.query, orderList, order.offset, fetch);
          }
        }
      }
    }
    return call;
  }
}
