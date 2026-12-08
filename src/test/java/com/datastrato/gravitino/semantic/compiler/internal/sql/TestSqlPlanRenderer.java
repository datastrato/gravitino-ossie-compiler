/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.SortKey;
import com.datastrato.gravitino.semantic.compiler.internal.binding.BoundExpression;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.TrinoDialect;
import io.trino.sql.parser.SqlParser;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.dialect.TrinoSqlDialect;
import org.junit.jupiter.api.Test;

class TestSqlPlanRenderer {

  private static final String NULL_SAFE_REGION_JOIN =
      "customers.region_id IS NOT DISTINCT FROM regions.id";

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
  void rendersTimeZoneConversionInsideAnInlineSource() {
    SemanticPlan.Branch branch =
        new SemanticPlan.Branch(
            "activity",
            List.of(),
            null,
            null,
            List.of(),
            List.of(new SemanticPlan.DimensionValue("utc_ts", bound("activity.utc_ts"))),
            true);
    List<String> outputs = List.of("utc_ts");
    SemanticPlan plan =
        new SemanticPlan(
            List.of(branch), outputs, List.of(), List.of(), List.of(), null, null, outputs);
    String source = "SELECT event_ts AT TIME ZONE 'UTC' AS utc_ts FROM events";
    SqlPlanRenderer renderer =
        new SqlPlanRenderer(TrinoDialect.INSTANCE, Map.of("activity", source));
    String sql = TrinoDialect.INSTANCE.renderQuery(renderer.render(plan));

    SqlParser trino = new SqlParser();
    String expected =
        "SELECT \"b_activity\".\"utc_ts\" FROM ("
            + "SELECT DISTINCT \"activity\".\"utc_ts\" AS \"utc_ts\" FROM ("
            + "SELECT \"event_ts\" AT TIME ZONE 'UTC' AS \"utc_ts\" FROM \"events\""
            + ") AS \"activity\") AS \"b_activity\"";
    assertEquals(
        trino.createStatement(expected),
        trino.createStatement(sql.substring(0, sql.length() - 1)),
        sql);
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

  private static SemanticPlan.Branch revenueByRegion(String customerJoin, String regionPredicate) {
    SemanticPlan.JoinStep customers =
        new SemanticPlan.JoinStep(
            List.of("orders_to_customers"),
            "orders",
            "customers",
            customerJoin,
            "customers",
            bound("orders.customer_id = customers.id"),
            List.of(),
            false);
    SemanticPlan.JoinStep regions =
        new SemanticPlan.JoinStep(
            List.of("orders_to_customers", "customers_to_regions"),
            "customers",
            "regions",
            "LEFT",
            "regions",
            bound(regionPredicate),
            List.of("region"),
            false);
    return new SemanticPlan.Branch(
        "orders",
        List.of(customers, regions),
        new SemanticPlan.KeyRelation(List.of("orders.customer_id")),
        null,
        List.of(new SemanticPlan.Component("c0", bound("SUM(orders.amount)"))),
        List.of(new SemanticPlan.DimensionValue("region", bound("regions.label"))),
        false);
  }

  @Test
  void aMissingCustomerCanMatchARegionWithANullId() throws SQLException {
    SemanticPlan plan =
        new SemanticPlan(
            List.of(revenueByRegion("LEFT", NULL_SAFE_REGION_JOIN)),
            List.of("region"),
            List.of(new SemanticPlan.MetricValue("revenue", bound("c0"), "revenue")),
            List.of(),
            List.of(),
            null,
            null,
            List.of("region", "revenue"));
    Map<String, String> sources =
        Map.of(
            "orders", "SELECT 99 AS customer_id, 100 AS amount",
            "customers", "SELECT 1 AS id, 7 AS region_id",
            "regions", "SELECT CAST(NULL AS INTEGER) AS id, 'Unassigned' AS label");
    SqlPlanRenderer renderer = new SqlPlanRenderer(TrinoDialect.INSTANCE, sources);
    String sql = TrinoDialect.INSTANCE.renderQuery(renderer.render(plan));
    try (Connection connection = DriverManager.getConnection("jdbc:calcite:");
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql.substring(0, sql.length() - 1))) {
      assertTrue(rows.next());
      assertEquals("Unassigned", rows.getString("region"));
      assertEquals(100, rows.getInt("revenue"));
      assertFalse(rows.next());
    }
  }

  @Test
  void keepsTwoHopLookupsWhenTheJoinOrderPreservesMatches() {
    assertEquals(
        1, revenueByRegion("LEFT", "customers.region_id = regions.id").getLookups().size());
    assertEquals(1, revenueByRegion("INNER", NULL_SAFE_REGION_JOIN).getLookups().size());
    String predicate =
        NULL_SAFE_REGION_JOIN + " AND COALESCE(regions.id, -1) = customers.region_id";
    assertEquals(1, revenueByRegion("LEFT", predicate).getLookups().size());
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
    BoundExpression revenue = bound("SUM(orders.amount)");
    BoundExpression returnedAmount = bound("SUM(\"returns\".amount)");
    SemanticPlan.Branch orders =
        new SemanticPlan.Branch(
            "orders",
            List.of(),
            null,
            null,
            List.of(new SemanticPlan.Component("c0", revenue)),
            List.of(),
            false);
    SemanticPlan.Branch returns =
        new SemanticPlan.Branch(
            "returns",
            List.of(),
            null,
            null,
            List.of(new SemanticPlan.Component("c1", returnedAmount)),
            List.of(),
            false);
    SemanticPlan plan =
        new SemanticPlan(
            List.of(orders, returns),
            List.of(),
            List.of(
                new SemanticPlan.MetricValue(
                    "total_revenue",
                    revenue.withPhysical(CalciteSqlBuilder.identifier("c0")),
                    "total_revenue"),
                new SemanticPlan.MetricValue(
                    "total_returns",
                    returnedAmount.withPhysical(CalciteSqlBuilder.identifier("c1")),
                    "total_returns")),
            List.of(),
            List.of(),
            null,
            null,
            List.of("total_revenue", "total_returns"));

    String sql =
        CalciteSqlBuilder.render(
            new SqlPlanRenderer(TrinoDialect.INSTANCE).render(plan), TrinoSqlDialect.DEFAULT);

    assertTrue(
        sql.startsWith("SELECT \"c0\" AS \"total_revenue\", \"c1\" AS \"total_returns\"\nFROM "),
        sql);
    assertTrue(sql.contains("CROSS JOIN"), sql);
  }
}
