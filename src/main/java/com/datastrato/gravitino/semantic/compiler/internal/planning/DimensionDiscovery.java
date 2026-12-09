/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.planning;

import com.datastrato.gravitino.semantic.compiler.api.DimensionCandidate;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Dataset;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Member;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Relationship;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery;
import com.datastrato.gravitino.semantic.compiler.internal.CompilerFailure;
import com.datastrato.gravitino.semantic.compiler.internal.binding.ExpressionBinder;
import com.datastrato.gravitino.semantic.compiler.internal.binding.MemberReference;
import com.datastrato.gravitino.semantic.compiler.internal.binding.ModelIndex;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/** Computes dimension choices that resolve for every requested metric home. */
public final class DimensionDiscovery {
  private final ModelIndex model;
  private final ExpressionBinder binder;
  private final PathFinder paths;

  /**
   * Creates a discovery operation, sharing binding and path selection with compilation.
   *
   * @param model indexed Ossie model
   * @param binder expression binder for the target dialect
   * @param paths shared relationship search for this request
   */
  public DimensionDiscovery(ModelIndex model, ExpressionBinder binder, PathFinder paths) {
    this.model = model;
    this.binder = binder;
    this.paths = paths;
  }

  /**
   * Returns fields with usable paths for all metrics.
   *
   * @param metrics requested metric names
   * @return dimensions usable by every metric
   */
  public List<DimensionCandidate> discover(List<String> metrics) {
    if (metrics == null || metrics.isEmpty()) {
      throw new CompilerFailure("E_INVALID_QUERY", "Supply at least one metric", "metrics", null);
    }
    List<SemanticQuery.Metric> selected = new ArrayList<>();
    for (String name : new LinkedHashSet<>(metrics)) {
      if (name == null || new MemberReference(name).metric(model) == null) {
        throw new CompilerFailure("E_NAME_NOT_FOUND", "Unknown metric " + name, "metrics", name);
      }
      selected.add(new SemanticQuery.Metric(name, "metric_" + selected.size()));
    }
    SemanticQuery query =
        new SemanticQuery(null, selected, null, null, null, null, null, null, null);
    SemanticPlan plan = new Planner(model, binder, paths).plan(query);
    Set<String> selectedHomes = new LinkedHashSet<>();
    for (SemanticPlan.Branch branch : plan.getBranches()) {
      selectedHomes.add(branch.getHomeDataset());
    }
    List<String> homes = model.datasetNames();
    homes.retainAll(selectedHomes);
    List<DimensionCandidate> result = new ArrayList<>();
    for (String name : model.datasetNames()) {
      List<List<String>> choices = choices(homes, name);
      if (choices == null) {
        continue;
      }
      Dataset dataset = model.dataset(name);
      for (Member field : dataset.fields()) {
        if (binds(name, field.name())) {
          result.add(new DimensionCandidate(name, field, choices));
        }
      }
    }
    return result;
  }

  @Nullable
  private List<List<String>> choices(List<String> homes, String target) {
    for (String home : homes) {
      if (!paths.reaches(home, target)) {
        return null;
      }
    }
    List<List<List<Relationship>>> routes = new ArrayList<>();
    boolean ambiguous = false;
    for (String home : homes) {
      if (!home.equals(target)) {
        List<List<Relationship>> alternatives = paths.candidates(home, target);
        routes.add(alternatives);
        ambiguous |= alternatives.size() > 1;
      }
    }
    if (!ambiguous) {
      for (List<List<Relationship>> alternatives : routes) {
        if (!usable(alternatives.get(0))) {
          return null;
        }
      }
      return Collections.emptyList();
    }
    Set<List<String>> selectors = new LinkedHashSet<>();
    for (List<Relationship> path : routes.get(0)) {
      List<String> names = new ArrayList<>();
      for (Relationship step : path) {
        names.add(step.name());
      }
      if (routes.size() == 1) {
        selectors.add(names);
      } else {
        // A shared selector must be an ordered subsequence of one first-home path.
        List<List<String>> prefixes = new ArrayList<>();
        prefixes.add(Collections.emptyList());
        for (String name : names) {
          int size = prefixes.size();
          for (int i = 0; i < size; i++) {
            paths.charge(path.get(0).from(), target);
            List<String> prefix = new ArrayList<>(prefixes.get(i));
            prefix.add(name);
            prefixes.add(prefix);
            selectors.add(prefix);
          }
        }
      }
    }
    Map<List<List<Relationship>>, List<String>> combinations = new LinkedHashMap<>();
    for (List<String> selector : selectors) {
      List<List<Relationship>> selected = new ArrayList<>();
      for (List<List<Relationship>> alternatives : routes) {
        List<Relationship> one = null;
        for (List<Relationship> path : alternatives) {
          if (paths.matches(path, selector, path.get(0).from(), target)) {
            if (one != null) {
              one = null;
              break;
            }
            one = path;
          }
        }
        if (one == null || !usable(one)) {
          break;
        }
        selected.add(one);
      }
      if (selected.size() == routes.size()) {
        combinations.putIfAbsent(selected, selector);
      }
    }
    return combinations.isEmpty() ? null : new ArrayList<>(combinations.values());
  }

  private boolean usable(List<Relationship> path) {
    for (Relationship step : path) {
      for (String field : step.fromColumns()) {
        if (!binds(step.from(), field)) {
          return false;
        }
      }
      for (String field : step.toColumns()) {
        if (!binds(step.to(), field)) {
          return false;
        }
      }
    }
    return true;
  }

  private boolean binds(String dataset, String field) {
    try {
      binder.bindSource(dataset);
      binder.bindField(dataset, field, "dimensions");
      return true;
    } catch (CompilerFailure invalidField) {
      return false;
    }
  }
}
