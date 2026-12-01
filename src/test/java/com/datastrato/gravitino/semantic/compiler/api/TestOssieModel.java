/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
      OssieModel model = OssieModel.parse(MODEL + form);
      assertEquals("future", model.version());
      assertEquals("SELECT * FROM sales.mart.orders", model.datasets().get(0).source());
      assertEquals("total", model.datasets().get(0).metrics().get(0).name());
      assertEquals(Set.of("GEO_MEAN"), model.aggregateFunctions("trino"));
      assertTrue(model.aggregateFunctions("spark").isEmpty());
    }
    assertThrows(IllegalArgumentException.class, () -> OssieModel.parse(MODEL + old + current));
  }

  @Test
  void rejectsUnknownFieldsWithTheirLocation() {
    assertTrue(
        assertThrows(IllegalArgumentException.class, () -> OssieModel.parse(MODEL + "    foo: 1\n"))
            .getMessage()
            .contains("$.datasets[0].foo"));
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
