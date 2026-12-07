/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Member;
import com.google.common.base.Preconditions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.annotation.Nullable;

/** A field the caller can use as a dimension for a metric. */
public final class DimensionCandidate {
  private final String dataset;
  private final Member field;
  private final List<List<String>> paths;

  /**
   * Creates a candidate.
   *
   * @param dataset model dataset name
   * @param field original field
   * @param paths candidate paths to the dataset as relationship-name lists, when several reach it;
   *     empty or null when the path is unique
   */
  public DimensionCandidate(String dataset, Member field, @Nullable List<List<String>> paths) {
    Preconditions.checkArgument(dataset != null, "dataset must not be null");
    Preconditions.checkArgument(field != null, "field must not be null");
    this.dataset = dataset;
    this.field = field;
    List<List<String>> choices = new ArrayList<>();
    if (paths != null) {
      for (List<String> path : paths) {
        Preconditions.checkArgument(path != null, "paths must not contain null");
        choices.add(Collections.unmodifiableList(new ArrayList<>(path)));
      }
    }
    this.paths = Collections.unmodifiableList(choices);
  }

  /**
   * @return model dataset name
   */
  public String getDataset() {
    return dataset;
  }

  /**
   * @return original field with all metadata
   */
  public Member getField() {
    return field;
  }

  /**
   * @return candidate paths as relationship-name lists; empty when the path is unique
   */
  public List<List<String>> getPaths() {
    return paths;
  }
}
