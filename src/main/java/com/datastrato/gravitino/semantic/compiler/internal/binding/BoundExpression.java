/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.binding;

import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlUnresolvedFunction;
import org.apache.calcite.sql.util.SqlShuttle;

/** Internal expression with resolved model references and expanded physical columns. */
public final class BoundExpression {
  /**
   * @param expression bound expression
   * @return qualified columns in encounter order
   */
  public static Set<List<String>> columns(SqlNode expression) {
    Set<List<String>> columns = new LinkedHashSet<>();
    expression.accept(
        new SqlShuttle() {
          @Override
          public SqlNode visit(SqlIdentifier field) {
            if (field.names.size() == 2) {
              columns.add(field.names);
            }
            return field;
          }
        });
    return columns;
  }

  /**
   * @param node bound expression
   * @return whether this bound expression can be evaluated before deduplication
   */
  public static boolean deterministic(SqlNode node) {
    if (node instanceof SqlIdentifier
        || node instanceof SqlLiteral
        || node instanceof SqlDataTypeSpec) {
      return true;
    }
    if (node instanceof SqlNodeList) {
      // CASE stores its WHEN and THEN expressions in lists.
      return ((SqlNodeList) node).getList().stream().allMatch(BoundExpression::deterministic);
    }
    if (!(node instanceof SqlCall)) {
      return false;
    }
    SqlCall call = (SqlCall) node;
    if (call.getOperator() instanceof SqlUnresolvedFunction) {
      // Calcite parses the SQL special form COALESCE as an unresolved function.
      SqlIdentifier name = ((SqlUnresolvedFunction) call.getOperator()).getNameAsId();
      if (!name.isSimple()
          || name.isComponentQuoted(0)
          || !"COALESCE".equalsIgnoreCase(name.getSimple())) {
        return false;
      }
    }
    if (!call.getOperator().isDeterministic() || call.getOperator().isDynamicFunction()) {
      return false;
    }
    return call.getOperandList().stream().allMatch(arg -> arg == null || deterministic(arg));
  }

  private final SqlNode semantic;
  private final SqlNode physical;
  private final Set<String> datasets;
  @Nullable private final String modelText;

  /**
   * Creates a bound expression.
   *
   * @param semantic expression using canonical model Field names
   * @param physical expression with Field definitions expanded when requested
   * @param datasets normalized names of referenced datasets, in encounter order
   */
  public BoundExpression(SqlNode semantic, SqlNode physical, Set<String> datasets) {
    this(semantic, physical, datasets, null);
  }

  /**
   * @param semantic parsed expression with model references
   * @param physical expression after field expansion
   * @param datasets datasets referenced by the expression
   * @param modelText selected formula or query expression in the target dialect, if supplied
   */
  public BoundExpression(
      SqlNode semantic, SqlNode physical, Set<String> datasets, @Nullable String modelText) {
    this.semantic = semantic;
    this.physical = physical;
    this.datasets = Collections.unmodifiableSet(new LinkedHashSet<>(datasets));
    this.modelText = modelText;
  }

  /**
   * @param rewritten physical expression after planning
   * @return the same logical expression with its new physical representation
   */
  public BoundExpression withPhysical(SqlNode rewritten) {
    return new BoundExpression(semantic, rewritten, datasets, modelText);
  }

  /**
   * @param dialect target dialect for planner-generated expressions
   * @return model-level expression text for Explain
   */
  public String modelText(Dialect dialect) {
    return modelText != null ? modelText : dialect.render(semantic);
  }

  /**
   * @return expression using model Field names
   */
  public SqlNode getSemantic() {
    return semantic;
  }

  /**
   * @return expression with Field definitions expanded when requested
   */
  public SqlNode getPhysical() {
    return physical;
  }

  /**
   * @return referenced dataset names in encounter order
   */
  public Set<String> getDatasets() {
    return datasets;
  }
}
