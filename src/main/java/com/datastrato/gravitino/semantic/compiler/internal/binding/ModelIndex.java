/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.binding;

import com.datastrato.gravitino.semantic.compiler.api.OssieModel;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Dataset;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Member;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Relationship;
import com.datastrato.gravitino.semantic.compiler.internal.CompilerFailure;
import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;

/** Indexed view of a model snapshot: datasets, fields, relationships, and metrics by name. */
public final class ModelIndex {
  private final OssieModel model;
  private final Map<String, String> sources = new LinkedHashMap<>();
  private final Map<String, Dataset> datasets = new LinkedHashMap<>();
  private final Map<String, Map<String, Member>> fields = new LinkedHashMap<>();
  private final Map<String, Member> metrics = new LinkedHashMap<>();
  private final Map<String, Relationship> relationships = new LinkedHashMap<>();
  private final Map<String, List<Relationship>> outgoing = new LinkedHashMap<>();

  /**
   * Indexes a model and reports malformed references as {@code E_INVALID_MODEL}.
   *
   * @param model loaded model snapshot
   */
  public ModelIndex(OssieModel model) {
    this.model = model;
    build();
  }

  /**
   * @return the source names and inline SQL indexed when the model was loaded
   */
  public Map<String, String> sources() {
    return Collections.unmodifiableMap(sources);
  }

  private void build() {
    for (Dataset dataset : model.datasets()) {
      if (datasets.put(dataset.name(), dataset) != null) {
        fail("Duplicate dataset " + dataset.name(), dataset.name());
      }
      sources.put(dataset.name(), dataset.source());
      Map<String, Member> byName = new LinkedHashMap<>();
      for (Member field : dataset.fields()) {
        if (byName.put(field.name(), field) != null) {
          fail(
              "Duplicate field " + dataset.name() + "." + field.name(),
              dataset.name() + "." + field.name());
        }
      }
      fields.put(dataset.name(), byName);
      for (Member metric : dataset.metrics()) {
        if (byName.containsKey(metric.name())
            || metrics.put(dataset.name() + "." + metric.name(), metric) != null) {
          fail(
              "Duplicate member " + dataset.name() + "." + metric.name(),
              dataset.name() + "." + metric.name());
        }
      }
      for (String key : dataset.primaryKey()) {
        requireField(dataset.name(), key);
      }
      for (List<String> key : dataset.uniqueKeys()) {
        for (String part : key) {
          requireField(dataset.name(), part);
        }
      }
    }
    for (Relationship relationship : model.relationships()) {
      if (relationships.put(relationship.name(), relationship) != null) {
        fail("Duplicate relationship " + relationship.name(), relationship.name());
      }
      requireDataset(relationship.from(), "relationship " + relationship.name());
      requireDataset(relationship.to(), "relationship " + relationship.name());
      for (String key : relationship.fromColumns()) {
        requireField(relationship.from(), key);
      }
      for (String key : relationship.toColumns()) {
        requireField(relationship.to(), key);
      }
      outgoing.computeIfAbsent(relationship.from(), name -> new ArrayList<>()).add(relationship);
    }
    for (Member metric : model.metrics()) {
      if (metrics.put(metric.name(), metric) != null) {
        fail("Duplicate metric " + metric.name(), metric.name());
      }
    }
  }

  /**
   * @return the model snapshot
   */
  public OssieModel model() {
    return model;
  }

  /**
   * @return dataset names in model order
   */
  public List<String> datasetNames() {
    return new ArrayList<>(datasets.keySet());
  }

  /**
   * Looks up a dataset.
   *
   * @param name model dataset name
   * @return dataset, or null
   */
  @Nullable
  public Dataset dataset(String name) {
    return datasets.get(name);
  }

  /**
   * Looks up a field.
   *
   * @param dataset model dataset name
   * @param name model field name
   * @return field, or null
   */
  @Nullable
  public Member field(String dataset, String name) {
    Map<String, Member> byName = fields.get(dataset);
    return byName == null ? null : byName.get(name);
  }

  /**
   * Looks up a model-scoped metric.
   *
   * @param name model metric name
   * @return metric, or null
   */
  @Nullable
  public Member metric(String name) {
    return metrics.get(name);
  }

  /**
   * Looks up a declared relationship.
   *
   * @param name relationship name
   * @return relationship, or null
   */
  @Nullable
  public Relationship relationship(String name) {
    return relationships.get(name);
  }

  /**
   * @param dataset model dataset name
   * @return relationships whose many side is the dataset, in model order
   */
  public List<Relationship> outgoing(String dataset) {
    return Collections.unmodifiableList(outgoing.getOrDefault(dataset, ImmutableList.of()));
  }

  private void requireField(String dataset, String name) {
    if (field(dataset, name) == null) {
      fail("Unknown key field " + dataset + "." + name, dataset + "." + name);
    }
  }

  private void requireDataset(String name, String context) {
    if (!datasets.containsKey(name)) {
      fail(context + " references unknown dataset " + name, name);
    }
  }

  private static void fail(String message, String member) {
    throw new CompilerFailure("E_INVALID_MODEL", message, "model", member);
  }
}
