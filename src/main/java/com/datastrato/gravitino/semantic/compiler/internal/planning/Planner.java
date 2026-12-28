/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.planning;

import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Member;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Relationship;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.SortKey;
import com.datastrato.gravitino.semantic.compiler.internal.CompilerFailure;
import com.datastrato.gravitino.semantic.compiler.internal.binding.BindingErrors;
import com.datastrato.gravitino.semantic.compiler.internal.binding.BoundExpression;
import com.datastrato.gravitino.semantic.compiler.internal.binding.ExpressionBinder;
import com.datastrato.gravitino.semantic.compiler.internal.binding.ExpressionBinder.Decomposition;
import com.datastrato.gravitino.semantic.compiler.internal.binding.Identifiers;
import com.datastrato.gravitino.semantic.compiler.internal.binding.MemberReference;
import com.datastrato.gravitino.semantic.compiler.internal.binding.ModelIndex;
import com.datastrato.gravitino.semantic.compiler.internal.ir.OutputNames;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.Branch;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.Component;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.DimensionValue;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan.MetricValue;
import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import org.apache.calcite.sql.SqlNode;

/** Turns a validated query into a {@link SemanticPlan} in the Layer 3 error order. */
public final class Planner {
  private static final Set<String> KNOWN_EXTENSIONS =
      ImmutableSet.of("dimension-expressions", "cross-dataset-filter");

  private final ModelIndex index;
  private final ExpressionBinder binder;
  private final PathFinder paths;

  /**
   * @param index indexed model
   * @param binder expression binder for the target dialect
   */
  public Planner(ModelIndex index, ExpressionBinder binder) {
    this(index, binder, new PathFinder(index));
  }

  /**
   * Constructs a planner with the shared search budget of the current request.
   *
   * @param index indexed datasets and relationships
   * @param binder expression binder for the target dialect
   * @param paths shared relationship search for this request
   */
  public Planner(ModelIndex index, ExpressionBinder binder, PathFinder paths) {
    this.index = index;
    this.binder = binder;
    this.paths = paths;
  }

  /**
   * Plans a query.
   *
   * @param query request
   * @return lowering plan in model terms
   */
  public SemanticPlan plan(SemanticQuery query) {
    SemanticPlan selected = planQuery(query);
    for (SemanticPlan.Branch branch : selected.getBranches()) {
      binder.bindSource(branch.getHomeDataset());
      for (SemanticPlan.JoinStep join : branch.getJoins()) {
        binder.bindSource(join.getToDataset());
      }
    }
    return selected;
  }

  private SemanticPlan planQuery(SemanticQuery query) {
    validateRequest(query);
    List<SemanticQuery.Dimension> dimensions = query.getDimensions();
    List<SemanticQuery.Metric> metrics = query.getMetrics();

    Map<String, BoundMetric> metricBound = new LinkedHashMap<>();
    List<DimensionValue> dimValues = new ArrayList<>();
    List<String> tokens = new ArrayList<>();
    for (SemanticQuery.Dimension dimension : dimensions) {
      String name = dimensionOutput(dimension);
      tokens.add(name == null ? "" : name);
    }
    for (SemanticQuery.Metric metric : metrics) {
      tokens.add(metricOutput(metric));
    }
    OutputNames outputs = new OutputNames(tokens);
    int projection = 0;
    BindingErrors errors = new BindingErrors();
    List<Consumer<String>> selectors = new ArrayList<>();
    if (dimensions.isEmpty() && metrics.isEmpty()) {
      errors.record(
          new CompilerFailure(
              "E_EMPTY_AGGREGATION_QUERY",
              "A query needs at least one dimension or metric",
              "query",
              null));
    }
    Set<String> names = new LinkedHashSet<>();
    Set<String> dimensionDatasets = new LinkedHashSet<>();
    for (SemanticQuery.Dimension dimension : dimensions) {
      String output = outputs.keys().get(projection);
      Set<String> targets = new LinkedHashSet<>();
      BoundExpression bound = errors.bind(() -> bindDimension(dimension, query, targets));
      errors.claim(names, tokens.get(projection++), "dimensions");
      if (bound != null) {
        dimValues.add(new DimensionValue(output, bound));
      }
      dimensionDatasets.addAll(targets);
      if (!targets.isEmpty() && !dimension.getUsing().isEmpty()) {
        selectors.add(
            home -> validateReachableSelector(home, targets, dimension.getUsing(), "dimensions"));
      }
    }
    Set<String> selectorHomes = new LinkedHashSet<>();
    boolean needsHomes = !selectors.isEmpty() || !query.getFilterUsing().isEmpty();
    for (SemanticQuery.Metric metric : metrics) {
      String ref = metric.getMetric();
      if (!metricBound.containsKey(ref)) {
        metricBound.put(ref, errors.bind(() -> bindMetric(ref, needsHomes ? selectorHomes : null)));
      }
      errors.claim(names, tokens.get(projection++), "metrics");
    }
    Set<String> filterDatasets = new LinkedHashSet<>();
    BoundExpression filter =
        query.getFilter() == null
            ? null
            : errors.bind(
                () ->
                    binder.bindQueryExpression(
                        query.getFilter(),
                        "filter",
                        query.getExtensions().contains("cross-dataset-filter"),
                        null,
                        filterDatasets));
    List<SortKey> sorts = errors.bind(() -> resolveSorts(query, outputs));
    if (!filterDatasets.isEmpty() && !query.getFilterUsing().isEmpty()) {
      selectors.add(
          home ->
              validateReachableSelector(home, filterDatasets, query.getFilterUsing(), "filter"));
    }
    // Declared fields and component homes establish required joins before their SQL is expanded.
    if (!selectors.isEmpty()) {
      if (selectorHomes.isEmpty()
          && metricBound.values().stream()
              .allMatch(m -> m != null && binder.isBranchlessScalar(m.expression))) {
        List<String> candidates = anchors(dimensionDatasets);
        if (candidates.size() == 1) {
          selectorHomes.add(candidates.get(0));
        }
      }
      for (String home : selectorHomes) {
        for (Consumer<String> selector : selectors) {
          errors.check(() -> selector.accept(home));
        }
      }
    }
    errors.throwIfPresent();

    // Section 8 orders metric-body errors across the entire request, regardless of selection order.
    for (BoundMetric metric : metricBound.values()) {
      if (metric.home == null) {
        binder.checkScalarReferences(metric.expression.getSemantic(), "metrics");
      }
    }
    for (BoundMetric metric : metricBound.values()) {
      if (metric.home == null) {
        binder.checkMetricBody(metric.expression.getSemantic(), false, "metrics");
      }
    }

    Map<String, List<Component>> componentsByHome = new LinkedHashMap<>();
    Map<String, String> homeMetrics = new LinkedHashMap<>();
    Map<String, List<String>> metricHomes = new LinkedHashMap<>();
    List<MetricValue> metricValues = new ArrayList<>();
    Map<Member, BoundExpression> metricResults = new LinkedHashMap<>();
    Set<String> projectedNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    projectedNames.addAll(combineKeys(dimValues));
    int next = 0;
    for (SemanticQuery.Metric metric : metrics) {
      String ref = metric.getMetric();
      BoundMetric selected = metricBound.get(ref);
      String output = outputs.keys().get(dimensions.size() + metricValues.size());
      BoundExpression previous = metricResults.get(selected.member);
      if (previous != null) {
        metricValues.add(new MetricValue(ref, previous, output));
        continue;
      }
      BoundExpression bound = selected.expression;
      boolean datasetMetric = selected.home != null;
      List<SqlNode> aggregates;
      List<String> homes;
      if (datasetMetric) {
        aggregates = ImmutableList.of(bound.getPhysical());
        homes = ImmutableList.of(selected.home);
      } else {
        Decomposition decomposition = binder.decompose(bound, "metrics");
        aggregates = decomposition.getAggregates();
        homes = decomposition.getHomes();
      }
      metricHomes.put(ref, homes);
      List<String> componentNames = new ArrayList<>();
      for (int i = 0; i < aggregates.size(); i++) {
        String name;
        do {
          name = "c" + next++;
        } while (projectedNames.contains(name));
        String home = homes.get(i);
        homeMetrics.putIfAbsent(home, ref);
        componentsByHome
            .computeIfAbsent(home, ignored -> new ArrayList<>())
            .add(new Component(name, datasetMetric ? bound : boundAggregate(aggregates.get(i))));
        componentNames.add(name);
      }
      SqlNode finalExpression =
          datasetMetric
              ? CalciteSqlBuilder.identifier(componentNames.get(0))
              : binder.overComponents(bound.getPhysical(), componentNames);
      BoundExpression value = bound.withPhysical(finalExpression);
      metricResults.put(selected.member, value);
      metricValues.add(new MetricValue(ref, value, output));
    }

    if (homeMetrics.isEmpty()) {
      if (dimValues.isEmpty()) {
        if (filter != null && !filter.getDatasets().isEmpty()) {
          throw new CompilerFailure(
              "E_UNSUPPORTED_FILTER_PATH", "No metric home reaches the filter", "filter", null);
        }
        return new SemanticPlan(
            ImmutableList.of(),
            ImmutableList.of(),
            metricValues,
            ImmutableList.of(),
            sorts,
            query.getLimit(),
            query.getOffset(),
            outputs);
      }
      return planDimensionOnly(
          query, dimValues, metricValues, outputs, filter, sorts, anchors(dimensionDatasets));
    }

    checkReachability(dimensions, dimValues, metricHomes);
    if (filter != null) {
      for (Map.Entry<String, String> entry : homeMetrics.entrySet()) {
        checkFilterReachability(filter, entry.getKey(), entry.getValue());
      }
    }
    List<Branch> branches = new ArrayList<>();
    for (String home : homeMetrics.keySet()) {
      Branch branch =
          errors.bind(
              () -> planBranch(home, query, dimValues, filter, componentsByHome.get(home), false));
      if (branch != null) {
        branches.add(branch);
      }
    }

    errors.throwIfPresent();
    for (BoundMetric metric : metricBound.values()) {
      if (metric.home != null) {
        binder.checkMetricBody(metric.expression.getPhysical(), true, "metrics");
      }
    }
    return new SemanticPlan(
        branches,
        combineKeys(dimValues),
        metricValues,
        ImmutableList.of(),
        sorts,
        query.getLimit(),
        query.getOffset(),
        outputs);
  }

  private SemanticPlan planDimensionOnly(
      SemanticQuery query,
      List<DimensionValue> dimValues,
      List<MetricValue> metricValues,
      OutputNames outputs,
      @Nullable BoundExpression filter,
      List<SortKey> sorts,
      List<String> anchors) {
    if (anchors.isEmpty()) {
      throw new CompilerFailure(
          "E_NO_ANCHOR", "No dimension dataset reaches every other dimension", "dimensions", null);
    }
    if (filter != null) {
      for (String anchor : anchors) {
        checkFilterReachability(filter, anchor, anchor);
      }
    }
    if (anchors.size() > 1) {
      throw new CompilerFailure(
          "E_AMBIGUOUS_PATH", "Several anchor candidates: " + anchors, "dimensions", null);
    }
    String anchor = anchors.get(0);
    Branch branch = planBranch(anchor, query, dimValues, filter, ImmutableList.of(), true);
    return new SemanticPlan(
        ImmutableList.of(branch),
        new ArrayList<>(branch.getGroupBy()),
        metricValues,
        ImmutableList.of(),
        sorts,
        query.getLimit(),
        query.getOffset(),
        outputs);
  }

  private void validateRequest(SemanticQuery query) {
    for (String extension : query.getExtensions()) {
      if (!KNOWN_EXTENSIONS.contains(extension)) {
        throw new CompilerFailure(
            "E_INVALID_QUERY", "Unknown extension " + extension, "extensions", null);
      }
    }
    if (query.getLimit() != null && query.getLimit() < 0) {
      throw new CompilerFailure("E_INVALID_QUERY", "Limit must be nonnegative", "limit", null);
    }
    if (query.getOffset() != null && query.getOffset() < 0) {
      throw new CompilerFailure("E_INVALID_QUERY", "Offset must be nonnegative", "offset", null);
    }
    for (SemanticQuery.Metric metric : query.getMetrics()) {
      if (metric == null
          || blank(metric.getMetric())
          || (metric.getAlias() != null && !Identifiers.validAlias(metric.getAlias()))) {
        throw new CompilerFailure(
            "E_INVALID_QUERY",
            "A metric requires a reference and a valid alias when supplied",
            "metrics",
            null);
      }
    }
    for (SortKey sort : query.getOrderBy()) {
      if (sort == null
          || blank(sort.getOutput())
          || (sort.getDirection() != null
              && !"ASC".equalsIgnoreCase(sort.getDirection())
              && !"DESC".equalsIgnoreCase(sort.getDirection()))
          || (sort.getNulls() != null
              && !"FIRST".equalsIgnoreCase(sort.getNulls())
              && !"LAST".equalsIgnoreCase(sort.getNulls()))) {
        throw new CompilerFailure(
            "E_INVALID_QUERY", "Invalid sort key or ordering", "order_by", null);
      }
    }
    for (SemanticQuery.Dimension dimension : query.getDimensions()) {
      if (dimension == null
          || (dimension.getField() != null && blank(dimension.getField()))
          || (dimension.getExpression() != null && blank(dimension.getExpression()))
          || (dimension.getAlias() != null && !Identifiers.validAlias(dimension.getAlias()))) {
        throw new CompilerFailure(
            "E_INVALID_QUERY", "Invalid dimension selection", "dimensions", null);
      }
      boolean hasField = dimension.getField() != null;
      boolean hasExpression = dimension.getExpression() != null;
      if (hasField == hasExpression) {
        throw new CompilerFailure(
            "E_INVALID_QUERY",
            "A dimension needs exactly one of field or expression",
            "dimensions",
            null);
      }
      if (hasExpression
          && query.getExtensions().contains("dimension-expressions")
          && dimension.getAlias() == null) {
        throw new CompilerFailure(
            "E_INVALID_QUERY", "A dimension expression needs an alias", "dimensions", null);
      }
      for (String name : dimension.getUsing()) {
        requireRelationship(name, "dimensions");
      }
    }
    for (String name : query.getFilterUsing()) {
      requireRelationship(name, "filter_using");
    }
    for (String name : query.getInnerJoin()) {
      requireRelationship(name, "inner_join");
    }
  }

  private void checkReachability(
      List<SemanticQuery.Dimension> selections,
      List<DimensionValue> dimensions,
      Map<String, List<String>> metricHomes) {
    CompilerFailure partial = null;
    for (int i = 0; i < dimensions.size(); i++) {
      DimensionValue dimension = dimensions.get(i);
      int reachable = 0;
      String missingMetric = null;
      String missingHome = null;
      String missingDataset = null;
      for (Map.Entry<String, List<String>> metric : metricHomes.entrySet()) {
        String unreachableFrom = null;
        String unreachable = null;
        for (String home : metric.getValue()) {
          for (String dataset : dimension.getExpression().getDatasets()) {
            if (!home.equals(dataset) && !paths.reaches(home, dataset)) {
              unreachableFrom = home;
              unreachable = dataset;
              break;
            }
          }
          if (unreachable != null) {
            break;
          }
        }
        if (unreachable == null) {
          reachable++;
        } else if (missingMetric == null) {
          missingMetric = metric.getKey();
          missingHome = unreachableFrom;
          missingDataset = unreachable;
        }
      }
      if (reachable == 0) {
        // The output name can be a generated key, so show the dimension as requested.
        SemanticQuery.Dimension selection = selections.get(i);
        String requested =
            selection.getField() == null ? selection.getAlias() : selection.getField();
        throw noPath(missingMetric, requested, missingHome, missingDataset);
      }
      if (reachable < metricHomes.size() && partial == null) {
        partial =
            new CompilerFailure(
                "E_PARTIAL_DIMENSION_REACHABILITY",
                "Metric "
                    + missingMetric
                    + " cannot reach "
                    + missingDataset
                    + " for dimension "
                    + dimension.getOutput(),
                "dimensions",
                missingMetric);
      }
    }
    if (partial != null) {
      throw partial;
    }
  }

  private CompilerFailure noPath(String metric, String dimension, String home, String dataset) {
    Relationship reverse = paths.lastReverseStep(home, dataset);
    String reason =
        reverse == null
            ? "no relationship path between " + home + " and " + dataset + "."
            : "joining "
                + reverse.to()
                + " to "
                + reverse.from()
                + " through "
                + reverse.name()
                + " could double count. Use a metric on "
                + reverse.from()
                + " or another dimension.";
    return new CompilerFailure(
        "E_NO_PATH",
        "Cannot group " + metric + " by " + dimension + ": " + reason,
        "dimensions",
        metric);
  }

  private List<String> anchors(Set<String> dimDatasets) {
    List<String> anchors = new ArrayList<>();
    for (String candidate : dimDatasets) {
      boolean reachesAll = true;
      for (String other : dimDatasets) {
        if (!candidate.equals(other) && !paths.reaches(candidate, other)) {
          reachesAll = false;
          break;
        }
      }
      if (reachesAll) {
        anchors.add(candidate);
      }
    }
    return anchors;
  }

  private void validateReachableSelector(
      String home, Set<String> targets, List<String> using, String location) {
    for (String dataset : targets) {
      if (!home.equals(dataset) && paths.reaches(home, dataset)) {
        paths.requirePath(home, dataset, using, location);
      }
    }
  }

  private void checkFilterReachability(BoundExpression filter, String home, String member) {
    for (String dataset : filter.getDatasets()) {
      if (!dataset.equals(home) && !paths.reaches(home, dataset)) {
        throw new CompilerFailure(
            "E_UNSUPPORTED_FILTER_PATH",
            member + " cannot reach filter dataset " + dataset,
            "filter",
            member);
      }
    }
  }

  private BoundExpression bindDimension(
      SemanticQuery.Dimension dimension, SemanticQuery query, Set<String> targets) {
    String field = dimension.getField();
    if (field == null) {
      if (!query.getExtensions().contains("dimension-expressions")) {
        throw new CompilerFailure(
            "E_NAME_NOT_FOUND",
            "Dimension expressions need the dimension-expressions extension",
            "dimensions",
            null);
      }
      return binder.bindQueryExpression(
          dimension.getExpression(), "dimensions", false, dimension.getAlias(), targets);
    }
    MemberReference reference = new MemberReference(field);
    if (reference.metric(index) != null) {
      throw new CompilerFailure(
          "E_METRIC_IN_DIMENSIONS", "Dimension names metric " + field, "dimensions", field);
    }
    String dataset = reference.dataset(index);
    if (dataset == null) {
      throw new CompilerFailure(
          "E_NAME_NOT_FOUND", "Expected dataset.field: " + field, "dimensions", field);
    }
    if (index.field(dataset, reference.member()) != null) {
      targets.add(dataset);
    }
    return binder.bindField(dataset, reference.member(), "dimensions");
  }

  private BoundMetric bindMetric(String ref, @Nullable Set<String> selectorHomes) {
    MemberReference reference = new MemberReference(ref);
    Member metric = reference.metric(index);
    if (metric == null) {
      if (reference.field(index) != null) {
        throw new CompilerFailure(
            "E_FIELD_IN_METRICS", "Metric entry names field " + ref, "metrics", ref);
      }
      throw new CompilerFailure("E_NAME_NOT_FOUND", "Unknown metric " + ref, "metrics", ref);
    }
    String home = reference.dataset(index);
    return new BoundMetric(
        metric, home, binder.bindMetric(metric, ref, home, "metrics", selectorHomes));
  }

  private BoundExpression boundAggregate(SqlNode aggregate) {
    return new BoundExpression(aggregate, aggregate, binder.referencedDatasets(aggregate));
  }

  private Branch planBranch(
      String home,
      SemanticQuery query,
      List<DimensionValue> dimensions,
      @Nullable BoundExpression filter,
      List<Component> components,
      boolean anchor) {
    BranchPaths selected = new BranchPaths(home, index, paths);
    BindingErrors routeErrors = new BindingErrors();
    for (int i = 0; i < dimensions.size(); i++) {
      DimensionValue dimension = dimensions.get(i);
      List<String> using = query.getDimensions().get(i).getUsing();
      routeErrors.check(
          () -> selected.select(dimension.getExpression(), using, dimension.getOutput()));
    }
    if (filter != null) {
      routeErrors.check(() -> selected.select(filter, query.getFilterUsing(), null));
    }
    routeErrors.throwIfPresent();
    Set<String> innerJoins = new LinkedHashSet<>();
    for (String relationship : query.getInnerJoin()) {
      innerJoins.add(index.queryRelationship(relationship));
    }
    selected.prepareFields(innerJoins, binder);
    List<DimensionValue> bound = new ArrayList<>();
    for (int i = 0; i < dimensions.size(); i++) {
      DimensionValue dimension = dimensions.get(i);
      String output = dimension.getOutput();
      boolean named = query.getDimensions().get(i).getField() != null;
      bound.add(
          new DimensionValue(
              output, selected.bind(dimension.getExpression(), output, named, binder)));
    }
    BoundExpression predicate = filter == null ? null : selected.bind(filter, null, false, binder);
    return new Branch(
        home,
        selected.joins(),
        selected.keys(query, bound, predicate),
        predicate,
        components,
        bound,
        anchor,
        binder.supportsNative(Dialect.SqlFeature.LATERAL_SUBQUERY));
  }

  private List<String> combineKeys(List<DimensionValue> dimValues) {
    List<String> names = new ArrayList<>();
    for (DimensionValue dimension : dimValues) {
      names.add(dimension.getOutput());
    }
    return names;
  }

  private List<SortKey> resolveSorts(SemanticQuery query, OutputNames outputs) {
    List<SortKey> sorts = new ArrayList<>();
    for (SortKey key : query.getOrderBy()) {
      String output = outputs.resolve(key.getOutput());
      if (output == null) {
        throw new CompilerFailure(
            "E_INVALID_QUERY",
            "Sort key " + key.getOutput() + " is not an output name",
            "order_by",
            null);
      }
      sorts.add(new SortKey(output, key.getDirection(), key.getNulls()));
    }
    if (query.getLimit() == null && query.getOffset() == null) {
      return sorts;
    }
    for (int i = 0; i < query.getDimensions().size(); i++) {
      String output = outputs.keys().get(i);
      boolean present = false;
      for (SortKey key : sorts) {
        if (key.getOutput().equals(output)) {
          present = true;
        }
      }
      if (!present) {
        sorts.add(new SortKey(output, "ASC", null));
      }
    }
    return sorts;
  }

  private void requireRelationship(String name, String location) {
    if (index.queryRelationship(name) == null) {
      throw new CompilerFailure("E_INVALID_QUERY", "Unknown relationship " + name, location, null);
    }
  }

  private static boolean blank(@Nullable String value) {
    return value == null || value.trim().isEmpty();
  }

  private static String metricOutput(SemanticQuery.Metric metric) {
    return metric.getAlias() == null
        ? new MemberReference(metric.getMetric()).outputIdentifier()
        : metric.getAlias();
  }

  private static String dimensionOutput(SemanticQuery.Dimension dimension) {
    if (dimension.getAlias() != null) {
      return dimension.getAlias();
    }
    if (dimension.getField() != null) {
      return new MemberReference(dimension.getField()).outputIdentifier();
    }
    return dimension.getAlias();
  }

  private static final class BoundMetric {
    private final Member member;
    @Nullable private final String home;
    private final BoundExpression expression;

    private BoundMetric(Member member, @Nullable String home, BoundExpression expression) {
      this.member = member;
      this.home = home;
      this.expression = expression;
    }
  }
}
