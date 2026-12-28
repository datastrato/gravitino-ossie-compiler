/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.planning;

import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Relationship;
import com.datastrato.gravitino.semantic.compiler.internal.CompilerFailure;
import com.datastrato.gravitino.semantic.compiler.internal.binding.ModelIndex;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;

/** Resolves forward relationships within one operation's shared search budget. */
public final class PathFinder {
  /** Maximum examined relationship steps per operation in this release. */
  public static final int DEFAULT_BUDGET = 10000;

  private final ModelIndex index;
  private final Map<List<String>, List<Relationship>> selected = new LinkedHashMap<>();
  private final Map<String, Set<String>> reachable = new LinkedHashMap<>();
  private int remaining;

  /**
   * Creates a search with the release default.
   *
   * @param index indexed datasets and relationships
   */
  public PathFinder(ModelIndex index) {
    this(index, DEFAULT_BUDGET);
  }

  /**
   * Creates a search with a specified number of relationship steps.
   *
   * @param index indexed datasets and relationships
   * @param budget maximum examined relationship steps
   */
  public PathFinder(ModelIndex index, int budget) {
    this.index = index;
    this.remaining = budget;
  }

  /**
   * Finds reachable datasets with one graph traversal per home.
   *
   * @param from starting dataset
   * @param to target dataset
   * @return whether a forward path exists
   */
  public boolean reaches(String from, String to) {
    Set<String> visited = reachable.get(from);
    if (visited == null) {
      visited = new LinkedHashSet<>();
      visited.add(from);
      Deque<String> queue = new ArrayDeque<>();
      queue.add(from);
      while (!queue.isEmpty()) {
        for (Relationship step : index.outgoing(queue.remove())) {
          charge(from, to);
          if (visited.add(step.to())) {
            queue.add(step.to());
          }
        }
      }
      reachable.put(from, visited);
    }
    return visited.contains(to);
  }

  /**
   * Explains why a dataset that {@link #reaches} rejected is unreachable. Among the connections
   * that ignore relationship direction, it follows one with the fewest one-to-many steps. The last
   * such step is returned because its many side reaches the target through forward steps only.
   *
   * <p>The search visits each dataset once and does not use the budget, so a completed
   * reachability check never turns into a search limit error.
   *
   * @param from starting dataset
   * @param to target dataset without a forward path from the start
   * @return the relationship crossed from its one side to its many side, or null when no
   *     relationships connect the datasets
   */
  @Nullable
  public Relationship lastReverseStep(String from, String to) {
    Map<String, Relationship> lastReverse = new LinkedHashMap<>();
    lastReverse.put(from, null);
    List<String> layer = new ArrayList<>();
    layer.add(from);
    // Every dataset in a layer needs the same number of reverse steps.
    while (!layer.isEmpty()) {
      for (int i = 0; i < layer.size(); i++) {
        String dataset = layer.get(i);
        for (Relationship step : index.outgoing(dataset)) {
          if (!lastReverse.containsKey(step.to())) {
            lastReverse.put(step.to(), lastReverse.get(dataset));
            layer.add(step.to());
          }
        }
      }
      if (lastReverse.containsKey(to)) {
        return lastReverse.get(to);
      }
      List<String> next = new ArrayList<>();
      for (String dataset : layer) {
        for (Relationship step : index.incoming(dataset)) {
          if (!lastReverse.containsKey(step.from())) {
            lastReverse.put(step.from(), step);
            next.add(step.from());
          }
        }
      }
      layer = next;
    }
    return null;
  }

  /**
   * Lists all simple paths in declaration order for discovery.
   *
   * @param from starting dataset
   * @param to target dataset
   * @return candidate forward paths
   */
  public List<List<Relationship>> candidates(String from, String to) {
    return paths(from, to, Collections.emptyList(), Integer.MAX_VALUE);
  }

  /**
   * Selects the unique path matching an ordered sequence of relationship names.
   *
   * @param from starting dataset
   * @param to target dataset
   * @param using ordered relationship selector
   * @param location query or model location used for diagnostics
   * @return the selected forward path
   */
  public List<Relationship> requirePath(
      String from, String to, @Nullable List<String> using, String location) {
    List<String> selector = using == null ? Collections.emptyList() : using;
    List<String> key = new ArrayList<>();
    if (!selector.isEmpty()) {
      key.add(from);
      key.add(to);
      key.addAll(selector);
      List<Relationship> cached = selected.get(key);
      if (cached != null) {
        return cached;
      }
    }
    List<List<Relationship>> found = paths(from, to, selector, 2);
    if (found.isEmpty() || found.size() > 1) {
      String code =
          selector.isEmpty()
              ? (found.isEmpty() ? "E_NO_PATH" : "E_AMBIGUOUS_PATH")
              : "E_INVALID_QUERY";
      throw new CompilerFailure(
          code,
          "Expected one path from "
              + from
              + " to "
              + to
              + " using "
              + selector
              + ", found "
              + (found.size() == 2 ? names(found.get(0)) + " and " + names(found.get(1)) : "none"),
          location,
          null);
    }
    List<Relationship> path = found.get(0);
    if (!selector.isEmpty()) {
      selected.put(key, path);
    }
    return path;
  }

  private static List<String> names(List<Relationship> path) {
    List<String> names = new ArrayList<>();
    for (Relationship relationship : path) {
      names.add(relationship.name());
    }
    return names;
  }

  /**
   * Charges selector generation and matching to the same budget as path enumeration.
   *
   * @param from starting dataset
   * @param to target dataset
   */
  public void charge(String from, String to) {
    if (remaining == 0) {
      throw new CompilerFailure(
          "E_PATH_SEARCH_LIMIT",
          "Could not finish checking paths from "
              + from
              + " to "
              + to
              + ". Retry with a higher path search limit.",
          "relationships",
          from);
    }
    remaining--;
  }

  /**
   * Returns whether the path contains all selector steps in the requested order.
   *
   * @param path candidate relationship path
   * @param selector ordered relationship names supplied by the caller
   * @param from starting dataset
   * @param to target dataset
   * @return whether the path satisfies the selector
   */
  public boolean matches(List<Relationship> path, List<String> selector, String from, String to) {
    int next = 0;
    for (Relationship step : path) {
      if (next == selector.size()) {
        break;
      }
      charge(from, to);
      if (step.name().equals(index.queryRelationship(selector.get(next)))) {
        next++;
      }
    }
    return next == selector.size();
  }

  private List<List<Relationship>> paths(String from, String to, List<String> selector, int limit) {
    List<List<Relationship>> found = new ArrayList<>();
    if (from.equals(to)) {
      if (selector.isEmpty()) {
        found.add(Collections.emptyList());
      }
      return found;
    }
    List<Relationship> path = new ArrayList<>();
    Set<String> visited = new LinkedHashSet<>();
    visited.add(from);
    Deque<Iterator<Relationship>> work = new ArrayDeque<>();
    work.push(index.outgoing(from).iterator());
    while (!work.isEmpty() && found.size() < limit) {
      Iterator<Relationship> choices = work.peek();
      if (!choices.hasNext()) {
        work.pop();
        if (!path.isEmpty()) {
          visited.remove(path.remove(path.size() - 1).to());
        }
        continue;
      }
      Relationship step = choices.next();
      charge(from, to);
      if (visited.contains(step.to())) {
        continue;
      }
      path.add(step);
      if (step.to().equals(to)) {
        if (matches(path, selector, from, to)) {
          found.add(new ArrayList<>(path));
        }
        path.remove(path.size() - 1);
      } else {
        visited.add(step.to());
        work.push(index.outgoing(step.to()).iterator());
      }
    }
    return found;
  }
}
