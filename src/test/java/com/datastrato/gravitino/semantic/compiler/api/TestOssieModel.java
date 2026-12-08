/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.internal.binding.ModelIndex;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TestOssieModel {
  private static final String MODEL =
      "version: future\nname: sales\ndatasets:\n  - name: orders\n"
          + "    source: SELECT * FROM sales.mart.orders\n"
          + "    metrics: [{name: total, expression: {sql: 'SUM(amount)'}}]\n";

  private static final String MODEL_WITH_CASE_VARIANTS =
      """
      version: 0.3.0.dev0
      name: sales
      datasets:
        - name: orders
          source: sales.orders
          primary_key: [id]
          fields: [{name: id, expression: {sql: id}}]
        - name: ORDERS
          source: sales.orders
          primary_key: [id]
          fields: [{name: id, expression: {sql: id}}]
      relationships:
        - {name: parent, from: orders, to: ORDERS, from_columns: [id], to_columns: [id]}
        - {name: PARENT, from: ORDERS, to: orders, from_columns: [id], to_columns: [id]}
      metrics:
        - {name: total, expression: {sql: COUNT(orders.id)}}
        - {name: TOTAL, expression: {sql: COUNT(ORDERS.id)}}
      """;

  @Test
  void vendorFormsProduceTheSameBindingWithoutDependingOnGravitino() {
    String old =
        "custom_extensions: [{vendor_name: GRAVITINO, data:"
            + " '{\"aggregate_functions\":{\"trino\":[\"Geo_Mean\"]}}'}]\n";
    String current =
        "nonportable_extensions: [{vendor_name: GRAVITINO, data: {aggregate_functions: {TRINO:"
            + " [geo_mean]}}}]\n";
    for (String form : List.of(old, current)) {
      Result<OssieModel> loaded = OssieModel.parse(MODEL + form);
      assertTrue(loaded.isSuccess());
      assertTrue(loaded.getDiagnostics().isEmpty());
      OssieModel model = loaded.getValue();
      assertEquals("future", model.version());
      assertEquals("SELECT * FROM sales.mart.orders", model.datasets().get(0).source());
      assertEquals("total", model.datasets().get(0).metrics().get(0).name());
      assertEquals(Set.of("GEO_MEAN"), model.aggregateFunctions("trino"));
      assertTrue(model.aggregateFunctions("spark").isEmpty());
    }
    assertEquals(
        "E_INVALID_MODEL",
        OssieModel.parse(MODEL + old + current).getDiagnostics().get(0).getCode());
  }

  @Test
  void rejectsUnknownFieldsWithTheirLocation() {
    Result<OssieModel> result = OssieModel.parse(MODEL + "    foo: 1\n");
    assertFalse(result.isSuccess());
    assertNull(result.getValue());
    assertEquals("future", result.getMetadata().getOssieVersion());
    assertEquals("E_INVALID_MODEL", result.getDiagnostics().get(0).getCode());
    assertEquals("$.datasets[0].foo", result.getDiagnostics().get(0).getLocation());
  }

  @Test
  void validatesReferencesBeforeExposingTheIndexAndDistinguishesMalformedText() throws Exception {
    for (String document :
        List.of(MODEL, new ObjectMapper(new YAMLFactory()).readTree(MODEL).toString())) {
      Result<OssieModel> result = OssieModel.parse(document);
      assertTrue(result.isSuccess());
      assertSame(result.getValue().index(), result.getValue().index());
      assertEquals("future", result.getMetadata().getOssieVersion());
    }
    Result<OssieModel> invalid = OssieModel.parse(MODEL + "    primary_key: [missing]\n");
    assertNull(invalid.getValue());
    assertEquals("E_INVALID_MODEL", invalid.getDiagnostics().get(0).getCode());
    assertEquals("orders.missing", invalid.getDiagnostics().get(0).getMember());
    assertEquals("future", invalid.getMetadata().getOssieVersion());
    for (String malformed : List.of("", "datasets: [", "{\"version\":")) {
      Result<OssieModel> result = OssieModel.parse(malformed);
      assertEquals("E_INVALID_INPUT", result.getDiagnostics().get(0).getCode());
      assertEquals("$", result.getDiagnostics().get(0).getLocation());
      assertNull(result.getValue());
      assertNull(result.getMetadata().getOssieVersion());
    }
  }

  @Test
  void resolvesKeyListsToTheirDeclaredFieldNamesAtLoad() {
    String input =
        MODEL
            + "    fields: [{name: Id, expression: {sql: source.customer_key}}]\n"
            + "    primary_key: [ID]\n    unique_keys: [[id]]\n"
            + "relationships: [{name: parent, from: orders, to: orders,"
            + " from_columns: [iD], to_columns: [ID]}]\n";
    Result<OssieModel> result = OssieModel.parse(input);
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    OssieModel.Dataset orders = result.getValue().datasets().get(0);
    OssieModel.Relationship parent = result.getValue().relationships().get(0);
    assertEquals(List.of("Id"), orders.primaryKey());
    assertEquals(List.of(List.of("Id")), orders.uniqueKeys());
    assertEquals(List.of("Id"), parent.fromColumns());
    assertEquals(List.of("Id"), parent.toColumns());
    assertEquals("Id", result.getValue().index().field("orders", "ID").name());
    for (String list :
        List.of("primary_key: [ID]", "unique_keys: [[id]]", "from_columns: [iD]", "to_columns: [ID]")) {
      Result<OssieModel> invalid =
          OssieModel.parse(input.replace(list, list.replaceAll("(?i)id", "missing")));
      assertEquals("E_INVALID_MODEL", invalid.getDiagnostics().get(0).getCode());
      assertEquals("orders.missing", invalid.getDiagnostics().get(0).getMember());
    }
  }

  @Test
  void rejectsRepeatedResolvedFieldsWithinOneKey() {
    String dataset = MODEL + "    fields: [{name: Id, expression: {sql: id}}]\n";
    for (String repeated : List.of("Id", "ID", "'\"ID\"'")) {
      String fields = "[Id, " + repeated + "]";
      assertRepeatedKeyAt(dataset + "    primary_key: " + fields, "$.datasets[0].primary_key[1]");
      assertRepeatedKeyAt(
          dataset + "    unique_keys: [[Id], " + fields + "]", "$.datasets[0].unique_keys[1][1]");
    }
  }

  private static void assertRepeatedKeyAt(String document, String location) {
    Result<OssieModel> loaded = OssieModel.parse(document);
    assertFalse(loaded.isSuccess());
    Diagnostic error = loaded.getDiagnostics().get(0);
    assertEquals("E_INVALID_MODEL", error.getCode());
    assertEquals(location, error.getLocation());
    assertEquals("orders.Id", error.getMember());
  }

  @Test
  void allowsOverlappingKeyDeclarationsAndRepeatedRelationshipColumns() {
    String input =
        MODEL
            + "    fields: [{name: id, expression: {sql: id}},"
            + " {name: seq, expression: {sql: seq}}]\n"
            + "    primary_key: [id, seq]\n    unique_keys: [[id], [ID]]\n"
            + "relationships: [{name: parent, from: orders, to: orders,"
            + " from_columns: [id, ID], to_columns: [id, seq]}]\n";
    Result<OssieModel> result = OssieModel.parse(input);
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    OssieModel.Dataset orders = result.getValue().datasets().get(0);
    assertEquals(List.of("id", "seq"), orders.primaryKey());
    assertEquals(List.of(List.of("id"), List.of("id")), orders.uniqueKeys());
    assertEquals(List.of("id", "id"), result.getValue().relationships().get(0).fromColumns());
  }

  @Test
  void relationshipEndpointsMustMatchDeclaredDatasetSpelling() {
    String input =
        MODEL
            + "    fields: [{name: id, expression: {sql: id}}]\n"
            + "relationships: [{name: parent, from: orders, to: orders,"
            + " from_columns: [id], to_columns: [id]}]\n";
    Result<OssieModel> exact = OssieModel.parse(input);
    assertTrue(exact.isSuccess(), exact.getDiagnostics().toString());

    for (String endpoint : List.of("from", "to")) {
      String mismatch = input.replace(endpoint + ": orders", endpoint + ": ORDERS");
      Result<OssieModel> result = OssieModel.parse(mismatch);
      assertFalse(result.isSuccess(), endpoint);
      Diagnostic error = result.getDiagnostics().get(0);
      assertEquals("E_INVALID_MODEL", error.getCode());
      assertEquals("$.relationships[0]." + endpoint, error.getLocation());
      assertEquals("ORDERS", error.getMember());
    }
  }

  @Test
  void indexesCaseDistinctDatasetRelationshipAndModelMetricNames() {
    Result<OssieModel> result = OssieModel.parse(MODEL_WITH_CASE_VARIANTS);
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    ModelIndex index = result.getValue().index();
    assertEquals(List.of("orders", "ORDERS"), index.datasetNames());
    assertEquals("ORDERS", index.relationship("parent").to());
    assertEquals("orders", index.relationship("PARENT").to());
    assertEquals(
        List.of("parent"),
        index.outgoing("orders").stream().map(OssieModel.Relationship::name).toList());
    assertEquals(
        List.of("PARENT"),
        index.outgoing("ORDERS").stream().map(OssieModel.Relationship::name).toList());
    assertEquals("total", index.metric("total").name());
    assertEquals("TOTAL", index.metric("TOTAL").name());
  }

  @Test
  void looksUpModelAndDatasetMetricsInTheirOwnScopes() {
    String dataset = MODEL + "    fields: [{name: amount, expression: {sql: amount}}]\n";
    Result<OssieModel> datasetOnly = OssieModel.parse(dataset);
    assertTrue(datasetOnly.isSuccess(), datasetOnly.getDiagnostics().toString());
    assertNull(datasetOnly.getValue().index().metric("orders.total"));

    Result<OssieModel> both =
        OssieModel.parse(
            dataset + "metrics: [{name: orders.total, expression: {sql: 'MAX(orders.amount)'}}]\n");
    assertTrue(both.isSuccess(), both.getDiagnostics().toString());
    ModelIndex index = both.getValue().index();
    OssieModel.Member datasetMetric = index.datasetMetric("orders", "TOTAL");
    OssieModel.Member modelMetric = index.metric("orders.total");
    assertEquals("SUM(amount)", datasetMetric.document().at("/expression/sql").textValue());
    assertEquals("MAX(orders.amount)", modelMetric.document().at("/expression/sql").textValue());
  }

  @Test
  void rejectsExactDuplicateDatasetRelationshipAndModelMetricNames() {
    assertDuplicateNameAt("orders", "$.datasets[1].name");
    assertDuplicateNameAt("parent", "$.relationships[1].name");
    assertDuplicateNameAt("total", "$.metrics[1].name");
  }

  private static void assertDuplicateNameAt(String name, String location) {
    String duplicate = MODEL_WITH_CASE_VARIANTS.replace(name.toUpperCase(Locale.ROOT), name);
    Result<OssieModel> result = OssieModel.parse(duplicate);
    assertFalse(result.isSuccess(), name);
    Diagnostic error = result.getDiagnostics().get(0);
    assertEquals("E_INVALID_MODEL", error.getCode());
    assertEquals(name, error.getMember());
    assertEquals(location, error.getLocation());
  }

  @Test
  void rejectsAmbiguousKeyFieldsInEitherDeclarationOrder() {
    String id = "{name: id, expression: {sql: source.order_id}}";
    String upperId = "{name: ID, expression: {sql: source.legacy_id}}";
    for (String fields : List.of(id + ", " + upperId, upperId + ", " + id)) {
      String input = MODEL + "    fields: [" + fields + "]\n    primary_key: [ID]\n";
      Result<OssieModel> result = OssieModel.parse(input);
      assertFalse(result.isSuccess());
      Diagnostic error = result.getDiagnostics().get(0);
      assertEquals("E_INVALID_MODEL", error.getCode());
      assertEquals("$.datasets[0].fields[1].name", error.getLocation());
    }
  }

  @Test
  void checksFieldAndMetricDeclarationsInTheSameNamespace() {
    String input = MODEL + "    fields: [{name: '\"TOTAL\"', expression: {sql: source.amount}}]\n";
    Result<OssieModel> result = OssieModel.parse(input);
    assertFalse(result.isSuccess());
    Diagnostic duplicate = result.getDiagnostics().get(0);
    assertEquals("E_INVALID_MODEL", duplicate.getCode());
    assertEquals("$.datasets[0].metrics[0].name", duplicate.getLocation());
    assertEquals("orders.total", duplicate.getMember());

    Result<OssieModel> metricAsKey = OssieModel.parse(MODEL + "    primary_key: [TOTAL]\n");
    Diagnostic unknownField = metricAsKey.getDiagnostics().get(0);
    assertEquals("E_INVALID_MODEL", unknownField.getCode());
    assertEquals("$.datasets[0].primary_key[0]", unknownField.getLocation());
  }

  @Test
  void resolvesQuotedFieldNamesInKeysAndIndexLookups() {
    String input =
        MODEL
            + "    fields:\n"
            + "      - {name: id, expression: {sql: source.order_id}}\n"
            + "      - {name: '\"id\"', expression: {sql: source.legacy_id}}\n"
            + "      - {name: '\"a\"\"b\"', expression: {sql: source.other_id}}\n"
            + "    primary_key: ['\"ID\"']\n"
            + "    unique_keys: [['\"id\"', id], ['\"a\"\"b\"']]\n"
            + "relationships: [{name: parent, from: orders, to: orders,"
            + " from_columns: ['\"id\"'], to_columns: ['\"ID\"']}]\n";
    Result<OssieModel> result = OssieModel.parse(input);
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    OssieModel.Dataset orders = result.getValue().datasets().get(0);
    OssieModel.Relationship parent = result.getValue().relationships().get(0);
    assertEquals(List.of("id"), orders.primaryKey());
    assertEquals(List.of(List.of("\"id\"", "id"), List.of("\"a\"\"b\"")), orders.uniqueKeys());
    assertEquals(List.of("\"id\""), parent.fromColumns());
    assertEquals(List.of("id"), parent.toColumns());
    ModelIndex index = result.getValue().index();
    for (String reference : List.of("id", "ID", "\"ID\"")) {
      assertEquals("id", index.field("orders", reference).name(), reference);
    }
    assertEquals("\"id\"", index.field("orders", "\"id\"").name());
    assertEquals("\"a\"\"b\"", index.field("orders", "\"a\"\"b\"").name());
    assertNull(index.field("orders", "\"Id\""));
  }

  @Test
  void resultCarriesIndependentBuildAndModelVersions() {
    OutputColumn column = new OutputColumn("area", "customers.region", "String");
    List<OutputColumn> columns = new ArrayList<>(List.of(column));
    Result<CompiledQuery> result =
        Result.success(new CompiledQuery("sql", columns), new CompilationMetadata("future"));
    assertFalse(result.getMetadata().getCompilerVersion().trim().isEmpty());
    assertEquals("future", result.getMetadata().getOssieVersion());
    assertEquals("customers.region", result.getValue().getColumns().get(0).getMember());
    assertEquals("area", column.getName());
    assertEquals("String", column.getDeclaredType());
    columns.clear();
    assertEquals("sql", result.getValue().getSql());
    assertEquals(1, result.getValue().getColumns().size());
    assertThrows(UnsupportedOperationException.class, () -> result.getValue().getColumns().clear());
  }
}
