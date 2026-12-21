/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;

import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks.grammar.StarRocksBaseVisitor;
import com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks.grammar.StarRocksLexer;
import com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks.grammar.StarRocksParser;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;
import javax.annotation.Nullable;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStreamRewriter;
import org.antlr.v4.runtime.misc.Interval;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.RuleNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlCharStringLiteral;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLambda;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlCase;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;

/** Official 4.1.4 grammar front end, preserving native syntax around bindable operands. */
final class StarRocksNative extends StarRocksBaseVisitor<SqlNode> {
  private static final SqlSpecialOperator NATIVE =
      new SqlSpecialOperator("STARROCKS", SqlKind.OTHER, 100) {
        @Override
        public void unparse(SqlWriter writer, SqlCall call, int left, int right) {
          fragments(writer, call);
        }
      };

  private static final class Function extends SqlUnresolvedFunction {
    private final boolean aggregate;
    private final boolean ordered;
    private final boolean distinct;

    Function(SqlIdentifier name, boolean aggregate) {
      this(name, aggregate, false, false);
    }

    Function(SqlIdentifier name, boolean aggregate, boolean ordered, boolean distinct) {
      super(name, null, null, null, null, SqlFunctionCategory.USER_DEFINED_FUNCTION);
      this.aggregate = aggregate;
      this.ordered = ordered;
      this.distinct = distinct;
    }

    @Override
    public boolean isAggregator() {
      return aggregate;
    }

    @Override
    public void unparse(SqlWriter writer, SqlCall call, int left, int right) {
      fragments(writer, call);
    }
  }

  private static void fragments(SqlWriter writer, SqlCall call) {
    for (int i = 0; i < call.operandCount(); i++) {
      if (i % 2 == 0) {
        SqlCharStringLiteral syntax = call.operand(i);
        writer.literal(syntax.getValueAs(String.class));
      } else {
        // Native operators preserve their own grouping; Calcite operands honor precedence.
        call.operand(i).unparse(writer, 100, 100);
      }
    }
  }

  private final String location;

  private StarRocksNative(String location) {
    this.location = location;
  }

  static SqlNode firstArgument(SqlCall aggregate) {
    return aggregate.operand(aggregate.getOperator() instanceof Function ? 1 : 0);
  }

  static boolean isDistinct(SqlCall aggregate) {
    return aggregate.getOperator() instanceof Function
        ? ((Function) aggregate.getOperator()).distinct
        : aggregate.getFunctionQuantifier() != null
            && aggregate
                    .getFunctionQuantifier()
                    .symbolValue(org.apache.calcite.sql.SqlSelectKeyword.class)
                == org.apache.calcite.sql.SqlSelectKeyword.DISTINCT;
  }

  static boolean isOrdered(SqlCall aggregate) {
    return aggregate.getOperator() instanceof Function
        && ((Function) aggregate.getOperator()).ordered;
  }

  static SqlNode packArrayAggregate(SqlCall aggregate, SqlNode argument) {
    SqlNode[] operands = aggregate.getOperandList().toArray(new SqlNode[0]);
    if (aggregate.getOperator() instanceof Function) {
      operands[0] = SqlLiteral.createCharString("ARRAY_AGG(", POS);
      operands[1] = argument;
      return new Function(new SqlIdentifier("ARRAY_AGG", POS), true, isOrdered(aggregate), false)
          .createCall(null, POS, operands);
    }
    operands[0] = argument;
    // Pack rows with ARRAY_AGG even for the named ARRAY_AGG_DISTINCT spelling. StarRocks
    // cannot aggregate DISTINCT structs; deduplicate the extracted scalar values afterward.
    return new SqlUnresolvedFunction(
            new SqlIdentifier("ARRAY_AGG", POS), null, null, null, null, SqlFunctionCategory.SYSTEM)
        .createCall(null, POS, operands);
  }

  static String bindReferences(String sql, String location, UnaryOperator<String> references) {
    CommonTokenStream tokens = tokens(sql, location);
    String prefix = "__starrocks_literal_";
    while (sql.toLowerCase(Locale.ROOT).contains(prefix)) {
      prefix += "_";
    }
    TokenStreamRewriter edits = new TokenStreamRewriter(tokens);
    List<String> originals = new ArrayList<>();
    for (Token token : tokens.getTokens()) {
      int kind = token.getType();
      if (kind == StarRocksLexer.SINGLE_QUOTED_TEXT
          || kind == StarRocksLexer.DOUBLE_QUOTED_TEXT
          || kind == StarRocksLexer.BINARY_SINGLE_QUOTED_TEXT
          || kind == StarRocksLexer.BINARY_DOUBLE_QUOTED_TEXT) {
        edits.replace(token, "'" + prefix + originals.size() + "'");
        originals.add(token.getText());
      }
    }
    String bound = references.apply(edits.getText());
    for (int i = 0; i < originals.size(); i++) {
      bound = bound.replace("'" + prefix + i + "'", originals.get(i));
    }
    return bound;
  }

  static ParserRuleContext expression(String text, String location) {
    StarRocksParser parser = parser(text, location);
    ParserRuleContext result = parser.expressionSingleton().expression();
    requireEnd(parser, location);
    return result;
  }

  static boolean requiresNativeOperators(ParserRuleContext expression) {
    return hasNativeOperator(expression);
  }

  private static boolean hasNativeOperator(ParseTree tree) {
    // Calcite can reinterpret a JSON arrow as a lambda and normalize StarRocks units or
    // CONVERT type names before binding. Keep their original syntax and bind the value operands.
    if (tree instanceof StarRocksParser.ArrowExpressionContext
        || tree instanceof StarRocksParser.ExtractContext
        || tree instanceof StarRocksParser.ConvertContext
        || (tree instanceof StarRocksParser.UnitIdentifierContext
            && ((StarRocksParser.UnitIdentifierContext) tree).MILLISECOND() != null)) {
      return true;
    }
    if (tree instanceof StarRocksParser.CastContext) {
      StarRocksParser.TypeContext type = ((StarRocksParser.CastContext) tree).type();
      StarRocksParser.BaseTypeContext base = type.baseType();
      if (type.mapType() != null
          || type.arrayType() != null
          || type.structType() != null
          || (base != null && (base.SIGNED() != null || base.TEXT() != null))) {
        return true;
      }
    }
    if (tree instanceof StarRocksParser.AggregationFunctionCallContext) {
      StarRocksParser.AggregationFunctionCallContext call =
          (StarRocksParser.AggregationFunctionCallContext) tree;
      StarRocksParser.AggregationFunctionContext aggregate = call.aggregationFunction();
      String name = aggregate.getStart().getText();
      if (call.filter() != null
          && !aggregate.sortItem().isEmpty()
          && (name.equalsIgnoreCase("ARRAY_AGG") || name.equalsIgnoreCase("ARRAY_AGG_DISTINCT"))) {
        return true;
      }
    }
    if (tree instanceof org.antlr.v4.runtime.tree.TerminalNode) {
      int kind = ((org.antlr.v4.runtime.tree.TerminalNode) tree).getSymbol().getType();
      return kind == StarRocksLexer.LOGICAL_OR || kind == StarRocksLexer.INT_DIV;
    }
    for (int i = 0; i < tree.getChildCount(); i++) {
      if (hasNativeOperator(tree.getChild(i))) {
        return true;
      }
    }
    return false;
  }

  static SqlNode convert(ParserRuleContext expression, String location) {
    return new StarRocksNative(location).visit(expression);
  }

  static SqlNode query(String text) {
    StarRocksParser parser = parser(text, "source");
    StarRocksParser.QueryStatementContext query = parser.queryStatement();
    if (parser.getCurrentToken().getType() == StarRocksLexer.SEMICOLON) {
      parser.getInputStream().consume();
    }
    requireEnd(parser, "source");
    // A source is read-only: INTO OUTFILE and EXPLAIN are not relations.
    if (query.explainDesc() != null || query.outfile() != null) {
      throw new DialectException(
          "E_INVALID_MODEL", "Expected a read-only dataset query", "source", null);
    }
    return NATIVE.createCall(POS, SqlLiteral.createCharString("(" + text(query) + ")", POS));
  }

  private static void requireEnd(StarRocksParser parser, String location) {
    if (parser.getCurrentToken().getType() != Token.EOF) {
      throw new DialectException(
          "E_INVALID_EXPRESSION",
          "Unexpected trailing SQL token: " + parser.getCurrentToken().getText(),
          location,
          null);
    }
  }

  private static StarRocksParser parser(String text, String location) {
    StarRocksParser parser = new StarRocksParser(tokens(text, location));
    parser.removeErrorListeners();
    parser.addErrorListener(errors(location));
    return parser;
  }

  private static CommonTokenStream tokens(String text, String location) {
    if (text == null || text.trim().isEmpty()) {
      throw new DialectException(
          "E_INVALID_EXPRESSION", "Expression must not be empty", location, null);
    }
    CharStream original = CharStreams.fromString(text);
    CharStream insensitive =
        new CharStream() {
          public String getText(Interval interval) {
            return original.getText(interval);
          }

          public void consume() {
            original.consume();
          }

          public int LA(int i) {
            int c = original.LA(i);
            return c <= 0 ? c : Character.toUpperCase(c);
          }

          public int mark() {
            return original.mark();
          }

          public void release(int marker) {
            original.release(marker);
          }

          public int index() {
            return original.index();
          }

          public void seek(int index) {
            original.seek(index);
          }

          public int size() {
            return original.size();
          }

          public String getSourceName() {
            return original.getSourceName();
          }
        };
    StarRocksLexer lexer = new StarRocksLexer(insensitive);
    lexer.removeErrorListeners();
    lexer.addErrorListener(errors(location));
    CommonTokenStream tokens = new CommonTokenStream(lexer);
    tokens.fill();
    for (Token token : tokens.getTokens()) {
      if (token.getType() == StarRocksLexer.PARAMETER) {
        throw new DialectException(
            "E_INVALID_QUERY", "Supply literal values instead of query parameters", location, null);
      }
    }
    tokens.seek(0);
    return tokens;
  }

  private static BaseErrorListener errors(String location) {
    return new BaseErrorListener() {
      @Override
      public void syntaxError(
          Recognizer<?, ?> recognizer,
          Object token,
          int line,
          int column,
          String message,
          RecognitionException cause) {
        throw new DialectException(
            "E_INVALID_EXPRESSION",
            "StarRocks 4.1.4 at " + line + ":" + column + ": " + message,
            location,
            null);
      }
    };
  }

  private static String text(ParserRuleContext node) {
    return node.getStart()
        .getInputStream()
        .getText(Interval.of(node.getStart().getStartIndex(), node.getStop().getStopIndex()));
  }

  private static String identifier(String text) {
    return text.startsWith("`") ? text.substring(1, text.length() - 1).replace("``", "`") : text;
  }

  @Override
  public SqlNode visitChildren(RuleNode rule) {
    ParserRuleContext context = (ParserRuleContext) rule;
    if (context instanceof StarRocksParser.TypeContext
        || context instanceof StarRocksParser.IdentifierContext
        || context instanceof StarRocksParser.QualifiedNameContext
        || context instanceof StarRocksParser.SetQuantifierContext
        || context instanceof StarRocksParser.ArrayTypeContext
        || context instanceof StarRocksParser.MapTypeContext
        || context instanceof StarRocksParser.StructTypeContext
        || context instanceof StarRocksParser.UnitIdentifierContext
        || context instanceof StarRocksParser.ComparisonOperatorContext
        || context instanceof StarRocksParser.MatchOperatorContext
        || context instanceof StarRocksParser.IntegerListContext
        || context instanceof StarRocksParser.StringListContext
        || context instanceof StarRocksParser.StringContext) {
      return null;
    }
    if (context instanceof StarRocksParser.QueryRelationContext
        || context instanceof StarRocksParser.SubqueryContext) {
      throw new DialectException(
          "E_INVALID_QUERY", "Subqueries are not supported in expressions", location, null);
    }
    return template(
        context, NATIVE, !(context instanceof StarRocksParser.PredicateOperationsContext));
  }

  private SqlNode template(
      ParserRuleContext context, org.apache.calcite.sql.SqlOperator operator, boolean parentheses) {
    List<SqlNode> operands = new ArrayList<>();
    CharStream input = context.getStart().getInputStream();
    int next = context.getStart().getStartIndex();
    String prefix = parentheses ? "(" : "";
    for (int i = 0; i < context.getChildCount(); i++) {
      ParseTree child = context.getChild(i);
      if (!(child instanceof ParserRuleContext)) {
        continue;
      }
      SqlNode value = visit(child);
      if (value == null) {
        continue;
      }
      ParserRuleContext part = (ParserRuleContext) child;
      operands.add(
          SqlLiteral.createCharString(
              prefix + input.getText(Interval.of(next, part.getStart().getStartIndex() - 1)), POS));
      operands.add(value);
      prefix = "";
      next = part.getStop().getStopIndex() + 1;
    }
    operands.add(
        SqlLiteral.createCharString(
            prefix
                + input.getText(Interval.of(next, context.getStop().getStopIndex()))
                + (parentheses ? ")" : ""),
            POS));
    if (operator == NATIVE
        && operands.size() == 3
        && operands.get(0) instanceof SqlCharStringLiteral
        && operands.get(2) instanceof SqlCharStringLiteral
        && ((SqlCharStringLiteral) operands.get(0)).getValueAs(String.class).equals("(")
        && ((SqlCharStringLiteral) operands.get(2)).getValueAs(String.class).equals(")")) {
      return operands.get(1);
    }
    return operator.createCall(POS, operands.toArray(new SqlNode[0]));
  }

  @Override
  public SqlNode visitArraySlice(StarRocksParser.ArraySliceContext context) {
    // This production exists in the grammar, but the 4.1.4 analyzer rejects it.
    // The supported engine operation is ARRAY_SLICE(array, offset, length).
    throw new DialectException(
        "E_INVALID_EXPRESSION",
        "StarRocks 4.1.4 uses ARRAY_SLICE(array, offset, length) for array slicing",
        location,
        null);
  }

  @Override
  public SqlNode visitExpressionList(StarRocksParser.ExpressionListContext context) {
    return template(context, NATIVE, false);
  }

  @Override
  public SqlNode visitMapExpressionList(StarRocksParser.MapExpressionListContext context) {
    return template(context, NATIVE, false);
  }

  @Override
  public SqlNode visitMapExpression(StarRocksParser.MapExpressionContext context) {
    return template(context, NATIVE, false);
  }

  @Override
  public SqlNode visitSortItem(StarRocksParser.SortItemContext context) {
    return template(context, NATIVE, false);
  }

  /** {@inheritDoc} */
  @Override
  public SqlNode visitExtract(StarRocksParser.ExtractContext context) {
    return template(context, NATIVE, false);
  }

  /** {@inheritDoc} */
  @Override
  public SqlNode visitLogicalBinary(StarRocksParser.LogicalBinaryContext context) {
    int operator = context.operator.getType();
    return (operator == StarRocksLexer.AND || operator == StarRocksLexer.LOGICAL_AND
            ? SqlStdOperatorTable.AND
            : SqlStdOperatorTable.OR)
        .createCall(POS, visit(context.left), visit(context.right));
  }

  /** {@inheritDoc} */
  @Override
  public SqlNode visitSimpleCase(StarRocksParser.SimpleCaseContext context) {
    return caseExpression(visit(context.caseExpr), context.whenClause(), context.elseExpression);
  }

  /** {@inheritDoc} */
  @Override
  public SqlNode visitSearchedCase(StarRocksParser.SearchedCaseContext context) {
    return caseExpression(null, context.whenClause(), context.elseExpression);
  }

  private SqlNode caseExpression(
      @Nullable SqlNode selector,
      List<StarRocksParser.WhenClauseContext> clauses,
      @Nullable StarRocksParser.ExpressionContext otherwise) {
    SqlNodeList conditions = new SqlNodeList(POS);
    SqlNodeList results = new SqlNodeList(POS);
    for (StarRocksParser.WhenClauseContext clause : clauses) {
      conditions.add(visit(clause.condition));
      results.add(visit(clause.result));
    }
    return new SqlCase(
        POS, selector, conditions, results, otherwise == null ? null : visit(otherwise));
  }

  @Override
  public SqlNode visitColumnRef(StarRocksParser.ColumnRefContext context) {
    String name = context.columnReference().getText();
    SqlParserPos position = name.startsWith("`") ? SqlParserPos.QUOTED_ZERO : POS;
    return new SqlIdentifier(
        Collections.singletonList(identifier(name)),
        null,
        position,
        Collections.singletonList(position));
  }

  @Override
  public SqlNode visitDereference(StarRocksParser.DereferenceContext context) {
    SqlNode base = visit(context.base);
    if (base instanceof SqlIdentifier) {
      String name =
          context.fieldName == null
              ? context.DOT_IDENTIFIER().getText().substring(1)
              : context.fieldName.getText();
      return ((SqlIdentifier) base)
          .plus(identifier(name), name.startsWith("`") ? SqlParserPos.QUOTED_ZERO : POS);
    }
    return template(context, NATIVE, true);
  }

  @Override
  public SqlNode visitSimpleFunctionCall(StarRocksParser.SimpleFunctionCallContext context) {
    List<String> names = new ArrayList<>();
    for (StarRocksParser.IdentifierContext name : context.qualifiedName().identifier()) {
      names.add(identifier(name.getText()));
    }
    List<SqlNode> args = new ArrayList<>();
    for (StarRocksParser.ExpressionContext expression : context.expression()) {
      args.add(visit(expression));
    }
    SqlNode call =
        new SqlUnresolvedFunction(
                new SqlIdentifier(names, POS),
                null,
                null,
                null,
                null,
                SqlFunctionCategory.USER_DEFINED_FUNCTION)
            .createCall(POS, args.toArray(new SqlNode[0]));
    return context.over() == null
        ? call
        : SqlStdOperatorTable.OVER.createCall(POS, call, template(context.over(), NATIVE, false));
  }

  @Override
  public SqlNode visitWindowFunctionCall(StarRocksParser.WindowFunctionCallContext context) {
    return SqlStdOperatorTable.OVER.createCall(
        POS,
        template(context.windowFunction(), NATIVE, false),
        template(context.over(), NATIVE, false));
  }

  @Override
  public SqlNode visitSpecialFunctionExpression(
      StarRocksParser.SpecialFunctionExpressionContext context) {
    if (context.IF() != null) {
      SqlNode[] arguments = context.expression().stream().map(this::visit).toArray(SqlNode[]::new);
      return new SqlUnresolvedFunction(
              new SqlIdentifier("IF", POS), null, null, null, null, SqlFunctionCategory.SYSTEM)
          .createCall(POS, arguments);
    }
    return template(
        context, new Function(new SqlIdentifier(context.getStart().getText(), POS), false), false);
  }

  @Override
  public SqlNode visitAggregationFunction(StarRocksParser.AggregationFunctionContext context) {
    String name = context.getStart().getText();
    if (java.util.Arrays.asList("COUNT", "SUM", "AVG", "MIN", "MAX")
        .contains(name.toUpperCase(Locale.ROOT))) {
      List<SqlNode> arguments = new ArrayList<>();
      for (StarRocksParser.ExpressionContext argument : context.expression()) {
        arguments.add(visit(argument));
      }
      if (context.ASTERISK_SYMBOL() != null) {
        arguments.add(SqlIdentifier.star(POS));
      }
      SqlLiteral quantifier = null;
      if (context.setQuantifier() != null) {
        quantifier =
            (context.setQuantifier().getText().equalsIgnoreCase("DISTINCT")
                    ? org.apache.calcite.sql.SqlSelectKeyword.DISTINCT
                    : org.apache.calcite.sql.SqlSelectKeyword.ALL)
                .symbol(POS);
      }
      return new SqlUnresolvedFunction(
              new SqlIdentifier(name, POS),
              null,
              null,
              null,
              null,
              SqlFunctionCategory.USER_DEFINED_FUNCTION)
          .createCall(quantifier, POS, arguments.toArray(new SqlNode[0]));
    }
    return template(
        context,
        new Function(
            new SqlIdentifier(name, POS),
            true,
            !context.sortItem().isEmpty(),
            name.equalsIgnoreCase("ARRAY_AGG_DISTINCT")
                || (context.setQuantifier() != null
                    && context.setQuantifier().getText().equalsIgnoreCase("DISTINCT"))),
        false);
  }

  @Override
  public SqlNode visitAggregationFunctionCall(
      StarRocksParser.AggregationFunctionCallContext context) {
    SqlNode call = visit(context.aggregationFunction());
    if (context.filter() != null) {
      call = SqlStdOperatorTable.FILTER.createCall(POS, call, visit(context.filter().expression()));
    }
    return context.over() == null
        ? call
        : SqlStdOperatorTable.OVER.createCall(POS, call, template(context.over(), NATIVE, false));
  }

  @Override
  public SqlNode visitLambdaFunctionExpr(StarRocksParser.LambdaFunctionExprContext context) {
    List<SqlNode> names = new ArrayList<>();
    if (context.identifier() != null) {
      names.add(new SqlIdentifier(identifier(context.identifier().getText()), POS));
    } else {
      for (StarRocksParser.IdentifierContext name : context.identifierList().identifier()) {
        names.add(new SqlIdentifier(identifier(name.getText()), POS));
      }
    }
    if (context.expression() == null && context.expressionList() == null) {
      throw new DialectException(
          "E_INVALID_EXPRESSION", "StarRocks lambda requires a body", location, null);
    }
    SqlNode body =
        context.expression() != null
            ? visit(context.expression())
            : template(context.expressionList(), NATIVE, true);
    return new SqlLambda(POS, new SqlNodeList(names, POS), body);
  }
}
