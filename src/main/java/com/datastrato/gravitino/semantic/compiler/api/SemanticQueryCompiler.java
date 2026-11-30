/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import java.util.Collections;
import java.util.List;

/** An embeddable compiler with no file, network, authentication or execution responsibilities. */
public interface SemanticQueryCompiler {
  /**
   * Compiles one request to a complete SQL statement.
   *
   * @param model loaded model snapshot
   * @param query query inputs
   * @param dialect target dialect
   * @return SQL or diagnostics, never both
   */
  Result<String> compile(OssieModel model, SemanticQuery query, String dialect);
  /**
   * Plans a request without generating SQL.
   *
   * @param model loaded model snapshot
   * @param query query inputs
   * @param dialect target dialect
   * @return model-level plan description or diagnostics
   */
  Result<Explanation> explain(OssieModel model, SemanticQuery query, String dialect);
  /**
   * Discovers fields usable as dimensions for a metric, using the same path rules as compilation.
   *
   * @param model loaded model snapshot
   * @param metric model metric reference
   * @return candidates in model order, or diagnostics
   */
  default Result<List<DimensionCandidate>> listDimensions(OssieModel model, String metric) {
    return listDimensions(model, Collections.singletonList(metric));
  }

  /**
   * Discovers the shared, compilable grouping fields of all the supplied metrics.
   *
   * @param model model snapshot
   * @param metrics nonempty list of metrics
   * @return shared dimensions or a diagnostic
   */
  Result<List<DimensionCandidate>> listDimensions(OssieModel model, List<String> metrics);

  /**
   * Lists the dialects initialized for this compiler instance without rediscovering plugins.
   *
   * @return immutable alphabetically ordered uppercase dialect names, or an empty list
   */
  List<String> listDialects();
}
