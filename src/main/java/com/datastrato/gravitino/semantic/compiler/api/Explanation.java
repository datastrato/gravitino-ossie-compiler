/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

/** The Semantic IR tree using model names; it does not imply SQL can be rendered or executed. */
public final class Explanation {
  private final String model;
  private final ExplainNode plan;

  /**
   * Creates a semantic plan explanation.
   *
   * @param model model name
   * @param plan root operator; follow its inputs toward the branch datasets
   */
  public Explanation(String model, ExplainNode plan) {
    this.model = model;
    this.plan = plan;
  }

  /**
   * @return model name
   */
  public String getModel() {
    return model;
  }

  /**
   * @return root of the Semantic IR tree
   */
  public ExplainNode getPlan() {
    return plan;
  }
}
