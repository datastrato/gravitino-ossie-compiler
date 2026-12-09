/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Reads a golden case without deriving expected outcomes from the compiler. */
public final class CompilerGoldenCases {
  static final ObjectMapper JSON = strict(new ObjectMapper());
  static final ObjectMapper YAML = strict(new ObjectMapper(new YAMLFactory()));

  private static ObjectMapper strict(ObjectMapper mapper) {
    return mapper
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  }

  private CompilerGoldenCases() {}

  /** Reads one complete JSON document before checking its semantic query fields. */
  public static SemanticQuery readQuery(Path file) throws IOException {
    return SemanticQuery.fromJson(JSON.readValue(file.toFile(), JsonNode.class));
  }

  static List<Case> load(Path root, String caseSelection, String dialectSelection)
      throws IOException {
    List<Path> dirs;
    try (Stream<Path> files = Files.list(root.resolve("cases"))) {
      dirs = files.filter(Files::isDirectory).sorted().collect(Collectors.toList());
    }
    Set<String> ids =
        dirs.stream().map(p -> p.getFileName().toString()).collect(Collectors.toSet());
    Set<String> selected = select(caseSelection, ids);
    List<Case> cases = new ArrayList<>();
    for (Path dir : dirs) {
      if (!selected.contains(dir.getFileName().toString())) {
        continue;
      }
      JsonNode manifest = YAML.readTree(dir.resolve("case.yaml").toFile());
      assertTrue(manifest.path("description").isTextual(), dir.toString());
      assertTrue(
          manifest.path("covers").isArray() && manifest.path("covers").size() > 0, dir.toString());
      assertTrue(
          manifest.path("dialects").isArray() && manifest.path("dialects").size() > 0,
          dir.toString());
      Path model =
          manifest.has("fixture")
              ? root.resolve("fixtures")
                  .resolve(manifest.get("fixture").asText())
                  .resolve("model.yaml")
              : dir.resolve("model.yaml");
      assertTrue(Files.isRegularFile(model), model.toString());
      assertTrue(Files.isRegularFile(dir.resolve("query.json")), dir.toString());
      Path errors = dir.resolve("expected/error.json");
      JsonNode expected =
          Files.exists(errors) ? JSON.readTree(errors.toFile()) : JSON.createObjectNode();
      for (JsonNode dialect : manifest.get("dialects")) {
        cases.add(new Case(dir, model, dialect.asText(), manifest, expected));
      }
    }
    Set<String> dialects =
        select(dialectSelection, cases.stream().map(c -> c.dialect).collect(Collectors.toSet()));
    return cases.stream().filter(c -> dialects.contains(c.dialect)).collect(Collectors.toList());
  }

  private static Set<String> select(String selection, Set<String> available) {
    assertFalse(available.isEmpty(), "No golden inputs found");
    Set<String> selected =
        selection.equals("all")
            ? available
            : new LinkedHashSet<>(Arrays.asList(selection.split(",", -1)));
    for (String item : selected) {
      assertTrue(available.contains(item), "Unknown selection " + item + " in " + available);
    }
    return selected;
  }

  static final class Case {
    final Path dir;
    final Path model;
    final String dialect;
    final JsonNode manifest;
    final JsonNode errors;

    Case(Path dir, Path model, String dialect, JsonNode manifest, JsonNode errors) {
      this.dir = dir;
      this.model = model;
      this.dialect = dialect;
      this.manifest = manifest;
      this.errors = errors;
    }

    String id() {
      return dir.getFileName().toString();
    }

    SemanticQuery query() throws IOException {
      return readQuery(dir.resolve("query.json"));
    }
  }
}
