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
  private final Map<String, String> datasetSpellings = new LinkedHashMap<>();
  private final Map<String, String> relationshipSpellings = new LinkedHashMap<>();
  private final Map<String, String> metricSpellings = new LinkedHashMap<>();
  private final Map<String, String> sources = new LinkedHashMap<>();
  private final Map<String, Dataset> datasets = new LinkedHashMap<>();
  private final Map<String, Map<String, Member>> fields = new LinkedHashMap<>();
  private final Map<String, Map<String, Member>> datasetMetrics = new LinkedHashMap<>();
  private final Map<String, Member> modelMetrics = new LinkedHashMap<>();
  private final Map<String, Relationship> relationships = new LinkedHashMap<>();
  private final Map<String, List<Relationship>> outgoing = new LinkedHashMap<>();
  private final Map<String, List<Relationship>> incoming = new LinkedHashMap<>();

  /**
   * Indexes a model and reports malformed references as {@code E_INVALID_MODEL}.
   *
   * @param model loaded model snapshot
   */
  public ModelIndex(OssieModel model) {
    this.model = model;
    build();
    indexSpellings(datasets, datasetSpellings);
    indexSpellings(relationships, relationshipSpellings);
    indexSpellings(modelMetrics, metricSpellings);
  }

  /**
   * @return the source names and inline SQL indexed when the model was loaded
   */
  public Map<String, String> sources() {
    return Collections.unmodifiableMap(sources);
  }

  private void build() {
    List<Dataset> declaredDatasets = model.datasets();
    for (int i = 0; i < declaredDatasets.size(); i++) {
      Dataset dataset = declaredDatasets.get(i);
      String datasetPath = "$.datasets[" + i + "]";
      if (datasets.put(dataset.name(), dataset) != null) {
        throw duplicate("dataset", dataset.name(), datasetPath);
      }
      sources.put(dataset.name(), dataset.source());
      Map<String, Member> fieldsByName = new LinkedHashMap<>();
      List<Member> declaredFields = dataset.fields();
      for (int j = 0; j < declaredFields.size(); j++) {
        Member field = declaredFields.get(j);
        if (fieldsByName.put(Identifiers.normalize(field.name()), field) != null) {
          throw duplicate(
              "field", dataset.name() + "." + field.name(), datasetPath + ".fields[" + j + "]");
        }
      }
      fields.put(dataset.name(), fieldsByName);
      Map<String, Member> metricsByName = new LinkedHashMap<>();
      List<Member> declaredMetrics = dataset.metrics();
      for (int j = 0; j < declaredMetrics.size(); j++) {
        Member metric = declaredMetrics.get(j);
        String name = Identifiers.normalize(metric.name());
        if (fieldsByName.containsKey(name) || metricsByName.put(name, metric) != null) {
          throw duplicate(
              "member", dataset.name() + "." + metric.name(), datasetPath + ".metrics[" + j + "]");
        }
      }
      datasetMetrics.put(dataset.name(), metricsByName);
    }
    List<Relationship> declaredRelationships = model.relationships();
    for (int i = 0; i < declaredRelationships.size(); i++) {
      Relationship relationship = declaredRelationships.get(i);
      if (relationships.put(relationship.name(), relationship) != null) {
        throw duplicate("relationship", relationship.name(), "$.relationships[" + i + "]");
      }
      outgoing.computeIfAbsent(relationship.from(), name -> new ArrayList<>()).add(relationship);
      incoming.computeIfAbsent(relationship.to(), name -> new ArrayList<>()).add(relationship);
    }
    List<Member> declaredMetrics = model.metrics();
    for (int i = 0; i < declaredMetrics.size(); i++) {
      Member metric = declaredMetrics.get(i);
      if (modelMetrics.put(metric.name(), metric) != null) {
        throw duplicate("metric", metric.name(), "$.metrics[" + i + "]");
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
   * @param dataset dataset name as declared in the model
   * @param name field identifier to resolve within the dataset
   * @return field, or null
   */
  @Nullable
  public Member field(String dataset, String name) {
    return datasetMember(fields, dataset, name);
  }

  /**
   * Looks up a dataset-scoped metric.
   *
   * @param dataset dataset name as declared in the model
   * @param name metric identifier to resolve within the dataset
   * @return metric, or null
   */
  @Nullable
  public Member datasetMetric(String dataset, String name) {
    return datasetMember(datasetMetrics, dataset, name);
  }

  @Nullable
  private static Member datasetMember(
      Map<String, Map<String, Member>> members, String dataset, String name) {
    Map<String, Member> byName = members.get(dataset);
    return byName == null || name == null ? null : byName.get(Identifiers.normalize(name));
  }

  /**
   * Looks up a model-scoped metric.
   *
   * @param name model metric name
   * @return metric, or null
   */
  @Nullable
  public Member metric(String name) {
    return modelMetrics.get(name);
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

  /**
   * @param dataset model dataset name
   * @return relationships whose one side is the dataset, in model order
   */
  public List<Relationship> incoming(String dataset) {
    return Collections.unmodifiableList(incoming.getOrDefault(dataset, ImmutableList.of()));
  }

  // Declarations and relationship endpoints retain their exact spelling. Query names also
  // have a folded index; an exact spelling can disambiguate case-distinct declarations.
  private static void indexSpellings(Map<String, ?> declarations, Map<String, String> index) {
    for (String name : declarations.keySet()) {
      String key = Identifiers.normalize(name);
      index.put(key, index.containsKey(key) ? null : name);
    }
  }

  @Nullable
  private static String resolveName(String ref, Map<String, ?> exact, Map<String, String> folded) {
    if (exact.containsKey(ref)) {
      return ref;
    }
    String key = Identifiers.normalize(ref);
    // A literal dot in a declared name requires delimiters to identify one member.
    if (ref.startsWith("\"")
        && (folded.containsKey(key) || key.indexOf('.') >= 0)
        && exact.containsKey(key)) {
      return key;
    }
    return folded.get(key);
  }

  /**
   * Resolves a dataset reference in a query to its declared spelling.
   *
   * @param ref identifier as written in the query
   * @return the declared dataset name, or null
   */
  @Nullable
  public String queryDataset(String ref) {
    return resolveName(ref, datasets, datasetSpellings);
  }

  /**
   * Resolves a relationship selector to its declared spelling.
   *
   * @param ref identifier as written in the query
   * @return the declared relationship name, or null
   */
  @Nullable
  public String queryRelationship(String ref) {
    return ref == null ? null : resolveName(ref, relationships, relationshipSpellings);
  }

  /**
   * Resolves a model-scoped metric reference in a query.
   *
   * @param ref identifier as written in the query
   * @return the metric declaration, or null
   */
  @Nullable
  public Member queryMetric(String ref) {
    return modelMetrics.get(resolveName(ref, modelMetrics, metricSpellings));
  }

  private static CompilerFailure duplicate(String kind, String member, String declarationPath) {
    return new CompilerFailure(
        "E_INVALID_MODEL", "Duplicate " + kind + " " + member, declarationPath + ".name", member);
  }
}
