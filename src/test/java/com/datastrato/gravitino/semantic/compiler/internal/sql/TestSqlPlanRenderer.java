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
import com.datastrato.gravitino.semantic.compiler.internal.ir.JoinedFields;
import com.datastrato.gravitino.semantic.compiler.internal.ir.SemanticPlan;
import com.datastrato.gravitino.semantic.compiler.internal.sql.calcite.CalciteSqlBuilder;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.TrinoDialect;
import io.trino.sql.parser.SqlParser;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.calcite.sql.JoinType;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlJoin;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.dialect.TrinoSqlDialect;
import org.junit.jupiter.api.Test;

class TestSqlPlanRenderer {

  private static final String NULL_SAFE_REGION_JOIN =
      "customers.region_id IS NOT DISTINCT FROM regions.id";

  private static BoundExpression bound(String text, String... datasets) {
    SqlNode node = TrinoDialect.INSTANCE.parseExpression(text, "test");
    return new BoundExpression(node, node, Set.of(datasets));
  }

  @Test
  void quotesAnOutputNamedCurrentDateWithoutQuotingTheFunction() {
    SemanticPlan plan =
        new SemanticPlan(
            List.of(),
            List.of(),
            List.of(new SemanticPlan.MetricValue("today", bound("CURRENT_DATE"), "current_date")),
            List.of(),
            List.of(),
            null,
            null,
            List.of("current_date"));
    String sql =
        TrinoDialect.INSTANCE.renderQuery(new SqlPlanRenderer(TrinoDialect.INSTANCE).render(plan));
    assertEquals("SELECT CURRENT_DATE AS \"current_date\";", sql);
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

    assertTrue(
        sql.contains(
            "THEN \"customers\".\"id\" ELSE \"KR\".\"customer_id\" END AS \"_lookup_key_1\""),
        sql);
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
    try (Connection connection = DriverManager.getConnection("jdbc:calcite:caseSensitive=false");
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql.substring(0, sql.length() - 1))) {
      assertTrue(rows.next());
      assertEquals("Unassigned", rows.getString("region"));
      assertEquals(100, rows.getInt("revenue"));
      assertFalse(rows.next());
    }
  }

  private static SemanticPlan orderCounts(
      BoundExpression join,
      @Nullable BoundExpression filter,
      List<SemanticPlan.DimensionValue> dimensions) {
    SemanticPlan.Branch branch =
        new SemanticPlan.Branch(
            "orders",
            List.of(
                new SemanticPlan.JoinStep(
                    List.of("orders_to_customers"),
                    "orders",
                    "customers",
                    "LEFT",
                    "customers",
                    join,
                    List.of(),
                    filter != null && filter.getDatasets().contains("customers"))),
            new SemanticPlan.KeyRelation(List.of("orders.customer_id")),
            filter,
            List.of(
                new SemanticPlan.Component("c0", bound("COUNT(*)")),
                new SemanticPlan.Component("c1", bound("SUM(orders.amount)"))),
            dimensions,
            false);
    List<String> outputs = new ArrayList<>(branch.getGroupBy());
    outputs.add("order_count");
    outputs.add("revenue");
    return new SemanticPlan(
        List.of(branch),
        branch.getGroupBy(),
        List.of(
            new SemanticPlan.MetricValue("order_count", bound("c0"), "order_count"),
            new SemanticPlan.MetricValue("revenue", bound("c1"), "revenue")),
        List.of(),
        List.of(),
        null,
        null,
        outputs);
  }

  private static SqlSelect assertJoinsNumberedOrders(SemanticPlan plan) {
    assertTrue(plan.getBranches().get(0).deduplicatesSourceRows());
    SqlSelect result = (SqlSelect) new SqlPlanRenderer(TrinoDialect.INSTANCE).render(plan);
    SqlSelect totals = ((SqlCall) result.getFrom()).operand(0);
    SqlSelect perFact = ((SqlCall) totals.getFrom()).operand(0);
    SqlSelect matches = ((SqlCall) perFact.getFrom()).operand(0);
    SqlSelect orders = ((SqlCall) ((SqlJoin) matches.getFrom()).getLeft()).operand(0);

    assertTrue(
        TrinoDialect.INSTANCE
            .renderQuery(orders)
            .contains("ROW_NUMBER() OVER () AS \"_fact_row\""));
    assertFalse(orders.isDistinct());
    SqlIdentifier source = ((SqlCall) orders.getFrom()).operand(0);
    assertEquals(List.of("orders"), source.names);
    assertEquals(1 + plan.getCombineKeys().size(), perFact.getGroup().size());
    assertEquals(List.of("orders", "_fact_row"), ((SqlIdentifier) perFact.getGroup().get(0)).names);
    return matches;
  }

  @Test
  void evaluatesVolatileFiltersOnJoinedOrdersBeforeDeduplication() {
    BoundExpression filter = bound("customers.region = 'EAST' AND rand() < 0.5", "customers");
    SqlSelect matches =
        assertJoinsNumberedOrders(
            orderCounts(bound("orders.customer_id = customers.id"), filter, List.of()));
    assertEquals(filter.getPhysical().toString(), matches.getWhere().toString());
  }

  @Test
  void evaluatesVolatileFiltersForEachMatchEvenWithoutADimensionReference() {
    for (BoundExpression filter :
        List.of(bound("rand() < 0.5"), bound("orders.paid AND rand() < 0.5", "orders"))) {
      SqlSelect matches =
          assertJoinsNumberedOrders(
              orderCounts(
                  bound("orders.customer_id = customers.id"),
                  filter,
                  List.of(new SemanticPlan.DimensionValue("region", bound("customers.region")))));
      assertEquals(filter.getPhysical().toString(), matches.getWhere().toString());
    }
  }

  @Test
  void deduplicatesDimensionKeysAfterCoercionToTheJoinType() throws SQLException {
    SemanticPlan plan =
        orderCounts(
            bound("orders.customer_id = customers.id"),
            null,
            List.of(new SemanticPlan.DimensionValue("region", bound("customers.region"))));
    Map<String, String> sources =
        Map.of(
            "orders",
            "SELECT CAST(9007199254740992 AS DOUBLE) AS customer_id, 5 AS amount",
            "customers",
            "SELECT CAST(9007199254740992 AS BIGINT) AS id, 'EAST' AS region "
                + "UNION ALL SELECT CAST(9007199254740993 AS BIGINT), 'EAST'");
    String sql =
        TrinoDialect.INSTANCE.renderQuery(
            new SqlPlanRenderer(TrinoDialect.INSTANCE, sources).render(plan));
    try (Connection connection = DriverManager.getConnection("jdbc:calcite:caseSensitive=false");
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql.substring(0, sql.length() - 1))) {
      assertTrue(rows.next());
      assertEquals("EAST", rows.getString("region"));
      assertEquals(1, rows.getInt("order_count"));
      assertEquals(5, rows.getInt("revenue"));
      assertFalse(rows.next());
    }
  }

  @Test
  void guardsACompositeEmptyAggregateWithTheGroupedBranchMarker() {
    SemanticPlan.Branch orders =
        new SemanticPlan.Branch(
            "orders",
            List.of(),
            null,
            null,
            List.of(new SemanticPlan.Component("c0", bound("100 / COUNT(*)"))),
            List.of(new SemanticPlan.DimensionValue("region", bound("orders.region"))),
            false);
    SemanticPlan.Branch visits =
        new SemanticPlan.Branch(
            "visits",
            List.of(),
            null,
            null,
            List.of(new SemanticPlan.Component("c1", bound("SUM(visits.amount)"))),
            List.of(new SemanticPlan.DimensionValue("region", bound("visits.region"))),
            false);
    SemanticPlan plan =
        new SemanticPlan(
            List.of(orders, visits),
            List.of("region"),
            List.of(
                new SemanticPlan.MetricValue("ratio", bound("c0"), "ratio"),
                new SemanticPlan.MetricValue("visits", bound("c1"), "visits")),
            List.of(),
            List.of(),
            null,
            null,
            List.of("region", "ratio", "visits"));
    String sql =
        TrinoDialect.INSTANCE.renderQuery(new SqlPlanRenderer(TrinoDialect.INSTANCE).render(plan));
    assertTrue(
        sql.contains(
            "CASE WHEN \"branch_groups\".\"_present_0\" THEN "
                + "\"branch_groups\".\"c0\" ELSE 100 / COUNT(*) END"),
        sql);
    new SqlParser().createStatement(sql.substring(0, sql.length() - 1));
  }

  @Test
  void readsTheInlineFactSourceOnceAndPreservesTheOrderForEveryDraw() throws SQLException {
    SemanticPlan plan =
        orderCounts(
            bound("orders.score > customers.threshold"),
            null,
            List.of(new SemanticPlan.DimensionValue("band", bound("customers.label"))));
    Map<String, String> sources =
        Map.of(
            "orders", "SELECT RAND() AS score, 10 AS amount FROM (VALUES (1)) AS raw_orders(seed)",
            "customers", "SELECT 0.5 AS threshold, 'high' AS label");
    String sql =
        TrinoDialect.INSTANCE.renderQuery(
            new SqlPlanRenderer(TrinoDialect.INSTANCE, sources).render(plan));
    assertTrue(sql.contains("raw_orders"), sql);
    assertEquals(sql.indexOf("raw_orders"), sql.lastIndexOf("raw_orders"), sql);
    try (Connection connection = DriverManager.getConnection("jdbc:calcite:caseSensitive=false");
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql.substring(0, sql.length() - 1))) {
      assertTrue(rows.next());
      assertEquals(1, rows.getInt("order_count"));
      assertEquals(10, rows.getInt("revenue"));
      assertFalse(rows.next());
    }
  }

  @Test
  void readsANamedFactViewOnlyOnceWhenJoiningOnAnExpression() {
    SemanticPlan plan =
        orderCounts(
            bound("CAST(orders.customer_id AS VARCHAR) = customers.id"),
            null,
            List.of(new SemanticPlan.DimensionValue("region", bound("customers.region"))));
    String sql =
        TrinoDialect.INSTANCE.renderQuery(
            new SqlPlanRenderer(TrinoDialect.INSTANCE, Map.of("orders", "sales.daily_sample"))
                .render(plan));
    assertTrue(sql.contains("\"daily_sample\""), sql);
    assertEquals(sql.indexOf("\"daily_sample\""), sql.lastIndexOf("\"daily_sample\""), sql);
  }

  @Test
  void groupsByTheComputedDimensionWithoutDeduplicatingItsRawInput() {
    SemanticPlan plan =
        orderCounts(
            bound("orders.customer_id = customers.id"),
            null,
            List.of(
                new SemanticPlan.DimensionValue("region", bound("customers.region")),
                new SemanticPlan.DimensionValue("has_data", bound("orders.sketch IS NOT NULL"))));
    SqlSelect matches = assertJoinsNumberedOrders(plan);
    SqlCall hasData = (SqlCall) matches.getSelectList().get(matches.getSelectList().size() - 1);
    assertEquals(SqlKind.IS_NOT_NULL, hasData.operand(0).getKind());
    assertEquals("has_data", ((SqlIdentifier) hasData.operand(1)).getSimple());
  }

  @Test
  void filtersLocalDatesBeforeDeduplicatingEqualInstants() {
    BoundExpression join = bound("orders.customer_id = customers.id");
    List<SemanticPlan.DimensionValue> dimensions =
        List.of(new SemanticPlan.DimensionValue("seen_at", bound("customers.seen_at")));
    for (BoundExpression filter :
        List.of(
            bound("CAST(customers.seen_at AS DATE) = DATE '2023-12-31'", "customers"),
            bound("CAST(customers.seen_at AS DATE) = orders.order_day", "customers", "orders"))) {
      SqlSelect matches = assertJoinsNumberedOrders(orderCounts(join, filter, dimensions));
      assertEquals(filter.getPhysical().toString(), matches.getWhere().toString());
    }
  }

  @Test
  void keepsLookupsForComparisonsOfProjectedValues() {
    BoundExpression join = bound("orders.customer_id = customers.id");
    List<SemanticPlan.DimensionValue> dims =
        List.of(new SemanticPlan.DimensionValue("region", bound("customers.region")));
    BoundExpression predicate =
        bound(
            "customers.region IN ('EAST', 'WEST') AND CAST(orders.amount AS BIGINT) > 10",
            "customers",
            "orders");
    assertEquals(1, orderCounts(join, predicate, dims).getBranches().get(0).getLookups().size());
  }

  @Test
  void onlyEvaluatesSafeLookupFiltersOnUnreferencedDimensionKeys() {
    BoundExpression join = bound("orders.customer_id = customers.id");
    List<SemanticPlan.DimensionValue> dims =
        List.of(new SemanticPlan.DimensionValue("region", bound("customers.region")));
    SemanticPlan cast =
        orderCounts(join, bound("CAST(customers.code AS INTEGER) > 0", "customers"), dims);
    assertTrue(cast.getBranches().get(0).getLookups().isEmpty());
    SemanticPlan nullTest = orderCounts(join, bound("customers.sketch IS NULL", "customers"), dims);
    assertTrue(nullTest.getBranches().get(0).getLookups().get(0).evaluatesFilter());
    String sql =
        TrinoDialect.INSTANCE.renderQuery(
            new SqlPlanRenderer(TrinoDialect.INSTANCE).render(nullTest));
    assertFalse(sql.contains("_lookup_null"), sql);
    assertTrue(sql.contains("NULL IS NULL"), sql);
  }

  @Test
  void preservesNullForNamedFieldsOfAMissingRow() throws SQLException {
    JoinedFields fields = new JoinedFields("customers", List.of("id", "_MATCHED"));
    SqlNode value = fields.value(bound("COALESCE(customers._MATCHED, 'Unknown')").getPhysical());
    List<String> labels = labelsOfLeftJoin(fields, value);
    assertEquals(2, labels.size());
    assertTrue(labels.contains(null));
    assertTrue(labels.contains("Unknown"));
  }

  @Test
  void preservesNullForANiladicFunctionFieldOfAMissingRow() throws SQLException {
    JoinedFields fields = new JoinedFields("customers", List.of("id", "_MATCHED"));
    SqlNode value = fields.value(bound("current_date").getPhysical());
    List<String> labels = labelsOfLeftJoin(fields, value);
    assertEquals(2, labels.size());
    assertTrue(labels.contains(null), labels.toString());
    assertTrue(labels.stream().anyMatch(label -> label != null), labels.toString());
  }

  private static List<String> labelsOfLeftJoin(JoinedFields fields, SqlNode value)
      throws SQLException {
    SemanticPlan.JoinStep step =
        new SemanticPlan.JoinStep(
            List.of("oc"),
            "orders",
            "customers",
            "LEFT",
            "customers",
            bound("orders.customer_id = customers.id"),
            List.of("label"),
            false,
            fields.projection());
    SemanticPlan.Branch branch =
        new SemanticPlan.Branch(
            "orders",
            List.of(step),
            null,
            null,
            List.of(),
            List.of(
                new SemanticPlan.DimensionValue(
                    "label", bound("customers.label").withPhysical(value))),
            true);
    List<String> outputs = List.of("label");
    SemanticPlan plan =
        new SemanticPlan(
            List.of(branch), outputs, List.of(), List.of(), List.of(), null, null, outputs);
    Map<String, String> sources =
        Map.of(
            "orders",
            "SELECT 1 AS customer_id UNION ALL SELECT 2",
            "customers",
            "SELECT 1 AS id, CAST(NULL AS VARCHAR) AS _MATCHED");
    String sql =
        TrinoDialect.INSTANCE.renderQuery(
            new SqlPlanRenderer(TrinoDialect.INSTANCE, sources).render(plan));
    assertTrue(sql.contains("_matched_"), sql);
    List<String> labels = new ArrayList<>();
    try (Connection connection = DriverManager.getConnection("jdbc:calcite:caseSensitive=false");
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql.substring(0, sql.length() - 1))) {
      while (rows.next()) {
        labels.add(rows.getString("label"));
      }
    }
    return labels;
  }

  @Test
  void groupsAnIntegerLiteralByItsProjectionPosition() {
    SemanticPlan.Branch branch =
        new SemanticPlan.Branch(
            "orders",
            List.of(),
            null,
            null,
            List.of(new SemanticPlan.Component("c0", bound("COUNT(*)"))),
            List.of(new SemanticPlan.DimensionValue("year", bound("2026"))),
            false);
    SemanticPlan plan =
        new SemanticPlan(
            List.of(branch),
            List.of("year"),
            List.of(new SemanticPlan.MetricValue("n", bound("c0"), "n")),
            List.of(),
            List.of(),
            null,
            null,
            List.of("year", "n"));
    SqlSelect result = (SqlSelect) new SqlPlanRenderer(TrinoDialect.INSTANCE).render(plan);
    SqlSelect grouped = ((SqlCall) result.getFrom()).operand(0);
    assertEquals("1", grouped.getGroup().get(0).toString());
  }

  @Test
  void projectsEachCaseInsensitivePhysicalKeyOnce() {
    SemanticPlan plan =
        orderCounts(
            bound("orders.o_id > customers.id"),
            null,
            List.of(new SemanticPlan.DimensionValue("key_value", bound("orders.O_ID"))));
    SqlSelect matches = assertJoinsNumberedOrders(plan);
    SqlSelect orders = ((SqlCall) ((SqlJoin) matches.getFrom()).getLeft()).operand(0);
    assertEquals(
        1,
        orders.getSelectList().getList().stream()
            .filter(column -> column instanceof SqlIdentifier)
            .map(column -> ((SqlIdentifier) column).names.get(1))
            .filter("o_id"::equalsIgnoreCase)
            .count());
  }

  @Test
  void numbersOrdersBeforeJoiningOnAVolatileRelationshipFieldWithoutAFilter() {
    SqlNode expanded =
        bound("CASE WHEN rand() < 0.5 THEN orders.customer_id END = customers.id").getPhysical();
    BoundExpression condition =
        bound("orders.sampled_customer_id = customers.id").withPhysical(expanded);
    SemanticPlan plan =
        orderCounts(
            condition,
            null,
            List.of(new SemanticPlan.DimensionValue("region", bound("customers.region"))));

    SqlSelect matches = assertJoinsNumberedOrders(plan);
    SqlJoin join = (SqlJoin) matches.getFrom();
    assertEquals(JoinType.LEFT, join.getJoinType());
    assertEquals(expanded.toString(), join.getCondition().toString());
    assertNull(matches.getWhere());
  }

  @Test
  void evaluatesAnExpandedVolatileDimensionOnJoinedOrdersWithoutAFilter() {
    SqlNode expanded =
        bound("CASE WHEN rand() < 0.5 THEN customers.region ELSE 'Other' END").getPhysical();
    BoundExpression dimension = bound("customers.sampled_region").withPhysical(expanded);
    SemanticPlan plan =
        orderCounts(
            bound("orders.customer_id = customers.id"),
            null,
            List.of(new SemanticPlan.DimensionValue("bucket", dimension)));

    SqlSelect matches = assertJoinsNumberedOrders(plan);
    SqlCall bucket = (SqlCall) matches.getSelectList().get(matches.getSelectList().size() - 1);
    assertEquals(expanded.toString(), bucket.operand(0).toString());
    assertEquals("bucket", ((SqlIdentifier) bucket.operand(1)).getSimple());
    assertNull(matches.getWhere());
  }

  @Test
  void groupsSingleTableOrdersByTheProjectedVolatileDimension() {
    BoundExpression bucket = bound("CASE WHEN rand() < 0.5 THEN orders.customer_id ELSE -1 END");
    SemanticPlan.Branch branch =
        new SemanticPlan.Branch(
            "orders",
            List.of(),
            null,
            null,
            List.of(new SemanticPlan.Component("c0", bound("COUNT(*)"))),
            List.of(
                new SemanticPlan.DimensionValue("customer_id", bound("orders.customer_id")),
                new SemanticPlan.DimensionValue("bucket", bucket)),
            false);
    SemanticPlan plan =
        new SemanticPlan(
            List.of(branch),
            branch.getGroupBy(),
            List.of(new SemanticPlan.MetricValue("order_count", bound("c0"), "order_count")),
            List.of(),
            List.of(),
            null,
            null,
            List.of("customer_id", "bucket", "order_count"));

    SqlSelect result = (SqlSelect) new SqlPlanRenderer(TrinoDialect.INSTANCE).render(plan);
    SqlSelect grouped = ((SqlCall) result.getFrom()).operand(0);
    SqlCall projected = (SqlCall) grouped.getSelectList().get(1);
    assertEquals(bucket.getPhysical().toString(), projected.operand(0).toString());
    assertEquals("2", grouped.getGroup().get(1).toString());
  }

  @Test
  void numberedOrdersProvideColumnsUsedOnlyByAHomeFilter() {
    BoundExpression filter = bound("orders.paid", "orders");
    SemanticPlan plan =
        orderCounts(
            bound("CASE WHEN rand() < 0.5 THEN orders.customer_id END = customers.id"),
            filter,
            List.of(new SemanticPlan.DimensionValue("region", bound("customers.region"))));
    SqlSelect matches = assertJoinsNumberedOrders(plan);
    SqlSelect orders = ((SqlCall) ((SqlJoin) matches.getFrom()).getLeft()).operand(0);
    assertTrue(
        orders.getSelectList().getList().stream()
            .anyMatch(
                column ->
                    column instanceof SqlIdentifier
                        && ((SqlIdentifier) column).names.equals(List.of("orders", "paid"))));
    assertEquals(filter.getPhysical().toString(), matches.getWhere().toString());
  }

  @Test
  void countsIdenticalOrdersOncePerQualifyingGroup() throws SQLException {
    SemanticPlan plan =
        orderCounts(
            bound("orders.customer_id = customers.id"),
            bound("customers.id IS NULL OR rand() < customers.keep_rate", "customers"),
            List.of(
                new SemanticPlan.DimensionValue(
                    "amount", bound("COALESCE(customers.region, 'NONE')")),
                new SemanticPlan.DimensionValue("model_year", bound("2026"))));
    Map<String, String> sources =
        Map.of(
            "orders",
                "SELECT 7 AS customer_id, 100 AS amount UNION ALL SELECT 7, 100 "
                    + "UNION ALL SELECT 8, 40 UNION ALL SELECT 9, 60",
            "customers",
                "SELECT 7 AS id, 'EAST' AS region, 0 AS keep_rate "
                    + "UNION ALL SELECT 7, 'EAST', 1 UNION ALL SELECT 7, 'EAST', 1 "
                    + "UNION ALL SELECT 7, 'WEST', 1 UNION ALL SELECT 9, 'WEST', 0");
    String sql =
        TrinoDialect.INSTANCE.renderQuery(
            new SqlPlanRenderer(TrinoDialect.INSTANCE, sources).render(plan));
    Map<String, List<Integer>> counts = new HashMap<>();
    try (Connection connection = DriverManager.getConnection("jdbc:calcite:caseSensitive=false");
        Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql.substring(0, sql.length() - 1))) {
      while (rows.next()) {
        assertEquals(2026, rows.getInt("model_year"));
        assertNull(
            counts.put(
                rows.getString("amount"),
                List.of(rows.getInt("order_count"), rows.getInt("revenue"))));
      }
    }
    assertEquals(
        Map.of("EAST", List.of(2, 200), "WEST", List.of(2, 200), "NONE", List.of(1, 40)), counts);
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
  void checksTheExpressionOfALaterJoinBeforeSharingItsLookup() {
    String key = "THEN CAST(customers.region_id AS BIGINT) END = regions.id";
    assertEquals(
        1,
        revenueByRegion("INNER", "CASE WHEN customers.region_id > 0 " + key).getLookups().size());
    SemanticPlan.Branch branch =
        revenueByRegion("INNER", "CASE WHEN COALESCE(rand(), 0.0) < 0.5 " + key);
    assertTrue(branch.getLookups().isEmpty());
    assertTrue(branch.deduplicatesSourceRows());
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
