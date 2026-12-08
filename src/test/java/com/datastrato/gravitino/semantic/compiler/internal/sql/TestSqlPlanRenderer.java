/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.SortKey;
import com.datastrato.gravitino.semantic.compiler.internal.binding.BoundExpression;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.TrinoDialect;
import java.util.List;
import java.util.Set;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.dialect.TrinoSqlDialect;
import org.junit.jupiter.api.Test;

class TestSqlPlanRenderer {

  private static BoundExpression bound(String text) {
    SqlNode node = TrinoDialect.INSTANCE.parseExpression(text, "test");
    return new BoundExpression(node, node, Set.of());
  }

  @Test
  void rendersConstantMetricsOverTheSingleEmptyTuple() {
    SemanticPlan plan =
        new SemanticPlan(
            List.of(),
            List.of(),
            List.of(new SemanticPlan.MetricValue("answer", bound("40 + 2"), "value")),
            List.of(),
            List.of(new SortKey("value", "DESC", "FIRST")),
            1L,
            0L,
            List.of("value"));

    SqlSelect statement = (SqlSelect) new SqlPlanRenderer(TrinoDialect.INSTANCE).render(plan);

    assertNull(statement.getFrom());
    assertEquals(
        "SELECT 40 + 2 AS \"value\"\nORDER BY \"value\" DESC NULLS FIRST\nLIMIT 1;",
        TrinoDialect.INSTANCE.renderQuery(statement));
  }

  @Test
  void userDimensionsCanUseTheBranchDiscriminatorAndCombinedTableNames() {
    List<SemanticPlan.DimensionValue> dims =
        List.of(
            new SemanticPlan.DimensionValue("BRANCH_ID", bound("customers.region")),
            new SemanticPlan.DimensionValue("keys", bound("customers.key_code")));
    SemanticPlan.Branch first =
        lookupBranch("orders", "orders.customer_id = customers.id", dims, "c0");
    SemanticPlan.Branch second =
        lookupBranch("visits", "visits.customer_id = customers.id", dims, "c1");
    SemanticPlan plan =
        new SemanticPlan(
            List.of(first, second),
            List.of("BRANCH_ID", "keys"),
            List.of(
                new SemanticPlan.MetricValue("order_count", bound("c0"), "order_count"),
                new SemanticPlan.MetricValue("visit_count", bound("c1"), "visit_count")),
            List.of(),
            List.of(),
            null,
            null,
            List.of("BRANCH_ID", "keys", "order_count", "visit_count"));

    String sql =
        TrinoDialect.INSTANCE.renderQuery(new SqlPlanRenderer(TrinoDialect.INSTANCE).render(plan));

    assertTrue(sql.startsWith("SELECT \"keys\".\"BRANCH_ID\", \"keys\".\"keys\""), sql);
    assertTrue(sql.contains("0 AS \"branch_id_\""), sql);
    assertTrue(sql.contains("1 AS \"branch_id_\""), sql);
    assertTrue(sql.contains("MAX(\"branch_rows\".\"branch_id_\" = 0)"), sql);
  }

  @Test
  void temporaryLookupNamesMayAlsoBeModelAndOutputNames() {
    List<SemanticPlan.DimensionValue> dims =
        List.of(new SemanticPlan.DimensionValue("_LOOKUP_KEY_0", bound("customers.region")));
    SemanticPlan.Branch branch = lookupBranch("KR", "KR.customer_id = customers.id", dims, "c0");
    SemanticPlan plan =
        new SemanticPlan(
            List.of(branch),
            List.of("_LOOKUP_KEY_0"),
            List.of(new SemanticPlan.MetricValue("orders", bound("c0"), "orders")),
            List.of(),
            List.of(),
            null,
            null,
            List.of("_LOOKUP_KEY_0", "orders"));

    String sql =
        TrinoDialect.INSTANCE.renderQuery(new SqlPlanRenderer(TrinoDialect.INSTANCE).render(plan));

    assertTrue(sql.contains("\"customers\".\"id\" AS \"_lookup_key_1\""), sql);
    assertTrue(
        sql.contains("AS \"kr_\" ON \"KR\".\"customer_id\" = \"kr_\".\"_lookup_key_1\""), sql);
    assertTrue(sql.contains("\"b_KR\".\"_LOOKUP_KEY_0\""), sql);
  }

  private static SemanticPlan.Branch lookupBranch(
      String home,
      String condition,
      List<SemanticPlan.DimensionValue> dimensions,
      String component) {
    return new SemanticPlan.Branch(
        home,
        List.of(
            new SemanticPlan.JoinStep(
                List.of(home + "_to_customers"),
                home,
                "customers",
                "LEFT",
                "customers",
                bound(condition),
                List.of(),
                false)),
        new SemanticPlan.KeyRelation(List.of(home + ".customer_id")),
        null,
        List.of(new SemanticPlan.Component(component, bound("COUNT(*)"))),
        dimensions,
        false);
  }

  @Test
  void combinesGroupedBranchesAndReadsEachDimensionLookupOnce() {
    SemanticPlan.Branch orders =
        new SemanticPlan.Branch(
            "orders",
            List.of(
                new SemanticPlan.JoinStep(
                    List.of("orders_to_customers"),
                    "orders",
                    "customers",
                    "LEFT",
                    "customers",
                    bound("orders.customer_id = customers.id"),
                    List.of("region"),
                    false)),
            new SemanticPlan.KeyRelation(List.of("orders.customer_id")),
            null,
            List.of(new SemanticPlan.Component("total_revenue", bound("SUM(orders.amount)"))),
            List.of(new SemanticPlan.DimensionValue("region", bound("customers.region"))),
            false);
    SemanticPlan.Branch returns =
        new SemanticPlan.Branch(
            "returns",
            List.of(
                new SemanticPlan.JoinStep(
                    List.of("returns_to_customers"),
                    "returns",
                    "customers",
                    "LEFT",
                    "customers",
                    bound("\"returns\".customer_id = customers.id"),
                    List.of("region"),
                    false)),
            new SemanticPlan.KeyRelation(List.of("returns.customer_id")),
            null,
            List.of(new SemanticPlan.Component("total_returns", bound("SUM(\"returns\".amount)"))),
            List.of(new SemanticPlan.DimensionValue("region", bound("customers.region"))),
            false);
    SemanticPlan plan =
        new SemanticPlan(
            List.of(orders, returns),
            List.of("region"),
            List.of(),
            List.of(),
            List.of(),
            null,
            null,
            List.of("region", "total_revenue", "total_returns"));

    String sql =
        CalciteSqlBuilder.render(
            new SqlPlanRenderer(TrinoDialect.INSTANCE).render(plan), TrinoSqlDialect.DEFAULT);

    assertTrue(sql.contains("UNION ALL"), sql);
    assertTrue(sql.contains("GROUP BY"), sql);
    assertTrue(sql.contains("DISTINCT"), sql);
    assertTrue(sql.toLowerCase().contains("left join"), sql.toLowerCase());
  }

  @Test
  void rendersMetricsOnlyBranchesAsCrossJoin() {
    SemanticPlan.Branch orders =
        new SemanticPlan.Branch(
            "orders",
            List.of(),
            null,
            null,
            List.of(new SemanticPlan.Component("total_revenue", bound("SUM(amount)"))),
            List.of(),
            false);
    SemanticPlan.Branch returns =
        new SemanticPlan.Branch(
            "returns",
            List.of(),
            null,
            null,
            List.of(new SemanticPlan.Component("total_returns", bound("SUM(amount)"))),
            List.of(),
            false);
    SemanticPlan plan =
        new SemanticPlan(
            List.of(orders, returns),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            null,
            null,
            List.of("total_revenue", "total_returns"));

    String sql =
        CalciteSqlBuilder.render(
            new SqlPlanRenderer(TrinoDialect.INSTANCE).render(plan), TrinoSqlDialect.DEFAULT);

    assertTrue(sql.toLowerCase().contains("cross join"), sql.toLowerCase());
  }
}
