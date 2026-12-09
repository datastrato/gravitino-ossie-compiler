/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import static com.datastrato.gravitino.semantic.compiler.internal.TestModels.load;
import static com.datastrato.gravitino.semantic.compiler.internal.TestModels.longLiteralBodies;
import static com.datastrato.gravitino.semantic.compiler.internal.TestModels.longSqlTrivia;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

class TestQueryBinding {
  private final SemanticQueryCompiler compiler = SemanticQueryCompiler.create();
  private final OssieModel model =
      load(
          """
version: 0.3.0.dev0
name: binding
datasets:
- name: facts
  source: SELECT 1 AS id, 10 AS x, 20 AS y, CAST(ROW(20) AS ROW(b INTEGER)) AS payload
  fields:
  - {name: parsed, expression: {dialects: [{dialect: TRINO, expression: "date_parse(CAST(source.x AS VARCHAR), '%Y-%m-%d')"}]}}
  - {name: ranked, expression: {dialects: [{dialect: TRINO, expression: 'ROW_NUMBER()'}]}}
  - {name: opaque, expression: {dialects: [{dialect: TRINO, expression: 'my_coin()'}]}}
  - {name: partial, expression: {dialects: [{dialect: TRINO, expression: 'builtin.rand() < 0.5'}]}}
  - {name: bounded, expression: {dialects: [{dialect: TRINO, expression: 'random(1)'}]}}
  - {name: sampled_array, expression: {dialects: [{dialect: TRINO, expression: 'TRY(transform(ARRAY[1], x -> x / random(2)))'}]}}
  - {name: constant_field, expression: {dialects: [{dialect: TRINO, expression: '1'}]}}
  - {name: coin, expression: {dialects: [{dialect: TRINO, expression: 'RAND() < 0.5'}]}}
  - {name: id, expression: {dialects: [{dialect: TRINO, expression: source.id}]}}
  - {name: mixed, expression: {dialects: [{dialect: TRINO, expression: source.x}]}}
  - {name: '"MiXeD"', expression: {dialects: [{dialect: TRINO, expression: source.y}]}}
  - {name: r, expression: {dialects: [{dialect: TRINO, expression: 'CAST(ROW(source.x, source.y) AS ROW(a INTEGER, b INTEGER))'}]}}
  - {name: child, expression: {dialects: [{dialect: TRINO, expression: payload.b}]}}
  - {name: qualified_agg, expression: {dialects: [{dialect: TRINO, expression: 'system.builtin.sum(source.id)'}]}}
  - {name: duplicate, expression: {dialects: [{dialect: TRINO, expression: source.x}, {dialect: trino, expression: source.y}]}}
  - {name: unavailable, expression: {dialects: [{dialect: SPARK, expression: source.x}]}}
  - {name: approximate, expression: {dialects: [{dialect: TRINO, expression: 'approx_distinct(source.id)'}]}}
  - {name: invalid, expression: {dialects: [{dialect: TRINO, expression: 'SUM(source.id)'}]}}
  metrics:
  - {name: missing, expression: {dialects: [{dialect: SPARK, expression: sum(x)}, {dialect: SNOWFLAKE, expression: sum(x)}]}}
  - {name: n, expression: {dialects: [{dialect: TRINO, expression: 'COUNT(*)'}]}}
  - {name: random_sum, expression: {dialects: [{dialect: TRINO, expression: 'SUM(RAND())'}]}}
  - {name: next_measure, expression: {dialects: [{dialect: TRINO, expression: 'LEAD(id)'}]}}
  - {name: literal_measure, expression: {dialects: [{dialect: TRINO, expression: '42'}]}}
  - {name: raw_measure, expression: {dialects: [{dialect: TRINO, expression: id}]}}
  - {name: stray_constant_field, expression: {dialects: [{dialect: TRINO, expression: 'SUM(id) + constant_field'}]}}
  - {name: stray_field, expression: {dialects: [{dialect: TRINO, expression: 'SUM(id) + id'}]}}
  - {name: quoted_sum, expression: {dialects: [{dialect: TRINO, expression: 'SUM("MiXeD")'}]}}
- name: other
  source: SELECT 1 AS id
  fields:
  - {name: id, expression: {dialects: [{dialect: TRINO, expression: source.id}]}}
  - {name: bucket, expression: {dialects: [{dialect: TRINO, expression: 'COALESCE(source.id,9)'}]}}
  - {name: unavailable, expression: {dialects: [{dialect: SPARK, expression: source.id}]}}
- name: third
  source: SELECT 1 AS id
  fields: [{name: id, expression: {dialects: [{dialect: TRINO, expression: source.id}]}}]
- name: unrelated
  source: SELECT 3 AS id
  fields: [{name: id, expression: {dialects: [{dialect: TRINO, expression: source.id}]}}]
relationships:
- {name: channel, from: facts, to: third, from_columns: [id], to_columns: [id]}
- {name: first, from: facts, to: other, from_columns: [id], to_columns: [id]}
- {name: second, from: facts, to: other, from_columns: [id], to_columns: [id]}
metrics:
- {name: previous_id, expression: {dialects: [{dialect: TRINO, expression: 'LAG(facts.id)'}]}}
- {name: random_final, expression: {dialects: [{dialect: TRINO, expression: 'RAND() + SUM(facts.id)'}]}}
- {name: formatted_sum, expression: {dialects: [{dialect: TRINO, expression: "format('%,d', SUM(facts.id))"}]}}
- {name: udf_sum, expression: {dialects: [{dialect: TRINO, expression: 'acme.report.sum(facts.id)'}]}}
- {name: native_arg, expression: {dialects: [{dialect: TRINO, expression: "COUNT_IF(regexp_like(CAST(facts.id AS VARCHAR), '^1'))"}]}}
- {name: qualified_sum, expression: {dialects: [{dialect: TRINO, expression: 'system.builtin.sum(facts.id)'}]}}
- {name: mixed_errors, expression: {dialects: [{dialect: TRINO, expression: 'SUM(facts.duplicate) + SUM(facts.unavailable)'}]}}
- {name: unknown_input, expression: {dialects: [{dialect: TRINO, expression: 'SUM(facts.id + facts.unknown)'}]}}
- {name: both, expression: {dialects: [{dialect: TRINO, expression: 'SUM(facts.id) + SUM(other.id)'}]}}
""");

  private SemanticQuery query(String json) throws Exception {
    return SemanticQuery.fromJson(new ObjectMapper().readTree(json));
  }

  private Diagnostic fails(String json, String code) throws Exception {
    var selection = query(json);
    var error = compiler.compile(model, selection, "trino").getDiagnostics().get(0);
    assertEquals(code, error.getCode());
    assertEquals(
        code, compiler.explain(model, selection, "trino").getDiagnostics().get(0).getCode());
    return error;
  }

  @Test
  void preservesQuotedFieldBindingsAndLabels() throws Exception {
    var selection =
        query(
            """
            {"dimensions":["FACTS.mixed","FACTS.\\"MiXeD\\""],"metrics":["FACTS.quoted_sum"],
             "filter":"FACTS.\\"MiXeD\\" > 15","order_by":[{"output":"\\"MiXeD\\""}],"limit":2}
            """);
    var result = compiler.compile(model, selection, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    var value = result.getValue();
    assertEquals(
        List.of("mixed", "MiXeD", "quoted_sum"),
        value.getColumns().stream().map(OutputColumn::getName).toList());
    assertTrue(value.getSql().contains("SUM(\"facts\".\"y\")"), value.getSql());
    assertTrue(value.getSql().contains("\"facts\".\"y\" > 15"), value.getSql());
    assertTrue(value.getSql().contains("ORDER BY 2"), value.getSql());
    fails("{\"dimensions\":[\"facts.mixed\",\"facts.MIXED\"]}", "E_NAME_COLLISION");
  }

  @Test
  void reportsUnknownLongQuotedMembers() throws Exception {
    String member = "\"" + "reporting.period.".repeat(1_024) + "total\"";
    String qualified = "facts." + member;
    var json = new ObjectMapper();
    fails("{\"dimensions\":[" + json.writeValueAsString(qualified) + "]}", "E_NAME_NOT_FOUND");
    for (String metric : List.of(member, qualified)) {
      fails("{\"metrics\":[" + json.writeValueAsString(metric) + "]}", "E_NAME_NOT_FOUND");
      var result = compiler.listDimensions(model, List.of(metric), "trino");
      assertEquals("E_NAME_NOT_FOUND", result.getDiagnostics().get(0).getCode());
    }
  }

  @Test
  void bindsRowDereferencesToTheDeclaredField() throws Exception {
    var plain =
        compiler.compile(
            model, query("{\"metrics\":[\"facts.n\"],\"filter\":\"FACTS.r.b = 20\"}"), "trino");
    var parenthesized =
        compiler.compile(
            model, query("{\"metrics\":[\"facts.n\"],\"filter\":\"(FACTS.r).b = 20\"}"), "trino");
    assertTrue(plain.isSuccess(), () -> plain.getDiagnostics().toString());
    assertTrue(parenthesized.isSuccess(), () -> parenthesized.getDiagnostics().toString());
    assertEquals(parenthesized.getValue().getSql(), plain.getValue().getSql());
    fails(
        "{\"metrics\":[\"facts.n\"],\"filter\":\"catalog.schema.facts.id = 1\"}",
        "E_NAME_NOT_FOUND");
  }

  @Test
  void bindsBareRowSourceColumnsInFields() throws Exception {
    var selected = query("{\"dimensions\":[\"facts.child\"]}");
    var compiled = compiler.compile(model, selected, "trino");
    assertTrue(compiled.isSuccess(), () -> compiled.getDiagnostics().toString());
    assertTrue(
        compiled.getValue().getSql().contains("\"facts\".\"payload\".\"b\""),
        compiled.getValue().getSql());
    assertTrue(compiler.explain(model, selected, "trino").isSuccess());
    assertTrue(
        compiler.listDimensions(model, List.of("facts.n"), "trino").getValue().stream()
            .anyMatch(candidate -> candidate.getField().name().equals("child")));
  }

  @Test
  void foldsDeclarationsBeforeComparingDelimitedReferences() throws Exception {
    fails("{\"dimensions\":[\"\\\"facts\\\".id\"]}", "E_NAME_NOT_FOUND");
    fails("{\"metrics\":[\"\\\"both\\\"\"]}", "E_NAME_NOT_FOUND");
    fails(
        "{\"dimensions\":[{\"field\":\"other.id\",\"using\":[\"\\\"first\\\"\"]}],\"metrics\":[\"facts.n\"]}",
        "E_INVALID_QUERY");
    var selected =
        query(
            """
{"dimensions":[{"field":"\\"OTHER\\".id","using":["\\"FIRST\\""]}],"metrics":["\\"FACTS\\".n"]}
""");
    assertTrue(compiler.compile(model, selected, "trino").isSuccess());
    assertTrue(compiler.explain(model, selected, "trino").isSuccess());
  }

  @Test
  void bindsNativeArgumentsInsideAnAggregate() throws Exception {
    var selected = query("{\"metrics\":[\"native_arg\"]}");
    var result = compiler.compile(model, selected, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    assertTrue(result.getValue().getSql().contains("regexp_like"));
    assertTrue(compiler.explain(model, selected, "trino").isSuccess());
    assertTrue(compiler.listDimensions(model, List.of("native_arg"), "trino").isSuccess());
  }

  @Test
  void namesAvailableDialectsForAMissingExpression() throws Exception {
    var error = fails("{\"metrics\":[\"facts.missing\"]}", "E_MISSING_EXPRESSION");
    assertTrue(error.getMessage().contains("SPARK") && error.getMessage().contains("SNOWFLAKE"));
  }

  @Test
  void validatesOnlyTheSourcesUsedInEachOperation() throws Exception {
    var sources =
        load(
            """
version: 0.3.0.dev0
name: sources
datasets:
- name: facts
  source: SELECT 1 AS id
  fields: [{name: id, expression: {dialects: [{dialect: TRINO, expression: source.id}]}}]
  metrics: [{name: n, expression: {dialects: [{dialect: TRINO, expression: 'COUNT(*)'}]}}]
- name: bad
  source: SELECT 1 + FROM fake
  fields: [{name: id, expression: {dialects: [{dialect: TRINO, expression: source.id}]}}]
relationships:
- {name: path, from: facts, to: bad, from_columns: [id], to_columns: [id]}
""");
    var local = query("{\"metrics\":[\"facts.n\"]}");
    assertTrue(compiler.explain(sources, local, "trino").isSuccess());
    assertTrue(compiler.compile(sources, local, "trino").isSuccess());
    for (String selection :
        List.of(
            "{\"dimensions\":[\"bad.id\"]}",
            "{\"dimensions\":[\"bad.id\"],\"metrics\":[\"facts.n\"]}")) {
      var used = query(selection);
      var error = compiler.compile(sources, used, "trino").getDiagnostics().get(0);
      assertEquals("E_INVALID_MODEL", error.getCode());
      assertEquals(
          error.getMessage(),
          compiler.explain(sources, used, "trino").getDiagnostics().get(0).getMessage());
    }
    var discovered = compiler.listDimensions(sources, List.of("facts.n"), "trino");
    assertTrue(discovered.isSuccess());
    assertEquals(
        List.of("facts"),
        discovered.getValue().stream().map(DimensionCandidate::getDataset).toList());
  }

  @Test
  void recognizesSystemQualifiedTrinoAggregates() throws Exception {
    var selected = query("{\"metrics\":[\"qualified_sum\"]}");
    assertTrue(compiler.compile(model, selected, "trino").isSuccess());
    assertTrue(compiler.explain(model, selected, "trino").isSuccess());
    var dimensions = compiler.listDimensions(model, List.of("qualified_sum"), "trino");
    assertTrue(dimensions.isSuccess());
    assertFalse(
        dimensions.getValue().stream().anyMatch(c -> c.getField().name().equals("qualified_agg")));
    fails("{\"dimensions\":[\"facts.qualified_agg\"]}", "E_INVALID_MODEL");
    fails(
        "{\"metrics\":[\"facts.n\"],\"filter\":\"system.builtin.sum(facts.id) > 0\"}",
        "E_AGGREGATE_IN_WHERE");
  }

  @Test
  void rejectsNonaggregateDatasetMetricDefinitions() throws Exception {
    for (String name :
        List.of("literal_measure", "raw_measure", "stray_field", "stray_constant_field")) {
      var error = fails("{\"metrics\":[\"facts." + name + "\"]}", "E_INVALID_MODEL");
      assertEquals("facts." + name, error.getMember());
      var candidates = compiler.listDimensions(model, List.of("facts." + name), "trino");
      assertEquals("E_INVALID_MODEL", candidates.getDiagnostics().get(0).getCode());
    }
  }

  @Test
  void prioritizesErrorsAcrossFieldsOfTheSameExpression() throws Exception {
    var metric = fails("{\"metrics\":[\"mixed_errors\"]}", "E_MISSING_EXPRESSION");
    var filter =
        fails(
            "{\"metrics\":[\"facts.n\"],\"filter\":\"facts.duplicate > 0 OR facts.unavailable >"
                + " 0\"}",
            "E_MISSING_EXPRESSION");
    assertEquals("facts.unavailable", metric.getMember());
    assertEquals("facts.unavailable", filter.getMember());
  }

  @Test
  void discoverySpendsItsPathBudgetOnSharedTargets() {
    // For facts and other, only other is shared. Its two paths fit within ten steps.
    var limited = SemanticQueryCompiler.createWithPathSearchLimit(10);
    var result = limited.listDimensions(model, List.of("both"), "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    assertEquals(
        List.of("other.id", "other.bucket"),
        result.getValue().stream().map(c -> c.getDataset() + "." + c.getField().name()).toList());
    assertEquals(List.of(List.of("first"), List.of("second")), result.getValue().get(0).getPaths());
  }

  @Test
  void listsPathChoicesInRelationshipDeclarationOrder() {
    String dataset =
        """
        - name: %s
          source: SELECT 1 AS id
          fields: [{name: id, expression: {dialects: [{dialect: TRINO, expression: source.id}]}}]
          metrics: [{name: n, expression: {dialects: [{dialect: TRINO, expression: 'COUNT(*)'}]}}]
        """;
    var routes =
        load(
            "version: 0.3.0.dev0\nname: routes\ndatasets:\n"
                + dataset.formatted("facts")
                + dataset.formatted("other")
                + dataset.formatted("alternative")
                + dataset.formatted("mid")
                + dataset.formatted("dim")
                + """
relationships:
- {name: first, from: facts, to: mid, from_columns: [id], to_columns: [id]}
- {name: last, from: mid, to: dim, from_columns: [id], to_columns: [id]}
- {name: direct, from: facts, to: dim, from_columns: [id], to_columns: [id]}
- {name: alt, from: facts, to: alternative, from_columns: [id], to_columns: [id]}
- {name: second, from: alternative, to: dim, from_columns: [id], to_columns: [id]}
- {name: other_alt, from: other, to: alternative, from_columns: [id], to_columns: [id]}
- {name: other_mid, from: other, to: mid, from_columns: [id], to_columns: [id]}
""");
    var candidates = compiler.listDimensions(routes, List.of("facts.n"), "trino");
    assertTrue(candidates.isSuccess(), () -> candidates.getDiagnostics().toString());
    var dim =
        candidates.getValue().stream()
            .filter(c -> c.getDataset().equals("dim"))
            .findFirst()
            .orElseThrow();
    assertEquals(
        List.of(List.of("first", "last"), List.of("direct"), List.of("alt", "second")),
        dim.getPaths());
    for (var selected : List.of(List.of("facts.n", "other.n"), List.of("other.n", "facts.n"))) {
      var shared =
          compiler.listDimensions(routes, selected, "trino").getValue().stream()
              .filter(c -> c.getDataset().equals("dim"))
              .findFirst()
              .orElseThrow();
      assertEquals(List.of(List.of("last"), List.of("second")), shared.getPaths());
    }
  }

  @Test
  void bindsFieldDefinitionsBeforeReportingAnUnknownFunction() throws Exception {
    fails(
        "{\"metrics\":[\"facts.n\"],\"filter\":\"vendor_function(facts.unavailable)\"}",
        "E_MISSING_EXPRESSION");
    fails(
        "{\"metrics\":[\"facts.n\"],\"filter\":\"vendor_function(facts.invalid)\"}",
        "E_INVALID_MODEL");
    fails(
        "{\"dimensions\":[{\"expression\":\"vendor_function(facts.unavailable)\",\"alias\":\"x\"}],\"extensions\":[\"dimension-expressions\"]}",
        "E_MISSING_EXPRESSION");
    fails(
        "{\"metrics\":[\"facts.n\"],\"filter\":\"vendor_function(facts.id)\"}",
        "E_INVALID_EXPRESSION");
  }

  @Test
  void detectsGroupingAggregatesInsideWindowInputs() throws Exception {
    for (String expression :
        List.of("RANK() OVER (ORDER BY SUM(facts.id))", "SUM(SUM(facts.id)) OVER ()")) {
      fails(
          "{\"metrics\":[\"facts.n\"],\"filter\":\"" + expression + " > 0\"}",
          "E_AGGREGATE_IN_WHERE");
    }
    fails(
        "{\"metrics\":[\"facts.n\"],\"filter\":\"SUM(facts.id) OVER () > 0\"}",
        "E_WINDOW_IN_WHERE");
  }

  @Test
  void recognizesWindowOnlyFunctionsBeforeSqlGeneration() throws Exception {
    for (String expression :
        List.of("ROW_NUMBER()", "system.builtin.dense_rank()", "LEAD(facts.id)")) {
      fails(
          "{\"metrics\":[\"facts.n\"],\"filter\":\"" + expression + " = 1\"}", "E_WINDOW_IN_WHERE");
    }
    fails("{\"dimensions\":[\"facts.ranked\"]}", "E_INVALID_MODEL");
    fails("{\"metrics\":[\"facts.next_measure\"]}", "E_UNSUPPORTED_WINDOW");
    fails("{\"metrics\":[\"previous_id\"]}", "E_DEFERRED_WINDOWED_METRIC");
    fails(
        "{\"metrics\":[\"facts.n\"],\"filter\":\"acme.report.row_number() = 1\"}",
        "E_INVALID_EXPRESSION");
  }

  @Test
  void scopesAdditionalAggregateClassificationToTheDeclaredDialect() throws Exception {
    var selection = query("{\"metrics\":[\"facts.n\"],\"filter\":\"geo_mean(facts.id) > 0\"}");
    for (String dialect : List.of("TRINO", "SPARK")) {
      var declared =
          load(
              """
version: 0.3.0.dev0
name: custom
datasets:
- name: facts
  source: SELECT 1 AS id
  fields: [{name: id, expression: {dialects: [{dialect: TRINO, expression: source.id}]}}]
  metrics: [{name: n, expression: {dialects: [{dialect: TRINO, expression: 'COUNT(*)'}]}}]
nonportable_extensions:
- vendor_name: GRAVITINO
  data: {aggregate_functions: {%s: [geo_mean]}}
"""
                  .formatted(dialect));
      String code = dialect.equals("TRINO") ? "E_AGGREGATE_IN_WHERE" : "E_INVALID_EXPRESSION";
      assertEquals(
          code, compiler.compile(declared, selection, "trino").getDiagnostics().get(0).getCode());
      assertEquals(
          code, compiler.explain(declared, selection, "trino").getDiagnostics().get(0).getCode());
    }
  }

  @Test
  void validatesOutputAliasSpellingAndLength() throws Exception {
    ObjectMapper json = new ObjectMapper();
    for (String alias : List.of("\"\"", "not quoted", "\"bad\"quote\"", "x".repeat(129))) {
      String token = json.writeValueAsString(alias);
      fails("{\"metrics\":[{\"metric\":\"facts.n\",\"alias\":" + token + "}]}", "E_INVALID_QUERY");
      fails(
          "{\"dimensions\":[{\"field\":\"facts.id\",\"alias\":" + token + "}]}", "E_INVALID_QUERY");
    }
    for (String alias :
        List.of("CURRENT_DATE", "\"a\"\"b\"", "\"地域 名\"", "\"" + "𐐀".repeat(128) + "\"")) {
      var selected =
          query(
              "{\"metrics\":[{\"metric\":\"facts.n\",\"alias\":"
                  + json.writeValueAsString(alias)
                  + "}]}");
      assertTrue(compiler.compile(model, selected, "trino").isSuccess(), alias);
    }
  }

  @Test
  void invalidRequiredSelectorsTakePriorityOverOtherBindingErrors() throws Exception {
    String wrong = "{\"field\":\"other.id\",\"using\":[\"channel\"]}";
    for (String other : List.of("\"facts.id\"", "\"missing.id\"")) {
      for (String dims : List.of(wrong + "," + other, other + "," + wrong)) {
        fails("{\"metrics\":[\"facts.n\"],\"dimensions\":[" + dims + "]}", "E_INVALID_QUERY");
      }
    }
  }

  @Test
  void validatesTheSelectorBeforeExpandingItsTargetField() throws Exception {
    for (String request :
        List.of(
            """
            {"metrics":["facts.n"],"dimensions":[{"field":"other.unavailable","using":["%s"]}]}
            """,
            """
            {"metrics":["facts.n"],"filter":"other.unavailable > 0","filter_using":["%s"]}
            """,
            """
            {"metrics":["facts.n"],"extensions":["dimension-expressions"],"dimensions":[
              {"expression":"other.unavailable + 1","alias":"v","using":["%s"]}]}
            """,
            """
            {"dimensions":["facts.id",{"field":"other.unavailable","using":["%s"]}]}
            """)) {
      fails(request.formatted("channel"), "E_INVALID_QUERY");
      fails(request.formatted("first"), "E_MISSING_EXPRESSION");
    }
  }

  @Test
  void validatesTheSelectorFromAKnownHomeWhenItsMetricFailsToBind() throws Exception {
    String request =
        """
        {"metrics":["%s"],"dimensions":[{"field":"other.id","using":["%s"]}]}
        """;
    for (String metric : List.of("facts.missing", "mixed_errors")) {
      fails(request.formatted(metric, "channel"), "E_INVALID_QUERY");
      fails(request.formatted(metric, "first"), "E_MISSING_EXPRESSION");
    }
    fails(request.formatted("facts.unknown", "channel"), "E_NAME_NOT_FOUND");
    fails(request.formatted("unknown_input", "channel"), "E_INVALID_MODEL");
  }

  @Test
  void keepsNativeConversionsUnderTheirGuards() throws Exception {
    var query =
        query(
            """
            {"metrics":["facts.n"],"filter":"IF(facts.id = 1, facts.parsed IS NULL, TRUE)"}
            """);
    var result = compiler.compile(model, query, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertTrue(sql.indexOf("date_parse") > sql.indexOf("WHERE IF"), sql);
    assertFalse(sql.contains("_ossie_field_"), sql);
  }

  @Test
  void determinesTheDimensionOnlyAnchorBeforeApplyingSelectors() throws Exception {
    var cyclic =
        load(
            """
version: 0.3.0.dev0
name: cycle
datasets:
- name: a
  source: SELECT 1 AS id
  fields: [{name: id, expression: {dialects: [{dialect: TRINO, expression: source.id}]}}]
- name: b
  source: SELECT 1 AS id
  fields: [{name: id, expression: {dialects: [{dialect: TRINO, expression: source.id}]}}]
relationships:
- {name: ab, from: a, to: b, from_columns: [id], to_columns: [id]}
- {name: ba, from: b, to: a, from_columns: [id], to_columns: [id]}
""");
    for (String path : List.of("", ",\"using\":[\"ab\"]", ",\"using\":[\"ba\"]")) {
      var selection =
          query("{\"dimensions\":[\"a.id\",{\"field\":\"b.id\",\"alias\":\"bi\"" + path + "}]}");
      assertEquals(
          "E_AMBIGUOUS_PATH",
          compiler.compile(cyclic, selection, "trino").getDiagnostics().get(0).getCode());
      assertEquals(
          "E_AMBIGUOUS_PATH",
          compiler.explain(cyclic, selection, "trino").getDiagnostics().get(0).getCode());
    }
  }

  @Test
  void reportsKnownInvalidOrderingBeforeSpendingTheSearchBudget() throws Exception {
    var selection =
        query(
            """
            {"dimensions":[{"field":"other.id","using":["first"]}],"metrics":["facts.n"],
             "order_by":[{"output":"missing"}]}
            """);
    var limited = SemanticQueryCompiler.createWithPathSearchLimit(0);
    var diagnostic = limited.compile(model, selection, "trino").getDiagnostics().get(0);
    assertEquals("E_INVALID_QUERY", diagnostic.getCode());
    assertEquals("order_by", diagnostic.getLocation());
    assertEquals(
        diagnostic.getCode(),
        limited.explain(model, selection, "trino").getDiagnostics().get(0).getCode());
  }

  @Test
  void checksSelectorsOnReachableTargetsBeforeIndependentReachabilityErrors() throws Exception {
    String wrong = "{\"field\":\"other.id\",\"alias\":\"other_id\",\"using\":[\"channel\"]}";
    fails(
        "{\"metrics\":[\"facts.n\"],\"dimensions\":["
            + wrong
            + "],\"filter\":\"unrelated.id > 0\"}",
        "E_INVALID_QUERY");
    for (String dims : List.of(wrong + ",\"unrelated.id\"", "\"unrelated.id\"," + wrong)) {
      fails("{\"metrics\":[\"facts.n\"],\"dimensions\":[" + dims + "]}", "E_INVALID_QUERY");
    }
  }

  @Test
  void computesNamedVolatileFieldsOncePerSourceRow() throws Exception {
    var selected =
        query(
            """
            {"dimensions":["facts.coin"],"filter":"FACTS.COIN","metrics":["facts.n"]}
            """);
    var result = compiler.compile(model, selected, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    String sql = result.getValue().getSql();
    assertEquals(1, sql.split("RAND\\(\\)", -1).length - 1, sql);
    assertTrue(sql.contains("WHERE \"facts\".\"_ossie_field_0\""), sql);
    assertTrue(sql.contains("GROUP BY \"facts\".\"_ossie_field_0\""), sql);
  }

  @Test
  void sharesNativeFieldCallsWithDeploymentDependentVolatility() throws Exception {
    for (String field : List.of("opaque", "partial")) {
      var selection =
          query(
              """
              {"dimensions":["facts.%s"],"metrics":["facts.n"],"filter":"facts.%s"}
              """
                  .formatted(field, field));
      var result = compiler.compile(model, selection, "trino");
      assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
      String sql = result.getValue().getSql().toLowerCase(Locale.ROOT);
      String call = field.equals("opaque") ? "\"my_coin\"()" : "\"builtin\".\"rand\"()";
      assertEquals(sql.indexOf(call), sql.lastIndexOf(call), sql);
      assertTrue(sql.contains(call), sql);
    }
  }

  @Test
  void sharesBothTheValueAndTheFailureOfASampledField() throws Exception {
    for (String field : List.of("bounded", "sampled_array")) {
      var selection =
          query(
              """
{"dimensions":[{"field":"facts.%s","alias":"a"},{"field":"facts.%s","alias":"b"}],"metrics":["facts.n"]}
"""
                  .formatted(field, field));
      var result = compiler.compile(model, selection, "trino");
      assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
      String sql = result.getValue().getSql().toLowerCase(Locale.ROOT);
      assertEquals(1, sql.split("\"random\"\\(", -1).length - 1, sql);
    }
  }

  @Test
  void reusesVolatileMetricValuesAcrossAliases() throws Exception {
    for (String ref : List.of("facts.random_sum", "random_final")) {
      var selected =
          query(
              """
{"metrics":[{"metric":"%s","alias":"a"},{"metric":"%s","alias":"b"}],"order_by":[{"output":"b"}]}
"""
                  .formatted(ref, ref.toUpperCase(Locale.ROOT)));
      var result = compiler.compile(model, selected, "trino");
      assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
      String sql = result.getValue().getSql().toUpperCase(Locale.ROOT);
      assertEquals(1, sql.split("RAND\\(\\)", -1).length - 1, sql);
      assertEquals(
          List.of("a", "b"),
          result.getValue().getColumns().stream().map(OutputColumn::getName).toList());
    }
  }

  @Test
  void reportsInvalidExplicitSelectorBeforeAmbiguityInEitherOrder() throws Exception {
    String implicit = "{\"field\":\"other.id\",\"alias\":\"other_id\"}";
    String invalid = "{\"field\":\"third.id\",\"alias\":\"third_id\",\"using\":[\"first\"]}";
    for (String dims : List.of(implicit + "," + invalid, invalid + "," + implicit)) {
      fails("{\"metrics\":[\"facts.n\"],\"dimensions\":[" + dims + "]}", "E_INVALID_QUERY");
    }
  }

  @Test
  void bindsTrinoFormatInModelMetricsAndFilters() throws Exception {
    var selection =
        query("""
            {"metrics":["formatted_sum"],"filter":"format('%s', facts.id) = '1'"}
            """);
    var compiled = compiler.compile(model, selection, "trino");
    assertTrue(compiled.isSuccess(), () -> compiled.getDiagnostics().toString());
    assertTrue(compiler.explain(model, selection, "trino").isSuccess());
    var choices = compiler.listDimensions(model, List.of("formatted_sum"), "trino");
    assertTrue(choices.isSuccess(), () -> choices.getDiagnostics().toString());
    assertTrue(
        choices.getValue().stream()
            .anyMatch(c -> c.getDataset().equals("facts") && c.getField().name().equals("id")));
    fails(
        "{\"metrics\":[\"facts.n\"],\"filter\":\"system.builtin.format('%s', facts.id) = '1'\"}",
        "E_INVALID_EXPRESSION");
  }

  @Test
  void compilesAndExplainsLongFilterTokens() {
    var system =
        load("""
            version: 0.3.0.dev0
            name: long_filters
            datasets:
            - name: system
              source: SELECT 1 AS id
              fields: [{name: id, expression: {dialects: [{dialect: TRINO, expression: source.id}]}}]
              metrics: [{name: n, expression: {dialects: [{dialect: TRINO, expression: 'COUNT(*)'}]}}]
            """);
    List<String> filters = new ArrayList<>();
    for (String body : longLiteralBodies()) {
      filters.add("system.id = 1 AND length('" + body + "') > 0");
    }
    String trivia = longSqlTrivia();
    filters.add("system.builtin" + trivia + ".abs(system.id) = 1");
    filters.add("system.id" + trivia + "= 1");
    var json = new ObjectMapper();
    var query = json.createObjectNode();
    query.putArray("metrics").add("system.n");
    for (String filter : filters) {
      var selection = SemanticQuery.fromJson(query.put("filter", filter));
      var compiled = compiler.compile(system, selection, "trino");
      assertTrue(compiled.isSuccess(), () -> compiled.getDiagnostics().toString());
      var explained = compiler.explain(system, selection, "trino");
      assertTrue(explained.isSuccess(), () -> explained.getDiagnostics().toString());
      var predicate = json.valueToTree(explained.getValue()).findValue("predicate");
      assertEquals(filter, predicate.asText());
    }
  }

  @Test
  void acceptsRecognizedTrinoScalarFunctionsInFilters() throws Exception {
    for (String predicate :
        List.of(
            "CARDINALITY(SHUFFLE(ARRAY[1,2])) = 2",
            "regexp_like(CAST(facts.id AS VARCHAR), '^1$')",
            "json_extract_scalar(CAST(facts.id AS JSON), '$') = '1'",
            "UUID() IS NOT NULL",
            "system.builtin.objectid() IS NOT NULL",
            "OBJECTID('000000000000000000000001') IS NOT NULL")) {
      var selection = query("{\"metrics\":[\"facts.n\"],\"filter\":\"" + predicate + "\"}");
      var result = compiler.compile(model, selection, "trino");
      assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
      assertTrue(compiler.explain(model, selection, "trino").isSuccess());
    }
    fails(
        "{\"metrics\":[\"facts.n\"],\"filter\":\"acme.report.uuid() IS NOT NULL\"}",
        "E_INVALID_EXPRESSION");
  }

  @Test
  void recordsEachDeclaredHomeFieldOnceInExplain() throws Exception {
    var selection =
        query(
            """
            {"dimensions":["FACTS.ID","FACTS.MIXED","FACTS.\\"MiXeD\\"",
              {"field":"other.bucket","using":["first"]}],"metrics":["facts.n"]}
            """);
    var explained = compiler.explain(model, selection, "trino");
    assertTrue(explained.isSuccess(), () -> explained.getDiagnostics().toString());
    ObjectMapper json = new ObjectMapper();
    var fields = json.valueToTree(explained.getValue()).findValue("fields");
    assertEquals(json.valueToTree(List.of("facts.id", "facts.mixed", "facts.\"MiXeD\"")), fields);
  }

  @Test
  void distinguishesQualifiedUserFunctionsFromBuiltIns() throws Exception {
    var filter =
        fails(
            "{\"metrics\":[\"facts.n\"],\"filter\":\"acme.report.abs(facts.id) > 0\"}",
            "E_INVALID_EXPRESSION");
    assertTrue(filter.getMessage().toLowerCase(Locale.ROOT).contains("acme.report.abs"));
    var metric = fails("{\"metrics\":[\"udf_sum\"]}", "E_INVALID_EXPRESSION");
    assertTrue(metric.getMessage().toLowerCase(Locale.ROOT).contains("acme.report.sum"));
    var builtin =
        query("{\"metrics\":[\"facts.n\"],\"filter\":\"system.builtin.abs(facts.id) > 0\"}");
    assertTrue(compiler.compile(model, builtin, "trino").isSuccess());
  }

  @Test
  void resolvesPathSelectorsAndListsBothAlternatives() throws Exception {
    var problem =
        fails("{\"metrics\":[\"FACTS.N\"],\"dimensions\":[\"OTHER.ID\"]}", "E_AMBIGUOUS_PATH");
    assertTrue(problem.getMessage().contains("first") && problem.getMessage().contains("second"));
    var selected =
        query(
            """
            {"metrics":["FACTS.N"],"dimensions":[{"field":"OTHER.ID","using":["FIRST"]}],
             "inner_join":["FIRST"],"filter":"FACTS.ID > 0"}
            """);
    var result = compiler.compile(model, selected, "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    assertTrue(result.getValue().getSql().contains("INNER JOIN"));
  }

  @Test
  void requiresAllHomesOfEachMetricToReachTheDimension() throws Exception {
    fails("{\"metrics\":[\"BOTH\"],\"dimensions\":[\"facts.id\"]}", "E_NO_PATH");
    fails(
        "{\"metrics\":[\"BOTH\",\"facts.n\"],\"dimensions\":[\"facts.id\"]}",
        "E_PARTIAL_DIMENSION_REACHABILITY");
  }

  @Test
  void reportsInvalidDimensionScopeBeforeFunctionOrMemberErrors() throws Exception {
    for (String expression :
        List.of(
            "foo(facts.id) + other.id",
            "facts.unavailable + other.id",
            "missing.id + facts.id + other.id")) {
      var error =
          fails(
              """
{"dimensions":[{"expression":"%s","alias":"combined"}],"extensions":["dimension-expressions"]}
"""
                  .formatted(expression),
              "E_INVALID_QUERY");
      assertEquals("combined", error.getMember());
    }
  }

  @Test
  void confinesEachComputedDimensionToOneDataset() throws Exception {
    fails(
        """
{"metrics":["facts.n"],"dimensions":[{"expression":"facts.id + other.id","alias":"sum_id"}],
 "extensions":["dimension-expressions"]}
""",
        "E_INVALID_QUERY");
  }

  @Test
  void skipsNonscalarFieldsDuringDiscovery() throws Exception {
    fails("{\"dimensions\":[\"facts.invalid\"]}", "E_INVALID_MODEL");
    fails("{\"dimensions\":[\"facts.approximate\"]}", "E_INVALID_MODEL");
    var result = compiler.listDimensions(model, List.of("FACTS.N"), "trino");
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().toString());
    assertFalse(
        result.getValue().stream()
            .anyMatch(c -> List.of("invalid", "approximate").contains(c.getField().name())));
  }
}
