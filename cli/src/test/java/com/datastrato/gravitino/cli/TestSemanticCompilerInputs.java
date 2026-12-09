/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestSemanticCompilerInputs {

  @TempDir Path directory;

  @Test
  void parsesQueryFlags() throws Exception {
    CliArguments arguments =
        CliArguments.parse(
            new String[] {
              "compile",
              "--model",
              "m.yaml",
              "--dialect",
              "trino",
              "--metrics",
              "orders.revenue AS total",
              "--dimensions",
              "customers.region",
              "--filter",
              "orders.amount > 0",
              "--filter-using",
              "orders_to_customers",
              "--inner-join",
              "orders_to_customers",
              "--order-by",
              "region DESC NULLS LAST",
              "--limit",
              "10",
              "--offset",
              "2",
              "--extension",
              "cross-dataset-filter"
            });
    SemanticQuery query = QueryInput.read(arguments);
    assertEquals("orders.revenue", query.getMetrics().get(0).getMetric());
    assertEquals("total", query.getMetrics().get(0).getAlias());
    assertEquals("customers.region", query.getDimensions().get(0).getField());
    assertEquals("orders.amount > 0", query.getFilter());
    assertEquals("orders_to_customers", query.getFilterUsing().get(0));
    assertEquals("orders_to_customers", query.getInnerJoin().get(0));
    assertEquals("region", query.getOrderBy().get(0).getOutput());
    assertEquals("DESC", query.getOrderBy().get(0).getDirection());
    assertEquals("LAST", query.getOrderBy().get(0).getNulls());
    assertEquals(10L, query.getLimit());
    assertEquals(2L, query.getOffset());
    assertEquals("cross-dataset-filter", query.getExtensions().get(0));
  }

  @Test
  void preservesDelimitedIdentifiersInFlagQueries() throws Exception {
    var query =
        QueryInput.read(
            CliArguments.parse(
                new String[] {
                  "compile",
                  "--model",
                  "m.yaml",
                  "--dialect",
                  "trino",
                  "--dimensions",
                  "facts.\"MiXeD\" USING (`Role`) AS \"some label\"",
                  "--metrics",
                  "`fact.table` . `a``b`",
                  "--order-by",
                  "\"some label\" DESC"
                }));
    assertEquals("facts.\"MiXeD\"", query.getDimensions().get(0).getField());
    assertEquals("\"some label\"", query.getDimensions().get(0).getAlias());
    assertEquals(List.of("\"Role\""), query.getDimensions().get(0).getUsing());
    assertEquals("\"fact.table\".\"a`b\"", query.getMetrics().get(0).getMetric());
    assertEquals("\"some label\"", query.getOrderBy().get(0).getOutput());
  }

  @Test
  void dimensionFlagPreservesPathsInTraversalOrderBeforeAlias() throws Exception {
    SemanticQuery.Dimension selected =
        QueryInput.read(
                CliArguments.parse(
                    new String[] {
                      "compile",
                      "--model",
                      "m.yaml",
                      "--dialect",
                      "trino",
                      "--dimensions",
                      "date_dim.month USING (orders_ship_date, dates) AS ship_month"
                    }))
            .getDimensions()
            .get(0);
    assertEquals("date_dim.month", selected.getField());
    assertEquals("ship_month", selected.getAlias());
    assertEquals(List.of("orders_ship_date", "dates"), selected.getUsing());
    assertNull(selected.getExpression());
  }

  @Test
  void expressionFlagKeepsNativeSqlAndIgnoresNestedOrQuotedClauses() throws Exception {
    String nativeSql = "date_trunc('month', orders.order_date)";
    String withKeywords = "coalesce(CAST(orders.amount AS VARCHAR), 'text AS x USING (ignored)')";
    SemanticQuery selected =
        QueryInput.read(
            CliArguments.parse(
                new String[] {
                  "compile",
                  "--model",
                  "m.yaml",
                  "--dialect",
                  "trino",
                  "--extension",
                  "dimension-expressions",
                  "--dimensions",
                  nativeSql + " AS order_month",
                  "--dimensions",
                  withKeywords + " AS label",
                  "--dimensions",
                  "orders.region AS area"
                }));
    assertEquals(nativeSql, selected.getDimensions().get(0).getExpression());
    assertEquals("order_month", selected.getDimensions().get(0).getAlias());
    assertEquals(withKeywords, selected.getDimensions().get(1).getExpression());
    assertEquals("label", selected.getDimensions().get(1).getAlias());
    assertTrue(selected.getDimensions().get(1).getUsing().isEmpty());
    assertEquals("orders.region", selected.getDimensions().get(2).getField());
    assertNull(selected.getDimensions().get(2).getExpression());
  }

  @Test
  void readsJsonQueryDocument() throws Exception {
    Path file = directory.resolve("query.json");
    Files.write(
        file,
        ("{"
                + "\"dimensions\":[{\"field\":\"customers.region\",\"alias\":\"r\","
                + "\"using\":[\"orders_to_customers\"]}],"
                + "\"metrics\":[{\"metric\":\"orders.revenue\"}],"
                + "\"order_by\":[{\"output\":\"r\",\"direction\":\"DESC\",\"nulls\":\"FIRST\"}],"
                + "\"limit\":5,\"offset\":1,"
                + "\"extensions\":[\"dimension-expressions\"]"
                + "}")
            .getBytes(StandardCharsets.UTF_8));
    CliArguments arguments =
        CliArguments.parse(
            new String[] {
              "compile", "--model", "m.yaml", "--dialect", "trino", "--query-file", file.toString()
            });
    SemanticQuery query = QueryInput.read(arguments);
    assertEquals("customers.region", query.getDimensions().get(0).getField());
    assertEquals("r", query.getDimensions().get(0).getAlias());
    assertEquals("orders_to_customers", query.getDimensions().get(0).getUsing().get(0));
    assertEquals("orders.revenue", query.getMetrics().get(0).getMetric());
    assertEquals("FIRST", query.getOrderBy().get(0).getNulls());
    assertEquals(5L, query.getLimit());
    assertEquals(1L, query.getOffset());
    assertEquals("dimension-expressions", query.getExtensions().get(0));
  }

  @Test
  void fileQueriesShareStrictJsonTypesAndSupportReferenceStrings() throws Exception {
    Path file = directory.resolve("query.json");
    CliArguments arguments =
        CliArguments.parse(
            new String[] {
              "compile", "--model", "m.yaml", "--dialect", "trino", "--query-file", file.toString()
            });
    Files.writeString(file, "{\"dimensions\":[],\"metrics\":[\"orders.revenue\"]}");
    assertEquals("orders.revenue", QueryInput.read(arguments).getMetrics().get(0).getMetric());
    for (String json :
        new String[] {
          "{\"metrics\":[\"orders.revenue\"],\"groupBy\":[\"x\"]}",
          "{\"metrics\":[\"orders.revenue\"],\"filter\":null}",
          "{\"dimensions\":[{\"field\":1}]}",
          "{\"limit\":\"1\"}",
          "{\"limit\":0.5}",
          "null"
        }) {
      Files.writeString(file, json);
      IllegalArgumentException error =
          assertThrows(IllegalArgumentException.class, () -> QueryInput.read(arguments), json);
      assertTrue(error.getMessage().contains("E_INVALID_QUERY"), error.getMessage());
    }
    for (String json : List.of("{\"limit\":3,\"limit\":4}", "{} {}")) {
      Files.writeString(file, json);
      IllegalArgumentException error =
          assertThrows(IllegalArgumentException.class, () -> QueryInput.read(arguments), json);
      assertTrue(error.getMessage().contains("Malformed JSON"), error.getMessage());
    }
  }

  @Test
  void rejectsInvalidArgumentShapes() {
    assertThrows(IllegalArgumentException.class, () -> CliArguments.parse(new String[] {}));
    assertThrows(
        IllegalArgumentException.class,
        () -> CliArguments.parse(new String[] {"compile", "--limit"}));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            CliArguments.parse(
                new String[] {"compile", "--model", "m", "--dialect", "t", "--model", "m2"}));
    assertThrows(
        IllegalArgumentException.class,
        () -> CliArguments.parse(new String[] {"explain", "--format", "yaml"}));
    assertThrows(
        IllegalArgumentException.class,
        () -> CliArguments.parse(new String[] {"dialects", "--model", "m"}));
    assertThrows(
        IllegalArgumentException.class,
        () -> CliArguments.parse(new String[] {"describe", "--dialect", "t"}));
  }

  @Test
  void defaultsAreNullOrEmpty() throws Exception {
    CliArguments arguments =
        CliArguments.parse(
            new String[] {
              "compile", "--model", "m.yaml", "--dialect", "trino", "--metrics", "orders.revenue"
            });
    SemanticQuery query = QueryInput.read(arguments);
    assertTrue(query.getDimensions().isEmpty());
    assertTrue(query.getOrderBy().isEmpty());
    assertNull(query.getFilter());
    assertNull(query.getLimit());
    assertNull(query.getOffset());
    assertNull(query.getMetrics().get(0).getAlias());
  }
}
