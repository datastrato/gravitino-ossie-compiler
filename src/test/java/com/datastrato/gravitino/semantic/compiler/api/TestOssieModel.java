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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TestOssieModel {
  private static final String MODEL =
      "version: future\nname: sales\ndatasets:\n  - name: orders\n"
          + "    source: SELECT * FROM sales.mart.orders\n"
          + "    metrics: [{name: total, expression: {sql: 'SUM(amount)'}}]\n";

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
    for (String list :
        List.of("primary_key: [ID]", "unique_keys: [[id]]", "from_columns: [iD]", "to_columns: [ID]")) {
      Result<OssieModel> invalid =
          OssieModel.parse(input.replace(list, list.replaceAll("(?i)id", "missing")));
      assertEquals("E_INVALID_MODEL", invalid.getDiagnostics().get(0).getCode());
      assertEquals("orders.missing", invalid.getDiagnostics().get(0).getMember());
    }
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
  void resolvesQuotedKeysToTheFieldWithMatchingCase() {
    String input =
        MODEL
            + "    fields:\n"
            + "      - {name: id, expression: {sql: source.order_id}}\n"
            + "      - {name: '\"id\"', expression: {sql: source.legacy_id}}\n"
            + "      - {name: '\"a\"\"b\"', expression: {sql: source.other_id}}\n"
            + "    primary_key: ['\"ID\"']\n"
            + "    unique_keys: [['\"id\"'], ['\"a\"\"b\"']]\n"
            + "relationships: [{name: parent, from: orders, to: orders,"
            + " from_columns: ['\"id\"'], to_columns: ['\"ID\"']}]\n";
    Result<OssieModel> result = OssieModel.parse(input);
    assertTrue(result.isSuccess(), result.getDiagnostics().toString());
    OssieModel.Dataset orders = result.getValue().datasets().get(0);
    OssieModel.Relationship parent = result.getValue().relationships().get(0);
    assertEquals(List.of("id"), orders.primaryKey());
    assertEquals(List.of(List.of("\"id\""), List.of("\"a\"\"b\"")), orders.uniqueKeys());
    assertEquals(List.of("\"id\""), parent.fromColumns());
    assertEquals(List.of("id"), parent.toColumns());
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
