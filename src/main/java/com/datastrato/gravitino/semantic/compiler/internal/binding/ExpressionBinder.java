/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.binding;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.SqlTokenPatterns.COMMENT;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.SqlTokenPatterns.DOUBLE_QUOTED;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.SqlTokenPatterns.STRING;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.SqlTokenPatterns.TRIVIA;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions.mapIdentifiers;

import com.datastrato.gravitino.semantic.compiler.api.OssieModel.DialectExpression;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Member;
import com.datastrato.gravitino.semantic.compiler.internal.CompilerFailure;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.Branch;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.JoinStep;
import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
import com.google.common.collect.ImmutableSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLambda;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlSyntax;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.util.SqlShuttle;
import org.apache.calcite.sql.validate.SqlNameMatchers;

/** Parses model and query expressions in the target dialect and resolves field references. */
public final class ExpressionBinder {
  private static final String IDENTIFIER = "[a-zA-Z_][\\w$]*+";
  private static final Pattern MODEL_REFERENCE =
      Pattern.compile(
          String.join(
              "|",
              STRING,
              DOUBLE_QUOTED,
              "`(?:[^`]++|``)*+`",
              COMMENT,
              "(?<![\\w.$])(" + IDENTIFIER + ")\\.(" + IDENTIFIER + ")"));
  private static final Pattern QUALIFIED_CALL =
      Pattern.compile(
          "(?:"
              + TRIVIA
              + "\\."
              + TRIVIA
              + "(?:"
              + IDENTIFIER
              + "|"
              + DOUBLE_QUOTED
              + "))*+"
              + TRIVIA
              + "\\(");
  private final ModelIndex index;
  private final Dialect dialect;
  private final Map<String, SourceProjection> projections = new HashMap<>();
  private final List<SqlNode> guardedExpressions = new ArrayList<>();
  private final Map<String, SqlNode> sourceCache = new HashMap<>();
  private final Map<String, BoundExpression> fieldCache = new HashMap<>();

  /**
   * @param index indexed model
   * @param dialect target dialect for expression selection and parsing
   */
  public ExpressionBinder(ModelIndex index, Dialect dialect) {
    this.index = index;
    this.dialect = dialect;
  }

  /**
   * Reports target capabilities needed when selecting a semantics-preserving plan.
   *
   * @param feature SQL construct used by a planning strategy
   * @return whether the target supports the construct
   */
  public boolean supportsNative(Dialect.SqlFeature feature) {
    return dialect.supportsNative(feature);
  }

  /**
   * @param dataset selected dataset in the model
   * @return parsed source shared by planning, discovery and SQL generation for this request
   */
  public SqlNode bindSource(String dataset) {
    try {
      return sourceCache.computeIfAbsent(
          dataset, name -> dialect.parseSource(index.sources().get(name)));
    } catch (DialectException e) {
      throw new CompilerFailure(e.getCode(), e.getMessage(), e.getLocation(), e.getMember());
    }
  }

  /**
   * Validates SQL-only sampling constraints after semantic planning has succeeded.
   *
   * @param plan the joins and filters that consume the projected sources
   */
  public void validateSqlGuards(SemanticPlan plan) {
    if (!dialect.samplesWholeFields()) {
      return;
    }
    for (Branch branch : plan.getBranches()) {
      for (JoinStep join : branch.getJoins()) {
        SourceProjection inputs = projections.get(join.getToDataset());
        if (inputs != null) {
          inputs.validateRowDiscard(dialect, null);
        }
      }
      SourceProjection home = projections.get(branch.getHomeDataset());
      boolean innerJoin = branch.getJoins().stream().anyMatch(j -> "INNER".equals(j.getJoinType()));
      BoundExpression filter = branch.getFilter();
      if (home != null && (innerJoin || (filter != null && sourceFilter(branch, home) == null))) {
        home.validateRowDiscard(
            dialect, branch.getJoins().isEmpty() && filter != null ? filter.getPhysical() : null);
      }
    }
    for (SqlNode expression : guardedExpressions) {
      projections.values().forEach(p -> p.validateGuards(expression, dialect));
    }
  }

  private SourceProjection projection(String dataset) {
    return projections.computeIfAbsent(dataset, SourceProjection::new);
  }

  /**
   * @param dataset selected dataset in the model
   * @return the source with any per-row field values needed by the bound plan
   */
  public SqlNode projectedSource(String dataset) {
    SqlNode source = bindSource(dataset);
    SourceProjection fields = projections.get(dataset);
    return fields == null ? source : fields.apply(source, null);
  }

  /**
   * @param branch branch that reads the source
   * @return projected home source with its filter applied before sampling, or null when the filter
   *     must stay at its normal position
   */
  @Nullable
  public SqlNode filteredSource(Branch branch) {
    String dataset = branch.getHomeDataset();
    SourceProjection fields = projections.get(dataset);
    if (fields == null) {
      return null;
    }
    SqlNode filter = sourceFilter(branch, fields);
    return filter == null ? null : fields.apply(bindSource(dataset), filter);
  }

  @Nullable
  private SqlNode sourceFilter(Branch branch, SourceProjection fields) {
    BoundExpression filter = branch.getFilter();
    return filter == null || branch.getJoinedFilter() != null
        ? null
        : fields.filterBeforeSamples(filter.getPhysical());
  }

  /**
   * Binds a {@code dataset.field} reference to its expression for this dialect.
   *
   * @param dataset model dataset name
   * @param name model field name
   * @param location diagnostic location
   * @return bound field expression
   */
  public BoundExpression bindField(String dataset, String name, String location) {
    Member field = index.field(dataset, name);
    if (field == null) {
      throw new CompilerFailure(
          "E_NAME_NOT_FOUND", "Unknown field " + dataset + "." + name, location, null);
    }
    String key = dataset + "\u0000" + field.name();
    BoundExpression cached = fieldCache.get(key);
    if (cached != null) {
      return cached;
    }
    String member = dataset + "." + name;
    String formula = selectExpression(field, member, location);
    SqlNode semantic = parseMember(formula, member, location);
    CallKinds kinds = callKinds(semantic);
    if (kinds.aggregate || kinds.window) {
      throw new CompilerFailure(
          "E_INVALID_MODEL", "Field " + member + " requires a scalar expression", location, member);
    }
    SqlNode physical =
        mapIdentifiers(
            semantic,
            ref -> {
              // In a field formula, "source".amount reads a member of a physical ROW column.
              boolean sourceQualifier =
                  ref.names.size() > 1
                      && !ref.isComponentQuoted(0)
                      && "source".equalsIgnoreCase(ref.names.get(0));
              int column = sourceQualifier ? 1 : 0;
              return rowMembers(
                  CalciteSqlBuilder.identifier(dataset, ref.names.get(column)), ref, column + 1);
            });
    physical = projection(dataset).bind(physical, dialect);
    BoundExpression bound =
        new BoundExpression(semantic, physical, ImmutableSet.of(dataset), formula);
    fieldCache.put(key, bound);
    return bound;
  }

  /**
   * Parses a query expression such as the filter or a dimension expression and expands the field
   * references it contains.
   *
   * @param text expression text written with model names
   * @param location diagnostic location
   * @param allowCrossDatasetFilter whether a filter may read several datasets
   * @param dimensionAlias the output name when binding a dimension expression
   * @param datasets receives the datasets of resolved model fields before dialect expansion
   * @return bound expression
   */
  public BoundExpression bindQueryExpression(
      String text,
      String location,
      boolean allowCrossDatasetFilter,
      @Nullable String dimensionAlias,
      Set<String> datasets) {
    SqlNode semantic = logicalNames(parse(text, location), null);
    Set<String> metricRefs = new LinkedHashSet<>();
    BindingErrors names = new BindingErrors();
    boolean filter = "filter".equals(location);
    // Resolve all free names before expanding any model expression. This also preserves
    // the originating dataset when a declared field happens to expand to a literal.
    mapIdentifiers(
        semantic,
        ref -> {
          String name = String.join(".", ref.names);
          if (filter && isMetric(ref)) {
            metricRefs.add(name);
          } else if (ref.names.size() == 2
              && index.field(ref.names.get(0), ref.names.get(1)) != null) {
            datasets.add(ref.names.get(0));
          } else {
            names.record(
                new CompilerFailure(
                    "E_NAME_NOT_FOUND", "Unknown model field " + name, location, name));
          }
          return ref;
        });
    CallKinds kinds = callKinds(semantic);
    if (!filter) {
      if (datasets.size() > 1) {
        throw new CompilerFailure(
            "E_INVALID_QUERY",
            "A dimension expression can read fields of only one dataset",
            location,
            dimensionAlias);
      }
      validateQueryCalls(kinds, location, false);
    }
    names.throwIfPresent();
    if (!metricRefs.isEmpty()) {
      String name = metricRefs.iterator().next();
      throw new CompilerFailure(
          "E_AGGREGATE_IN_WHERE", "Metric in filter: " + name, location, name);
    }
    if (filter) {
      validateQueryCalls(kinds, location, !allowCrossDatasetFilter && datasets.size() > 1);
    }
    SqlNode physical =
        bindIdentifiers(
            semantic, ref -> bindField(ref.names.get(0), ref.names.get(1), location).getPhysical());
    guardedExpressions.add(physical);
    kinds.requireKnown(location, null);
    return new BoundExpression(semantic, physical, datasets, text);
  }

  // Semantic trees carry the spelling used by the model index. This also lets a joined
  // field be rebound to a different table alias without losing its quoted spelling.
  private SqlNode logicalNames(SqlNode expression, @Nullable String home) {
    return mapIdentifiers(expression, id -> logicalName(id, home));
  }

  private SqlNode logicalName(SqlIdentifier id, @Nullable String home) {
    String dataset = home;
    int part = 0;
    if (id.names.size() > 1) {
      if (home == null) {
        dataset = index.queryDataset(spelling(id, 0));
        if (dataset == null) {
          return id.setName(0, spelling(id, 0));
        }
        part = 1;
      } else if (isSourceQualifier(home, id)) {
        return rowMembers(id.getComponent(0, 2), id, 2);
      }
    }
    String name = spelling(id, part);
    Member member = dataset == null ? index.queryMetric(name) : index.field(dataset, name);
    if (member == null && dataset != null) {
      member = index.datasetMetric(dataset, name);
    }
    if (member == null && id.names.size() > part + 1) {
      return id;
    }
    SqlIdentifier field =
        id.getComponent(0, part + 1).setName(part, member == null ? name : member.name());
    if (part == 1) {
      field = field.setName(0, dataset);
    }
    return rowMembers(field, id, part + 1);
  }

  // Calcite also parses a ROW dereference as a multipart identifier. Only its
  // model field is bound; the remaining names belong to the Trino ROW type.
  private static SqlNode rowMembers(SqlNode value, SqlIdentifier path, int next) {
    for (int i = next; i < path.names.size(); i++) {
      value =
          SqlStdOperatorTable.DOT.createCall(path.getParserPosition(), value, path.getComponent(i));
    }
    return value;
  }

  private static String spelling(SqlIdentifier id, int part) {
    String name = id.names.get(part);
    return id.getComponentParserPosition(part).isQuoted()
        ? "\"" + name.replace("\"", "\"\"") + "\""
        : name;
  }

  private boolean isSourceQualifier(String home, SqlIdentifier ref) {
    // A field named source shadows the qualifier. A delimited ROW field can also match exactly.
    return "source".equalsIgnoreCase(ref.names.get(0))
        && index.field(home, "source") == null
        && (!ref.isComponentQuoted(0) || index.field(home, spelling(ref, 0)) == null);
  }

  private boolean isMetric(SqlIdentifier ref) {
    if (ref.names.size() == 1) {
      return index.metric(ref.getSimple()) != null;
    }
    return ref.names.size() == 2 && index.datasetMetric(ref.names.get(0), ref.names.get(1)) != null;
  }

  /**
   * Resolves a model-scoped or dataset-scoped metric against native expressions.
   *
   * @param member metric declaration
   * @param name model-scoped or qualified metric name
   * @param home declaring dataset, or null for a model-scoped metric
   * @param location query or model location used for diagnostics
   * @param selectorHomes receives known component homes when the query supplies path selectors
   * @return semantic and physical expressions with their home datasets
   */
  public BoundExpression bindMetric(
      Member member,
      String name,
      @Nullable String home,
      String location,
      @Nullable Set<String> selectorHomes) {
    if (selectorHomes != null && home != null) {
      selectorHomes.add(home);
    }
    String formula = selectExpression(member, name, location);
    SqlNode semantic = logicalNames(parseMember(formula, name, location), home);
    if (selectorHomes != null && home == null) {
      for (SqlNode aggregate : aggregateCalls(semantic)) {
        Set<String> inputs = aggregateInputs((SqlCall) aggregate);
        if (inputs.size() == 1) {
          selectorHomes.addAll(inputs);
        }
      }
    }
    SqlNode physical =
        bindIdentifiers(
            semantic,
            ref -> {
              if (home != null && ref.names.size() == 2 && isSourceQualifier(home, ref)) {
                return projection(home).column(ref.names.get(1));
              }
              String dataset = home;
              String field = ref.names.get(ref.names.size() - 1);
              boolean qualified = ref.names.size() == 2;
              if (home == null && qualified) {
                dataset = ref.names.get(0);
              }
              if (dataset == null
                  || (home != null && ref.names.size() != 1)
                  || index.field(dataset, field) == null) {
                throw new CompilerFailure(
                    "E_INVALID_MODEL",
                    "Metric " + name + " requires a model field at " + ref,
                    location,
                    name);
              }
              return bindField(dataset, field, location).getPhysical();
            });
    guardedExpressions.add(physical);
    if (home == null) {
      callKinds(semantic).requireKnown(location, name);
    } else {
      CallKinds kinds = callKinds(physical);
      if (!kinds.window && (!kinds.aggregate || !scalarReferences(semantic).isEmpty())) {
        kinds.requireKnown(location, name);
        throw new CompilerFailure(
            "E_INVALID_MODEL",
            "Dataset metric " + name + " requires an aggregate expression over its source rows",
            location,
            name);
      }
    }
    return new BoundExpression(
        semantic,
        physical,
        home == null ? referencedDatasets(semantic) : ImmutableSet.of(home),
        formula);
  }

  private static SqlNode bindIdentifiers(
      SqlNode expression, Function<SqlIdentifier, SqlNode> resolve) {
    BindingErrors errors = new BindingErrors();
    SqlNode result =
        mapIdentifiers(
            expression,
            ref -> {
              SqlNode bound = errors.bind(() -> resolve.apply(ref));
              return bound == null ? ref : bound;
            });
    errors.throwIfPresent();
    return result;
  }

  private final class CallKinds extends SqlShuttle {
    boolean aggregate;
    boolean window;
    String unknown;

    @Override
    public SqlNode visit(SqlCall call) {
      if (call.getKind() == SqlKind.OVER) {
        window = true;
        // The outer function is windowed, but its arguments and window specification
        // can contain independent grouping aggregates at this query level.
        if (call.operand(0) instanceof SqlCall) {
          windowInputs(call.operand(0));
        }
        call.operand(1).accept(this);
        return call;
      }
      if (isWindowCall(call)) {
        window = true;
        return super.visit(call);
      }
      if (isAggregateCall(call)) {
        aggregate = true;
        // The outer aggregate determines the component. Its native arguments are evaluated by the
        // engine.
        return call;
      } else if (call.getOperator() instanceof SqlUnresolvedFunction
          && !knownScalar((SqlUnresolvedFunction) call.getOperator())
          && unknown == null) {
        unknown = String.join(".", call.getOperator().getNameAsId().names);
      }
      return super.visit(call);
    }

    private void windowInputs(SqlCall function) {
      switch (function.getKind()) {
        case FILTER:
        case WITHIN_GROUP:
        case IGNORE_NULLS:
        case RESPECT_NULLS:
          windowInputs(function.operand(0));
          for (int i = 1; i < function.operandCount(); i++) {
            function.operand(i).accept(this);
          }
          break;
        default:
          super.visit(function);
      }
    }

    void requireKnown(String location, @Nullable String member) {
      if (unknown != null) {
        throw new CompilerFailure(
            "E_INVALID_EXPRESSION", "Unknown function kind: " + unknown, location, member);
      }
    }
  }

  private CallKinds callKinds(SqlNode expression) {
    CallKinds kinds = new CallKinds();
    expression.accept(kinds);
    return kinds;
  }

  private void validateQueryCalls(CallKinds kinds, String location, boolean crossDatasetFilter) {
    boolean filter = "filter".equals(location);
    if (kinds.aggregate) {
      throw new CompilerFailure(
          filter ? "E_AGGREGATE_IN_WHERE" : "E_INVALID_QUERY",
          "Aggregate in " + location,
          location,
          null);
    }
    if (kinds.window) {
      throw new CompilerFailure(
          filter ? "E_WINDOW_IN_WHERE" : "E_INVALID_QUERY",
          "Window in " + location,
          location,
          null);
    }
    if (filter && crossDatasetFilter) {
      throw new CompilerFailure(
          "E_CROSS_DATASET_FILTER", "The filter reads several datasets", location, null);
    }
  }

  private boolean knownScalar(SqlUnresolvedFunction function) {
    SqlIdentifier id = function.getNameAsId();
    if (!dialect.isBuiltInNamespace(id)) {
      return false;
    }
    if (dialect.isBuiltInScalar(id)) {
      return true;
    }
    // A dialect with a complete catalog already answered, so the standard table cannot widen it.
    return !dialect.hasCompleteFunctionCatalog() && !standardFunctions(id).isEmpty();
  }

  /**
   * Splits a bound metric expression into its aggregate components and the scalar remainder.
   *
   * @param expression parsed metric expression
   * @param location diagnostic location
   * @return decomposition result
   */
  public Decomposition decompose(BoundExpression expression, String location) {
    List<SqlNode> semantic = aggregateCalls(expression.getSemantic());
    List<String> homes = new ArrayList<>();
    for (SqlNode node : semantic) {
      SqlCall call = (SqlCall) node;
      boolean filtered = call.getKind() == SqlKind.FILTER;
      Set<String> arguments = aggregateInputs(call);
      if (arguments.size() != 1) {
        throw new CompilerFailure(
            "E_AMBIGUOUS_MEASURE_GRAIN",
            "Aggregate arguments must read fields of one dataset, found " + arguments,
            location,
            null);
      }
      if (filtered && !arguments.containsAll(referencedDatasets(call.operand(1)))) {
        throw new CompilerFailure(
            "E_AMBIGUOUS_MEASURE_GRAIN",
            "Aggregate FILTER reads fields outside its home dataset " + arguments,
            location,
            null);
      }
      homes.add(arguments.iterator().next());
    }
    return new Decomposition(aggregateCalls(expression.getPhysical()), homes);
  }

  private Set<String> aggregateInputs(SqlCall call) {
    SqlNode inputs = call.getKind() == SqlKind.FILTER ? call.operand(0) : call;
    Set<String> datasets = new LinkedHashSet<>();
    for (List<String> ref : freeReferences(inputs)) {
      if (ref.size() != 2 || index.field(ref.get(0), ref.get(1)) == null) {
        // A name that does not resolve to a declared field cannot establish a component home.
        return ImmutableSet.of();
      }
      datasets.add(ref.get(0));
    }
    return datasets;
  }

  /**
   * @param metric bound model-scoped metric
   * @return whether it can be evaluated without a dataset, grouping aggregate, or window
   */
  public boolean isBranchlessScalar(BoundExpression metric) {
    if (!metric.getDatasets().isEmpty()) {
      return false;
    }
    CallKinds kinds = callKinds(metric.getSemantic());
    return !kinds.aggregate && !kinds.window;
  }

  private List<SqlNode> aggregateCalls(SqlNode expression) {
    List<SqlNode> calls = new ArrayList<>();
    expression.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlCall call) {
            if (isWindowCall(call)) {
              return call;
            }
            if (isAggregateCall(call)) {
              calls.add(call);
              return call;
            }
            return super.visit(call);
          }
        });
    return calls;
  }

  /**
   * Replaces aggregate calls in a metric expression with component column references.
   *
   * @param expression parsed metric expression
   * @param componentNames component column names in aggregate encounter order
   * @return expression over component columns
   */
  public SqlNode overComponents(SqlNode expression, List<String> componentNames) {
    int[] next = {0};
    return expression.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlCall call) {
            if (isAggregateCall(call)) {
              return CalciteSqlBuilder.identifier(componentNames.get(next[0]++));
            }
            return super.visit(call);
          }
        });
  }

  /**
   * Checks an expression for constructs that need extensions, in the Layer 3 order.
   *
   * @param expression parsed metric expression
   * @param datasetScoped whether the metric belongs to a dataset
   * @param location diagnostic location
   */
  public void checkMetricBody(SqlNode expression, boolean datasetScoped, String location) {
    expression.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlCall call) {
            if (isWindowCall(call)) {
              throw new CompilerFailure(
                  datasetScoped ? "E_UNSUPPORTED_WINDOW" : "E_DEFERRED_WINDOWED_METRIC",
                  "Window functions need the window-metrics extension",
                  location,
                  null);
            }
            return super.visit(call);
          }
        });
  }

  /**
   * Detects a model-scoped metric that carries a field outside any aggregate.
   *
   * @param expression physical metric expression
   * @param location diagnostic location
   */
  public void checkScalarReferences(SqlNode expression, String location) {
    Set<List<String>> fields = scalarReferences(expression);
    if (!fields.isEmpty()) {
      String field = String.join(".", fields.iterator().next());
      throw new CompilerFailure(
          "E_UNAGGREGATED_FINER_GRAIN_REFERENCE",
          "Field " + field + " appears outside an aggregate",
          location,
          null);
    }
  }

  private Set<List<String>> scalarReferences(SqlNode expression) {
    SqlNode scalar =
        expression.accept(
            new SqlShuttle() {
              @Override
              public SqlNode visit(SqlCall call) {
                return isWindowCall(call) || isAggregateCall(call)
                    ? SqlLiteral.createNull(call.getParserPosition())
                    : super.visit(call);
              }
            });
    return freeReferences(scalar);
  }

  private static Set<List<String>> freeReferences(SqlNode expression) {
    Set<List<String>> fields = new LinkedHashSet<>();
    mapIdentifiers(
        expression,
        id -> {
          fields.add(id.names);
          return id;
        });
    return fields;
  }

  /**
   * Collects the dataset names an expression's {@code dataset.field} references resolve to.
   *
   * @param node expression
   * @return referenced dataset names in encounter order
   */
  public Set<String> referencedDatasets(SqlNode node) {
    Set<String> datasets = new LinkedHashSet<>();
    for (List<String> field : BoundExpression.columns(node)) {
      if (index.dataset(field.get(0)) != null) {
        datasets.add(field.get(0));
      }
    }
    return datasets;
  }

  private SqlNode parseMember(String expression, String ref, String location) {
    try {
      return parse(expression, location);
    } catch (CompilerFailure failure) {
      throw new CompilerFailure(failure.getCode(), failure.getMessage(), location, ref);
    }
  }

  private SqlNode parse(String text, String location) {
    try {
      return parseUnbound(text, location, dialect, name -> index.queryDataset(name) != null);
    } catch (DialectException e) {
      throw new CompilerFailure(
          e.getCode().startsWith("E_") ? e.getCode() : "E_INVALID_EXPRESSION",
          e.getMessage(),
          location,
          null);
    }
  }

  private static List<SqlOperator> standardFunctions(SqlIdentifier function) {
    List<SqlOperator> candidates = new ArrayList<>();
    SqlStdOperatorTable.instance()
        .lookupOperatorOverloads(
            function.getComponent(function.names.size() - 1),
            SqlFunctionCategory.SYSTEM,
            SqlSyntax.FUNCTION,
            candidates,
            SqlNameMatchers.liberal());
    return candidates;
  }

  private boolean isWindowCall(SqlCall call) {
    SqlOperator operator = call.getOperator();
    if (call.getKind() == SqlKind.OVER || operator.requiresOver()) {
      return true;
    }
    SqlIdentifier name = operator.getNameAsId();
    return operator instanceof SqlUnresolvedFunction
        && dialect.isBuiltInNamespace(name)
        && standardFunctions(name).stream().anyMatch(SqlOperator::requiresOver);
  }

  private boolean isAggregateCall(SqlCall call) {
    if (call.getKind() == SqlKind.FILTER) {
      return call.operand(0) instanceof SqlCall && isAggregateCall(call.operand(0));
    }
    SqlOperator operator = call.getOperator();
    SqlIdentifier function = operator.getNameAsId();
    String name = String.join(".", function.names).toUpperCase(Locale.ROOT);
    if (index.model().aggregateFunctions(dialect.name()).contains(name)
        || dialect.isBuiltInAggregate(function)) {
      return true;
    }
    if (dialect.hasCompleteFunctionCatalog()) {
      // The dialect already enumerated its aggregates, so neither the standard table nor a
      // Calcite-resolved operator may widen the answer with a name the engine cannot run.
      return false;
    }
    if (operator instanceof SqlUnresolvedFunction) {
      return dialect.isBuiltInNamespace(function)
          && standardFunctions(function).stream()
              .anyMatch(candidate -> candidate.isAggregator() && !candidate.requiresOver());
    }
    return operator.isAggregator() && !operator.requiresOver();
  }

  /**
   * Parses native text with the model's identifier quoting, before expanding any fields.
   *
   * @param text original model or query expression
   * @param location diagnostic location
   * @param dialect target dialect
   * @param hasDataset whether a qualifier names a model dataset
   * @return unbound expression tree
   */
  public static SqlNode parseUnbound(
      String text, String location, Dialect dialect, Predicate<String> hasDataset) {
    Map<String, List<String>> references = new HashMap<>();
    String prefix = "__ossie_reference_";
    while (text.toLowerCase(Locale.ROOT).contains(prefix)) {
      prefix += "_";
    }
    String markerPrefix = prefix;
    SqlNode parsed =
        dialect.parseExpression(
            text,
            location,
            input -> {
              Matcher tokens = MODEL_REFERENCE.matcher(input);
              StringBuffer quoted = new StringBuffer();
              while (tokens.find()) {
                String dataset = tokens.group(1);
                if (dataset != null && hasDataset.test(dataset)) {
                  String field = tokens.group(2);
                  String replacement;
                  if (QUALIFIED_CALL
                      .matcher(input)
                      .region(tokens.end(), input.length())
                      .lookingAt()) {
                    replacement =
                        dialect.quoteIdentifier(dataset) + "." + dialect.quoteIdentifier(field);
                  } else {
                    // Protect model names that are SQL keywords, then restore both original
                    // unquoted parts before binding or comparing syntax trees.
                    replacement = markerPrefix + references.size();
                    references.put(replacement, Arrays.asList(dataset, field));
                  }
                  tokens.appendReplacement(quoted, Matcher.quoteReplacement(replacement));
                }
              }
              return tokens.appendTail(quoted).toString();
            });
    if (references.isEmpty()) {
      return parsed;
    }
    return parsed.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlIdentifier id) {
            List<String> parts = references.get(id.names.get(0));
            if (parts == null) {
              return id;
            }
            SqlParserPos pos = id.getComponentParserPosition(0).withQuoting(false);
            SqlIdentifier restored = new SqlIdentifier(parts, null, pos, Arrays.asList(pos, pos));
            for (int i = 1; i < id.names.size(); i++) {
              restored = restored.plus(id.names.get(i), id.getComponentParserPosition(i));
            }
            return restored;
          }

          @Override
          public SqlNode visit(SqlCall call) {
            if (call instanceof SqlLambda) {
              SqlLambda lambda = (SqlLambda) call;
              return new SqlLambda(
                  lambda.getParserPosition(),
                  lambda.getParameters(),
                  lambda.getExpression().accept(this));
            }
            return super.visit(call);
          }
        });
  }

  private String selectExpression(Member expression, String member, String location) {
    List<String> matching = new ArrayList<>();
    Set<String> declared = new LinkedHashSet<>();
    if (expression.expressions() != null) {
      for (DialectExpression variant : expression.expressions()) {
        if (variant.dialect() != null) {
          declared.add(variant.dialect());
          if (variant.dialect().equalsIgnoreCase(dialect.name())) {
            matching.add(variant.expression());
          }
        }
      }
    }
    if (matching.isEmpty()) {
      throw new CompilerFailure(
          "E_MISSING_EXPRESSION",
          member + " has no " + dialect.name() + " expression (declared dialects " + declared + ")",
          location,
          member);
    }
    if (matching.size() > 1) {
      throw new CompilerFailure(
          "E_DUPLICATE_EXPRESSION",
          member + " has several " + dialect.name() + " expressions",
          location,
          member);
    }
    return matching.get(0);
  }

  /** Aggregate calls of a metric expression with the home dataset of each. */
  public static final class Decomposition {
    private final List<SqlNode> aggregates;
    private final List<String> homes;

    Decomposition(List<SqlNode> aggregates, List<String> homes) {
      this.aggregates = aggregates;
      this.homes = homes;
    }

    /**
     * @return aggregate calls in encounter order
     */
    public List<SqlNode> getAggregates() {
      return aggregates;
    }

    /**
     * @return home dataset per aggregate, in the same order
     */
    public List<String> getHomes() {
      return homes;
    }
  }
}
