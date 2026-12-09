/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import java.util.List;

/** An embeddable compiler with no file, network, authentication or execution responsibilities. */
public interface SemanticQueryCompiler {
  /** @return a compiler with the dialects supported by this release */
  static SemanticQueryCompiler create() {
    return new SemanticCompilerImpl();
  }

  /**
   * @param limit maximum relationship-search steps per operation, including discovery
   * @return a compiler configured with this nonnegative search limit
   */
  static SemanticQueryCompiler createWithPathSearchLimit(int limit) {
    return new SemanticCompilerImpl(limit);
  }

  /**
   * Compiles one request to a complete SQL statement.
   *
   * @param model loaded model snapshot
   * @param query query inputs
   * @param dialect target dialect
   * @return SQL or diagnostics, never both
   */
  Result<CompiledQuery> compile(OssieModel model, SemanticQuery query, String dialect);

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
   * Discovers the shared, compilable grouping fields of all the supplied metrics.
   *
   * @param model model snapshot
   * @param metrics nonempty list of metrics
   * @param dialect target dialect for metric and field binding
   * @return shared dimensions or a diagnostic
   */
  Result<List<DimensionCandidate>> listDimensions(
      OssieModel model, List<String> metrics, String dialect);

  /**
   * Lists the dialects initialized for this compiler instance without rediscovering plugins.
   *
   * @return immutable alphabetically ordered uppercase dialect names, or an empty list
   */
  List<String> listDialects();
}
