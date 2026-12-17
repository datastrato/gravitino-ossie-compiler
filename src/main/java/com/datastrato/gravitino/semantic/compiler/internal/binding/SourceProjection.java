/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.binding;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.POS;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder.identifier;

import com.datastrato.gravitino.semantic.compiler.internal.ir.BoundRelation;
import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.DialectException;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteExpressions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.annotation.Nullable;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLambda;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlUtil;
import org.apache.calcite.sql.fun.SqlCase;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.util.SqlShuttle;

/** Evaluates model fields that may vary once on each source row. */
final class SourceProjection {
  private static final String PREFIX = "_ossie_";
  private final String dataset;
  private final Map<String, SqlNode> columns = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
  private final List<SqlNode> projection = new ArrayList<>();
  private final Set<String> guardedSamples = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
  private int fields;
  private boolean required;

  SourceProjection(String dataset) {
    this.dataset = dataset;
  }

  SqlNode column(String name) {
    // Keep physical names in a disjoint namespace even if one matches a generated field name.
    boolean escape = name.regionMatches(true, 0, PREFIX, 0, PREFIX.length());
    String key = escape ? PREFIX + "raw_" + name : name;
    if (!columns.containsKey(key)) {
      SqlNode input = identifier(dataset, name);
      columns.put(key, input);
      projection.add(escape ? aliased(input, key) : input);
      required |= escape;
    }
    return identifier(dataset, key);
  }

  SqlNode bind(SqlNode expression, Dialect dialect) {
    if (dialect.samplesWholeFields()) {
      boolean[] complex = {false};
      expression.accept(
          new SqlShuttle() {
            @Override
            public SqlNode visit(SqlCall call) {
              complex[0] |=
                  samplesInsideLambda(call, dialect)
                      || (dialect.isVolatileFunction(call)
                          && !(call.operandCount() == 0
                              && dialect.isBuiltInScalar(call.getOperator().getNameAsId())));
              return super.visit(call);
            }
          });
      if (complex[0]) {
        SqlIdentifier sample = field(expression);
        guardedSamples.add(sample.names.get(1));
        return sample;
      }
    }
    Map<SqlIdentifier, SqlNode> sampled = new IdentityHashMap<>();
    SqlNode value =
        expression.accept(
            new SqlShuttle() {
              @Override
              public SqlNode visit(SqlCall call) {
                if (dialect.isVolatileFunction(call) || samplesInsideLambda(call, dialect)) {
                  // A lambda evaluates on its elements. Keep its enclosing call together.
                  if (call.operandCount() == 0
                      && dialect.isBuiltInScalar(call.getOperator().getNameAsId())) {
                    SqlIdentifier slot = field(call);
                    sampled.put(slot, slot);
                    return slot;
                  }
                  // A bound or lambda can fail on rows that a surrounding IF never reads.
                  // A nonnull ROW also distinguishes a successful NULL sample from a failure.
                  SqlNode cached = dialect.tryValue(SqlStdOperatorTable.ROW.createCall(POS, call));
                  SqlIdentifier slot = field(cached);
                  SqlNode read =
                      SqlCase.createSwitched(
                          POS,
                          null,
                          SqlNodeList.of(SqlStdOperatorTable.IS_NULL.createCall(POS, slot)),
                          SqlNodeList.of(sampleError(call, dialect)),
                          SqlStdOperatorTable.ITEM.createCall(
                              POS, slot, SqlLiteral.createExactNumeric("1", POS)));
                  sampled.put(slot, read);
                  return slot;
                }
                return super.visit(call);
              }
            });
    // Only the sample is shared. Error-producing arithmetic and native functions stay
    // under the caller's IF/CASE and on the matched side of an outer join.
    return CalciteExpressions.mapIdentifiers(
        value, id -> sampled.containsKey(id) ? sampled.get(id) : column(id.names.get(1)));
  }

  @Nullable
  SqlNode filterBeforeSamples(SqlNode filter) {
    if (guardedSamples.isEmpty() || !BoundExpression.deterministic(filter)) {
      return null;
    }
    // Translate projected column names back to their inputs, including escaped physical names.
    boolean[] raw = {true};
    SqlNode rewritten =
        CalciteExpressions.mapIdentifiers(
            filter,
            id -> {
              SqlNode input =
                  id.names.size() == 2 && dataset.equals(id.names.get(0))
                      ? columns.get(id.names.get(1))
                      : null;
              raw[0] &= input != null;
              return input == null ? id : input;
            });
    return raw[0] ? rewritten : null;
  }

  void validateRowDiscard(Dialect dialect, @Nullable SqlNode singleSourceFilter) {
    if (guardedSamples.isEmpty()) {
      return;
    }
    // A direct comparison with a non-null literal tests the sample on every input row.
    // For other predicates or a join, a row may be discarded before the sample is read.
    if (guardedSamples.size() == 1
        && singleSourceFilter instanceof SqlCall
        && SqlKind.BINARY_COMPARISON.contains(singleSourceFilter.getKind())) {
      SqlCall comparison = (SqlCall) singleSourceFilter;
      if (comparesSampleWithLiteral(comparison.operand(0), comparison.operand(1))
          || comparesSampleWithLiteral(comparison.operand(1), comparison.operand(0))) {
        return;
      }
    }
    throw guardFailure(dialect);
  }

  private boolean comparesSampleWithLiteral(SqlNode sample, SqlNode literal) {
    return sample instanceof SqlIdentifier
        && isGuardedSample((SqlIdentifier) sample)
        && literal instanceof SqlLiteral
        && !SqlUtil.isNullLiteral(literal, false);
  }

  private boolean isGuardedSample(SqlIdentifier id) {
    return id.names.size() == 2
        && id.names.get(0).equals(dataset)
        && guardedSamples.contains(id.names.get(1));
  }

  void validateGuards(SqlNode expression, Dialect dialect) {
    if (guardedSamples.isEmpty()) {
      return;
    }
    expression.accept(
        new SqlShuttle() {
          private int guards;

          private void inspect(SqlNode node, boolean conditional) {
            if (node == null) {
              return;
            }
            guards += conditional ? 1 : 0;
            node.accept(this);
            guards -= conditional ? 1 : 0;
          }

          @Override
          public SqlNode visit(SqlIdentifier id) {
            if (guards > 0 && isGuardedSample(id)) {
              throw guardFailure(dialect);
            }
            return id;
          }

          @Override
          public SqlNode visit(SqlCall call) {
            if (call instanceof SqlCase) {
              SqlCase choice = (SqlCase) call;
              inspect(choice.getValueOperand(), false);
              for (int i = 0; i < choice.getWhenOperands().size(); i++) {
                inspect(choice.getWhenOperands().get(i), i > 0);
              }
              inspect(choice.getThenOperands(), true);
              inspect(choice.getElseOperand(), true);
            } else {
              String name = call.getOperator().getName().toUpperCase(Locale.ROOT);
              boolean shortCircuit =
                  Arrays.asList("IF", "IFNULL", "NULLIF", "COALESCE", "AND", "OR").contains(name);
              for (int i = 0; i < call.operandCount(); i++) {
                inspect(
                    call.operand(i),
                    "TRY".equals(name)
                        || (call.getKind() == SqlKind.FILTER && i == 0)
                        || (shortCircuit && i > 0));
              }
            }
            return call;
          }
        });
  }

  private DialectException guardFailure(Dialect dialect) {
    return new DialectException(
        "E_SQL_GENERATION",
        dialect.name() + " cannot preserve caller guards around this volatile field",
        "sql",
        null);
  }

  private SqlNode sampleError(SqlCall call, Dialect dialect) {
    List<SqlNode> inputs = new ArrayList<>();
    for (SqlNode input : call.getOperandList()) {
      if (input != null && !(input instanceof SqlLambda) && BoundExpression.deterministic(input)) {
        inputs.add(CalciteExpressions.mapIdentifiers(input, id -> column(id.names.get(1))));
      }
    }
    return dialect.failedSample(call, inputs);
  }

  private static boolean samplesInsideLambda(SqlCall call, Dialect dialect) {
    for (SqlNode argument : call.getOperandList()) {
      if (argument instanceof SqlLambda) {
        boolean[] volatileBody = {false};
        argument.accept(
            new SqlShuttle() {
              @Override
              public SqlNode visit(SqlCall nested) {
                volatileBody[0] |= dialect.isVolatileFunction(nested);
                return super.visit(nested);
              }
            });
        if (volatileBody[0]) {
          return true;
        }
      }
    }
    return false;
  }

  private SqlIdentifier field(SqlNode expression) {
    required = true;
    String key = PREFIX + "field_" + fields++;
    projection.add(aliased(expression, key));
    return identifier(dataset, key);
  }

  SqlNode apply(SqlNode source, @Nullable SqlNode filter) {
    return required
        ? BoundRelation.of(source).as(dataset).select(projection, filter, null, false).sql()
        : source;
  }

  private static SqlNode aliased(SqlNode expression, String name) {
    return SqlStdOperatorTable.AS.createCall(POS, expression, identifier(name));
  }
}
