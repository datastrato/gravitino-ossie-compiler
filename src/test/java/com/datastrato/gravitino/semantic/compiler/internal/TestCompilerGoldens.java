/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.api.CompiledQuery;
import com.datastrato.gravitino.semantic.compiler.api.Diagnostic;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel;
import com.datastrato.gravitino.semantic.compiler.api.Result;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQueryCompiler;
import com.datastrato.gravitino.semantic.compiler.api.TestCompilerFactory;
import com.datastrato.gravitino.semantic.compiler.internal.CompilerGoldenCases.Case;
import com.datastrato.gravitino.semantic.compiler.internal.planning.PathFinder;
import com.datastrato.gravitino.semantic.compiler.internal.sql.RestrictedTrinoDialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks.StarRocksDialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.trino.TrinoDialect;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class TestCompilerGoldens {
  private final Path root =
      Paths.get(System.getProperty("semantic.compiler.golden.root", "src/test/resources/golden"));
  private final Path actual =
      Paths.get(System.getProperty("semantic.compiler.golden.actual", "build/golden-actual"));
  private final GoldenFiles goldens =
      new GoldenFiles(root, actual, Boolean.getBoolean("semantic.compiler.golden.update"));

  @TestFactory
  Stream<DynamicTest> compilerOutputs() throws Exception {
    return CompilerGoldenCases.load(
            root,
            System.getProperty("semantic.compiler.golden.cases", "all"),
            System.getProperty("semantic.compiler.golden.dialects", "all"))
        .stream()
        .flatMap(
            c ->
                Stream.of("compile", "explain")
                    .map(
                        op ->
                            DynamicTest.dynamicTest(
                                c.id() + "/" + c.dialect + "/" + op, () -> check(c, op))));
  }

  private static SemanticQueryCompiler compilerFor(Case c) {
    if (c.dialect.equals("starrocks")) {
      return TestCompilerFactory.create(
          c.manifest.path("pathBudget").asInt(PathFinder.DEFAULT_BUDGET),
          StarRocksDialect.INSTANCE);
    }
    return TestCompilerFactory.create(
        c.manifest.path("pathBudget").asInt(PathFinder.DEFAULT_BUDGET),
        c.manifest.path("nativeAggregateFilter").asBoolean(true)
            ? TrinoDialect.INSTANCE
            : new RestrictedTrinoDialect());
  }

  private void check(Case c, String op) throws Exception {
    Result<OssieModel> loaded = OssieModel.parse(Files.readString(c.model));
    JsonNode expected = c.errors.get(op);
    String name = op.equals("compile") ? c.dialect + ".sql" : "plan.json";
    Path snapshot = root.relativize(c.dir.resolve("expected").resolve(name));
    Result<?> result;
    if (loaded.isSuccess()) {
      SemanticQuery query;
      try {
        query = c.query();
      } catch (IllegalArgumentException error) {
        if (expected == null) {
          throw error;
        }
        String prefix =
            expected.get("code").asText() + " at " + expected.path("location").asText("query");
        assertTrue(
            error.getMessage().startsWith(prefix + ":")
                || error.getMessage().startsWith(prefix + ".")
                || error.getMessage().startsWith(prefix + "["),
            error::getMessage);
        goldens.checkAbsent(snapshot);
        return;
      }
      SemanticQueryCompiler compiler = compilerFor(c);
      result =
          op.equals("compile")
              ? compiler.compile(loaded.getValue(), query, c.dialect)
              : compiler.explain(loaded.getValue(), query, c.dialect);
    } else {
      result = loaded;
    }
    if (expected != null) {
      assertFalse(result.isSuccess(), c.id());
      assertNull(result.getValue());
      Diagnostic diagnostic = result.getDiagnostics().get(0);
      assertEquals(expected.get("code").asText(), diagnostic.getCode(), diagnostic.getMessage());
      if (expected.hasNonNull("location")) {
        assertEquals(expected.get("location").asText(), diagnostic.getLocation());
      }
      goldens.checkAbsent(snapshot);
      return;
    }
    assertTrue(result.isSuccess(), () -> result.getDiagnostics().get(0).getMessage());
    assertTrue(result.getDiagnostics().isEmpty());
    if (op.equals("compile") && c.manifest.has("sameSqlAs")) {
      String otherId = c.manifest.get("sameSqlAs").asText();
      Case other = CompilerGoldenCases.load(root, otherId, c.dialect).get(0);
      OssieModel otherModel = TestModels.load(Files.readString(other.model));
      Result<CompiledQuery> otherSql =
          compilerFor(other).compile(otherModel, other.query(), other.dialect);
      assertTrue(otherSql.isSuccess(), () -> otherSql.getDiagnostics().get(0).getMessage());
      assertEquals(
          otherSql.getValue().getSql(),
          ((CompiledQuery) result.getValue()).getSql(),
          c.id() + " and " + otherId);
    }
    String content =
        op.equals("compile")
            ? ((CompiledQuery) result.getValue()).getSql()
            : CompilerGoldenCases.JSON
                .writerWithDefaultPrettyPrinter()
                .writeValueAsString(result.getValue());
    goldens.check(snapshot, content);
  }

  @Test
  void generateRuleCoverage() throws Exception {
    JsonNode inventory = CompilerGoldenCases.YAML.readTree(root.resolve("rules.yaml").toFile());
    Map<String, List<String>> evidence = new LinkedHashMap<>();
    inventory.fieldNames().forEachRemaining(id -> evidence.put(id, new ArrayList<>()));
    for (Case c : CompilerGoldenCases.load(root, "all", "all")) {
      for (JsonNode rule : c.manifest.get("covers")) {
        String id = rule.asText();
        assertTrue(evidence.containsKey(id) && !id.startsWith("E_"), c.id() + ": " + id);
        evidence.get(id).add(c.id());
      }
      c.errors
          .elements()
          .forEachRemaining(
              error -> {
                String code = error.path("code").asText();
                assertTrue(evidence.containsKey(code), c.id() + ": " + code);
                if (!evidence.get(code).contains(c.id())) {
                  evidence.get(code).add(c.id());
                }
              });
    }
    List<String> lines = new ArrayList<>();
    lines.add("rule\tcoverage\tcases\tdefinition");
    List<String> missingErrors = new ArrayList<>();
    for (Map.Entry<String, List<String>> rule : evidence.entrySet()) {
      String id = rule.getKey();
      JsonNode definition = inventory.get(id);
      String source = definition.path("source").asText();
      assertTrue(source.contains("#"), id);
      String coverage = rule.getValue().isEmpty() ? "missing" : "covered";
      if ("later".equals(definition.path("phase").asText())) {
        coverage = "later";
      }
      lines.add(String.join("\t", id, coverage, String.join(", ", rule.getValue()), source));
      if (rule.getValue().isEmpty() && id.startsWith("E_")) {
        missingErrors.add(id);
      }
    }
    Files.createDirectories(actual);
    Files.write(actual.resolve("rule-coverage.tsv"), lines, StandardCharsets.UTF_8);
    assertTrue(missingErrors.isEmpty(), "Errors without a golden assertion: " + missingErrors);
  }
}
