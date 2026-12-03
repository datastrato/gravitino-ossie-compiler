/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.EnumFeature;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class TestCompilerContracts {
  @Test
  void queryPreservesInputOrderWithoutRetainingMutableLists() throws Exception {
    List<SemanticQuery.Metric> metrics =
        new ArrayList<>(
            Arrays.asList(
                new SemanticQuery.Metric("orders.total_revenue", "revenue"),
                new SemanticQuery.Metric("orders.order_count", null)));
    SemanticQuery query =
        new SemanticQuery(null, metrics, null, null, null, null, null, null, null);
    metrics.clear();
    assertEquals(2, query.getMetrics().size());
    assertEquals("revenue", query.getMetrics().get(0).getAlias());
    assertThrows(UnsupportedOperationException.class, () -> query.getMetrics().clear());
    assertTrue(query.getDimensions().isEmpty());
    assertTrue(query.getExtensions().isEmpty());
    ObjectMapper mapper = new ObjectMapper();
    SemanticQuery copy = mapper.readValue(mapper.writeValueAsString(query), SemanticQuery.class);
    assertEquals(query.getMetrics().get(0).getMetric(), copy.getMetrics().get(0).getMetric());
    assertNull(copy.getLimit());
  }

  @Test
  void decodesLayerThreeShorthandAndEmptyOptionalLists() throws Exception {
    ObjectMapper mapper = new ObjectMapper();
    String json =
        "{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.revenue\"],"
            + "\"filter_using\":[],\"limit\":0}";
    SemanticQuery query = mapper.readValue(json, SemanticQuery.class);
    assertEquals("customers.region", query.getDimensions().get(0).getField());
    assertEquals("orders.revenue", query.getMetrics().get(0).getMetric());
    assertEquals(0L, query.getLimit());
    assertNull(query.getOffset());
    assertTrue(query.getFilterUsing().isEmpty());
    String encoded = mapper.writeValueAsString(query);
    assertFalse(encoded.contains(":null"), encoded);
    assertEquals(
        "customers.region",
        mapper.readValue(encoded, SemanticQuery.class).getDimensions().get(0).getField());
  }

  @Test
  void rejectsMalformedQueriesEvenWhenHostMapperAcceptsCoercionAndExtraFields() {
    ObjectMapper mapper =
        new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    for (String json :
        List.of(
            "null",
            "[]",
            "{\"filter\":null}",
            "{\"joins\":[]}",
            "{\"groupBy\":[]}",
            "{\"metrics\":[null]}",
            "{\"metrics\":[{\"metric\":17}]}",
            "{\"dimensions\":[{\"field\":\"a.b\",\"alias\":null}]}",
            "{\"dimensions\":[{\"field\":\"a.b\",\"expression\":\"c.d\"}]}",
            "{\"dimensions\":[{}]}",
            "{\"filter_using\":[null]}",
            "{\"limit\":\"2\"}",
            "{\"limit\":2.5}",
            "{\"limit\":9223372036854775808}",
            "{\"offset\":-1}",
            "{\"order_by\":[{\"output\":\"revenue\",\"direction\":\"SIDEWAYS\"}]}")) {
      JsonMappingException e =
          assertThrows(
              JsonMappingException.class, () -> mapper.readValue(json, SemanticQuery.class), json);
      assertTrue(e.getMessage().contains("E_INVALID_QUERY"), e.getMessage());
    }
  }

  @Test
  void queryJsonRoundTripsExtensionsAndPathArguments() throws Exception {
    SemanticQuery query =
        new ObjectMapper()
            .readValue(
                """
                {"dimensions":[
                  {"field":"date_dim.month","alias":"ship_month","using":["orders_ship_date"]},
                  {"field":"customers.region"}],
                 "metrics":[{"metric":"orders.total_revenue"}],
                 "filter":"orders.status = 'COMPLETE' AND customers.segment = 'SMB'",
                 "filter_using":["orders_to_customers"],
                 "inner_join":["orders_to_customers"],
                 "order_by":[{"output":"revenue","direction":"DESC","nulls":"FIRST"}],
                 "limit":10,"offset":20,
                 "extensions":["cross-dataset-filter"]}
                """,
                SemanticQuery.class);
    assertEquals("ship_month", query.getDimensions().get(0).getAlias());
    assertEquals(List.of("orders_ship_date"), query.getDimensions().get(0).getUsing());
    assertTrue(query.getDimensions().get(1).getUsing().isEmpty());
    assertEquals(List.of("orders_to_customers"), query.getFilterUsing());
    assertEquals(List.of("orders_to_customers"), query.getInnerJoin());
    assertEquals("revenue", query.getOrderBy().get(0).getOutput());
    assertEquals("FIRST", query.getOrderBy().get(0).getNulls());
    assertEquals(List.of("cross-dataset-filter"), query.getExtensions());
    assertEquals(10L, query.getLimit());
    assertEquals(20L, query.getOffset());
    ObjectMapper mapper = new ObjectMapper();
    var encoded = mapper.valueToTree(query);
    for (String key : List.of("filter_using", "inner_join", "order_by")) {
      assertTrue(encoded.has(key), key);
    }
    for (String key : List.of("filterUsing", "innerJoin", "orderBy")) {
      assertFalse(encoded.has(key), key);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              SemanticQuery.fromJson(mapper.createObjectNode().set(key, mapper.createArrayNode())));
    }
  }

  @Test
  void explanationTypeNamesIgnoreHostEnumCasingSettings() {
    ObjectMapper mapper = new ObjectMapper().configure(EnumFeature.WRITE_ENUMS_TO_LOWERCASE, true);
    assertEquals(
        "DATASET", mapper.valueToTree(new ExplainNode.Dataset("orders")).get("type").asText());
  }

  @Test
  void explanationDistinguishesAnAbsentLimitFromZero() {
    ObjectMapper mapper = new ObjectMapper();
    ExplainNode input = new ExplainNode.Dataset("orders");
    ExplainNode.Limit offsetOnly = new ExplainNode.Limit(null, 5, input);
    assertNull(offsetOnly.getLimit());
    assertEquals(5L, offsetOnly.getOffset());
    assertFalse(mapper.valueToTree(offsetOnly).has("limit"));
    ExplainNode.Limit zero = new ExplainNode.Limit(0L, 5, input);
    assertEquals(0L, zero.getLimit());
    assertEquals(0L, mapper.valueToTree(zero).get("limit").longValue());
  }

  @Test
  void combineTreeExposesBranchesAndKeys() {
    ExplainNode orders =
        new ExplainNode.Branch(
            "orders",
            new ExplainNode.Aggregate(
                List.of("orders.total_revenue"),
                List.of("region"),
                new ExplainNode.KeyRelation(
                    List.of("orders.customer_id"),
                    new ExplainNode.Join(
                        "orders_to_customers",
                        "LEFT",
                        "customers",
                        List.of("orders_to_customers"),
                        List.of("region"),
                        false,
                        new ExplainNode.Dataset("orders")))));
    ExplainNode returns =
        new ExplainNode.Branch(
            "returns",
            new ExplainNode.Aggregate(
                List.of("returns.total_returns"),
                List.of("region"),
                new ExplainNode.Dataset("returns")));
    ExplainNode.Combine combine =
        new ExplainNode.Combine(List.of("region"), List.of(orders, returns));
    Explanation explanation =
        new Explanation(
            "sales", new ExplainNode.Output(List.of("region", "revenue", "returns"), combine));
    assertEquals(ExplainNode.Type.COMBINE, combine.getType());
    assertEquals(List.of("region"), combine.getKeys());
    assertEquals(2, combine.getInputs().size());
    assertEquals("orders", ((ExplainNode.Branch) combine.getInputs().get(0)).getHomeDataset());
    assertEquals(
        List.of("orders.customer_id"),
        ((ExplainNode.KeyRelation)
                ((ExplainNode.Aggregate) orders.getInputs().get(0)).getInputs().get(0))
            .getFields());
    assertEquals("sales", explanation.getModel());
  }
}
