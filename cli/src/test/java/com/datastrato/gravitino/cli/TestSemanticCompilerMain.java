/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datastrato.gravitino.semantic.compiler.api.OssieModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestSemanticCompilerMain {
  static final String MODEL =
      """
      version: 0.2.0.dev0
      name: local_sales
      description: Local model
      datasets:
        - name: orders
          source: sales.mart.orders
          primary_key: [order_id]
          fields:
            - name: order_id
              expression:
                dialects:
                  - dialect: TRINO
                    expression: order_id
            - name: customer_id
              expression:
                dialects:
                  - dialect: TRINO
                    expression: customer_id
            - name: amount
              datatype: Decimal
              expression:
                dialects:
                  - dialect: TRINO
                    expression: amount
          metrics:
            - name: units
              datatype: Integer
              expression: {dialects: [{dialect: TRINO, expression: 'COUNT(*)'}]}
        - name: customers
          source: sales.mart.customers
          primary_key: [id]
          fields:
            - name: id
              expression:
                dialects:
                  - dialect: TRINO
                    expression: id
            - name: region
              expression:
                dialects:
                  - dialect: TRINO
                    expression: region
      relationships:
        - name: orders_to_customers
          from: orders
          to: customers
          from_columns: [customer_id]
          to_columns: [id]
      metrics:
        - name: revenue
          expression:
            dialects:
              - dialect: TRINO
                expression: SUM(orders.amount)
      custom_extensions:
        - vendor_name: GRAVITINO_PROPERTIES
          data: '{"domain":"sales"}'
      """;

  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path directory;
  private final StringWriter stdout = new StringWriter();
  private final StringWriter stderr = new StringWriter();

  @Test
  void localCompilationPreservesModelMetadata() throws Exception {
    Path file = model(MODEL);
    OssieModel model = SemanticCompilerMain.loadModel(file.toString()).getValue();
    assertEquals("local_sales", model.name());
    assertEquals("Local model", model.description());
    assertEquals("0.2.0.dev0", model.version());

    assertEquals(
        0,
        run(
            file,
            "compile",
            "--metrics",
            "revenue",
            "--dimensions",
            "customers.region",
            "--dialect",
            "trino"));
    String sql = stdout.toString();
    assertTrue(sql.contains("JOIN"), sql);
    assertTrue(sql.contains("SUM"), sql);
  }

  @Test
  void compilesStarRocksFromTheCli() throws Exception {
    Path file = model(MODEL.replace("TRINO", "STARROCKS"));
    assertEquals(
        0,
        run(
            file,
            "compile",
            "--dialect",
            "starrocks",
            "--dimensions",
            "customers.region",
            "--metrics",
            "revenue",
            "--order-by",
            "revenue DESC NULLS LAST",
            "--limit",
            "2",
            "--offset",
            "1"));
    String sql = stdout.toString();
    assertTrue(sql.contains("`orders`"), sql);
    assertTrue(sql.contains("LIMIT 2 OFFSET 1"), sql);
    assertFalse(sql.contains("LATERAL"), sql);
  }

  @Test
  void failedOutputWritesReturnAnError() throws Exception {
    PrintWriter closed = new PrintWriter(stdout);
    closed.close();
    assertEquals(
        2,
        SemanticCompilerMain.run(
            new String[] {"dialects", "--diagnostics-format=json"},
            closed,
            new PrintWriter(stderr)));
    assertFailure("E_INVALID_INPUT", "cli");
    assertTrue(stderr.toString().contains("Cannot write command output"), stderr.toString());
  }

  @Test
  void compileReportsDiagnosticsToStderr() throws Exception {
    Path file = model(MODEL);
    assertEquals(1, run(file, "compile", "--metrics", "unknown_metric", "--dialect", "trino"));
    assertTrue(stdout.toString().isEmpty());
    assertTrue(stderr.toString().contains("E_NAME_NOT_FOUND"), stderr.toString());
  }

  @Test
  void missingPathHintListsDimensionsInsteadOfPathSelectors() throws Exception {
    Path file = model(MODEL.replace("SUM(orders.amount)", "COUNT(customers.id)"));
    assertEquals(
        1,
        run(
            file,
            "compile",
            "--metrics",
            "revenue",
            "--dimensions",
            "orders.amount",
            "--dialect",
            "trino"));
    String error = stderr.toString();
    assertTrue(
        error.startsWith(
            "E_NO_PATH at dimensions: Cannot group revenue by orders.amount: joining customers to"
                + " orders through orders_to_customers could double count."),
        error);
    assertTrue(error.contains("semantic-query-compiler dimensions"), error);
    assertFalse(error.contains("using"), error);
  }

  @Test
  void explainTextShowsRowDeduplicationForAMixedFilter() throws Exception {
    Path file = model(MODEL);
    assertEquals(
        0,
        run(
            file,
            "explain",
            "--format",
            "text",
            "--metrics",
            "revenue",
            "--dimensions",
            "customers.region",
            "--filter",
            "orders.amount > 100 OR customers.id IS NULL",
            "--extension",
            "cross-dataset-filter",
            "--dialect",
            "trino"));
    assertTrue(
        stdout.toString().contains("RowDeduplication [fields=[orders.customer_id, orders.amount]]"),
        stdout.toString());
  }

  @Test
  void explainRendersJsonAndTextTrees() throws Exception {
    Path file = model(MODEL);
    assertEquals(
        0,
        run(
            file,
            "explain",
            "--metrics",
            "revenue",
            "--dimensions",
            "customers.region",
            "--filter",
            "orders.amount > 100",
            "--offset",
            "5",
            "--dialect",
            "trino"));
    JsonNode explanation = JSON.readTree(stdout.toString());
    assertEquals("local_sales", explanation.get("model").asText());
    JsonNode plan = explanation.get("plan");
    assertEquals("SUM(orders.amount)", plan.findValue("expression").asText());
    assertEquals("orders.amount > 100", plan.findValue("predicate").asText());
    JsonNode pagination = plan.get("inputs").get(0);
    assertEquals("LIMIT", pagination.get("type").asText());
    assertEquals(5, pagination.get("offset").asInt());
    assertFalse(pagination.has("limit"));

    stdout.getBuffer().setLength(0);
    assertEquals(
        0,
        run(
            file,
            "explain",
            "--format",
            "text",
            "--metrics",
            "revenue",
            "--dimensions",
            "customers.region",
            "--filter",
            "orders.amount > 100",
            "--offset",
            "5",
            "--dialect",
            "trino"));
    assertTrue(stdout.toString().contains("Limit [offset=5]"), stdout.toString());
    assertTrue(
        stdout.toString().contains("Metric [revenue: SUM(orders.amount)]"), stdout.toString());
    assertTrue(stdout.toString().contains("Filter [orders.amount > 100]"), stdout.toString());
    assertTrue(stdout.toString().contains("Branch"), stdout.toString());
    assertTrue(stdout.toString().contains("Join"), stdout.toString());
    assertTrue(
        stdout
            .toString()
            .contains(
                "DimensionLookup [relationship=orders_to_customers, keys=[customers.id],"
                    + " groupingFields=[customers.region]]"),
        stdout.toString());
  }

  @Test
  void describeListsModelContents() throws Exception {
    Path file = model(MODEL);
    assertEquals(0, run(file, "describe"));
    JsonNode description = JSON.readTree(stdout.toString());
    assertEquals("local_sales", description.get("model").asText());
    assertEquals(2, description.get("datasets").size());
    JsonNode units = description.at("/datasets/0/metrics/0");
    assertEquals("units", units.path("name").asText());
    assertEquals("Integer", units.path("datatype").asText());
    assertEquals("COUNT(*)", units.at("/expressions/0/expression").asText());
    assertEquals(1, description.get("relationships").size());
    assertEquals(1, description.get("metrics").size());
  }

  @Test
  void dimensionsListsReachableFields() throws Exception {
    Path file = model(MODEL);
    assertEquals(
        0,
        run(
            file,
            "dimensions",
            "--dialect",
            "trino",
            "--metrics",
            "revenue",
            "--metrics",
            "revenue"));
    JsonNode candidates = JSON.readTree(stdout.toString());
    boolean foundRegion = false;
    for (JsonNode candidate : candidates) {
      if (candidate.get("dataset").asText().equals("customers")) {
        foundRegion = true;
      }
    }
    assertTrue(foundRegion, stdout.toString());
  }

  @Test
  void dialectsListsBundledDialects() throws Exception {
    assertEquals(0, run(new String[] {"dialects"}));
    assertTrue(stdout.toString().contains("TRINO"), stdout.toString());
    assertTrue(stdout.toString().contains("STARROCKS"), stdout.toString());
    assertFalse(stdout.toString().contains("SPARK"), stdout.toString());
  }

  @Test
  void dialectsHelpListsBundledDialects() throws Exception {
    assertEquals(0, run(new String[] {"dialects", "--help"}));
    assertTrue(stdout.toString().contains("[\"STARROCKS\",\"TRINO\"]"), stdout.toString());
  }

  @Test
  void queryFileReadsFullRequest() throws Exception {
    Path file = model(MODEL);
    Path query = directory.resolve("query.json");
    Files.write(
        query,
        ("{\"dimensions\":[{\"field\":\"customers.region\"}],"
             + "\"metrics\":[{\"metric\":\"revenue\",\"alias\":\"total\"}],\"filter\":\"orders.amount"
             + " > 0\",\"inner_join\":[\"orders_to_customers\"],"
             + "\"order_by\":[{\"output\":\"region\",\"direction\":\"DESC\",\"nulls\":\"FIRST\"}],"
             + "\"limit\":10,\"offset\":5}")
            .getBytes(StandardCharsets.UTF_8));
    assertEquals(0, run(file, "compile", "--query-file", query.toString(), "--dialect", "trino"));
    String sql = stdout.toString();
    assertTrue(sql.contains("INNER JOIN"), sql);
    assertTrue(sql.contains("NULLS FIRST"), sql);
    assertTrue(sql.contains("LIMIT 10"), sql);
  }

  @Test
  void quotedSelectionsAndCommentedFiltersMatchTheJsonQuery() throws Exception {
    Path file = model(MODEL);
    String filter = "--limit=10\norders.amount > 0";
    assertCommentedQueryParity(file, filter);
    assertCommentedQueryParity(file, "-- include booked orders\r\norders.amount > 0");

    assertEquals(
        2, run(file, "compile", "--metrics", "--filter=" + filter, "--diagnostics-format=json"));
    assertFailure("E_INVALID_INPUT", "cli");
    assertTrue(stderr.toString().contains("Missing value for --metrics"));
  }

  private void assertCommentedQueryParity(Path file, String filter) throws Exception {
    String label = "\"Region \"\"AS\"\" reported\"";
    String expression =
        "--offset=0\nCASE WHEN customers.region = 'Retailer''s region' THEN 'Report AS filed' "
            + "ELSE customers.region END";
    var query = JSON.createObjectNode();
    query.put("filter", filter);
    query.putArray("extensions").add("dimension-expressions");
    query.putArray("metrics").add("revenue");
    query.putArray("dimensions").addObject().put("expression", expression).put("alias", label);
    Path input = directory.resolve("query.json");
    JSON.writeValue(input.toFile(), query);

    for (String command : new String[] {"compile", "explain"}) {
      assertEquals(0, run(file, command, "--dialect", "trino", "--query-file", input.toString()));
      String expected = stdout.toString();
      for (var filterArgs : List.of(List.of("--filter", filter), List.of("--filter=" + filter))) {
        var args =
            new ArrayList<>(
                List.of(
                    command,
                    "--dialect",
                    "trino",
                    "--extension",
                    "dimension-expressions",
                    "--metrics",
                    "revenue",
                    "--dimensions",
                    expression + " AS " + label));
        args.addAll(filterArgs);
        assertEquals(0, run(file, args.toArray(new String[0])), stderr.toString());
        assertEquals(expected, stdout.toString());
      }
    }
  }

  @Test
  void queryFlagsMapToRequestFields() throws Exception {
    Path file = model(MODEL);
    assertEquals(
        0,
        run(
            file,
            "compile",
            "--metrics",
            "revenue AS total",
            "--dimensions",
            "customers.region AS region",
            "--filter",
            "orders.amount > 0",
            "--inner-join",
            "orders_to_customers",
            "--order-by",
            "region DESC NULLS FIRST",
            "--limit",
            "10",
            "--dialect",
            "trino"));
    String sql = stdout.toString();
    assertTrue(sql.contains("INNER JOIN"), sql);
    assertTrue(sql.contains("NULLS FIRST"), sql);
  }

  @Test
  void helpFlagsValidateTheRequestedCommand() throws Exception {
    assertEquals(0, run("help"));
    String globalHelp = stdout.toString();
    assertEquals(0, run("help", "dimensions"));
    String dimensionsHelp = stdout.toString();
    assertTrue(dimensionsHelp.contains("dimensions --model"));
    assertEquals(2, run("help", "dimension"));
    String unknownCommand = stderr.toString();
    assertTrue(unknownCommand.contains("Unknown command: dimension"));

    for (String flag : List.of("-h", "--help")) {
      assertEquals(0, run(flag));
      assertEquals(globalHelp, stdout.toString());
      assertEquals(0, run("dimensions", flag));
      assertEquals(dimensionsHelp, stdout.toString());
      assertEquals(2, run("dimension", flag));
      assertEquals("", stdout.toString());
      assertEquals(unknownCommand, stderr.toString());
    }
    assertEquals(2, run("dimension", "--help", "--diagnostics-format=json"));
    assertFailure("E_INVALID_INPUT", "cli");
  }

  @Test
  void shortHelpFlagCanBeAModelFilename() throws Exception {
    int expectedStatus = run("describe", "--model=-h", "--diagnostics-format=json");
    String expectedOutput = stdout.toString();
    String expectedDiagnostics = stderr.toString();
    assertEquals(expectedStatus, run("describe", "--model", "-h", "--diagnostics-format=json"));
    assertEquals(expectedOutput, stdout.toString());
    assertEquals(expectedDiagnostics, stderr.toString());
    assertEquals(0, run("describe", "-h"));
    assertTrue(stdout.toString().contains("Usage: semantic-query-compiler describe --model"));
  }

  @Test
  void invalidOptionsExitWithCodeTwo() throws Exception {
    Path file = model(MODEL);
    assertEquals(2, run(new String[] {"bogus"}));
    assertEquals(
        2, run(file, "compile", "--metrics", "revenue", "--bogus-flag", "x", "--dialect", "trino"));
    assertEquals(
        2,
        run(
            file,
            "compile",
            "--query-file",
            "q.json",
            "--metrics",
            "revenue",
            "--dialect",
            "trino"));
    assertEquals(2, run(new String[] {"compile", "--model", file.toString(), "--dialect"}));
    assertFalse(stderr.toString().isEmpty());
  }

  @Test
  void jsonDiagnosticsCoverQueryErrorsAndInvalidCommandInputs() throws Exception {
    Path file = model(MODEL);
    assertEquals(
        1,
        run(
            file,
            "compile",
            "--dialect",
            "trino",
            "--metrics",
            "missing",
            "--diagnostics-format=json"));
    assertFailure("E_NAME_NOT_FOUND", "metrics");
    assertEquals(2, run(file, "compile", "--metrics", "revenue", "--diagnostics-format", "json"));
    assertFailure("E_INVALID_INPUT", "cli");
    Path query = directory.resolve("query.json");
    Files.writeString(query, "{\"metrics\":[\"revenue\"],\"orderBy\":[]}");
    assertEquals(
        1,
        run(
            file,
            "compile",
            "--dialect",
            "trino",
            "--query-file",
            query.toString(),
            "--diagnostics-format=json"));
    assertFailure("E_INVALID_QUERY", "query");
    Files.writeString(query, "{");
    assertEquals(
        2,
        run(
            file,
            "compile",
            "--dialect",
            "trino",
            "--query-file",
            query.toString(),
            "--diagnostics-format=json"));
    assertFailure("E_INVALID_INPUT", "cli");
  }

  @Test
  void modelAndQueryFilesRequireValidUtf8() throws Exception {
    Path file = model(MODEL);
    Path query = directory.resolve("query.json");
    String queryText =
        "{\"dimensions\":[\"customers.region\"],\"filter\":\"customers.region = 'café'\"}";
    String[] args = {
      "compile", "--dialect", "trino", "--query-file", query.toString(), "--diagnostics-format=json"
    };
    Files.write(query, queryText.getBytes(StandardCharsets.UTF_8));
    assertEquals(0, run(file, args));
    assertTrue(stdout.toString().contains("'café'"), stdout.toString());
    String sql = stdout.toString();
    Files.writeString(query, "\uFEFF" + queryText, StandardCharsets.UTF_8);
    assertEquals(0, run(file, args));
    assertEquals(sql, stdout.toString());

    Files.write(query, queryText.getBytes(StandardCharsets.ISO_8859_1));
    assertEquals(2, run(file, args));
    assertFailure("E_INVALID_INPUT", "cli");
    assertTrue(stderr.toString().contains("Invalid UTF-8"), stderr.toString());

    Files.write(file, MODEL.replace("Local model", "café").getBytes(StandardCharsets.ISO_8859_1));
    assertEquals(2, run(file, "describe", "--diagnostics-format=json"));
    assertFailure("E_INVALID_INPUT", "cli");
    assertTrue(stderr.toString().contains("Invalid UTF-8"), stderr.toString());
  }

  @Test
  void describeAndCompileReportModelLoadDiagnostics() throws Exception {
    Path invalid = model(MODEL.replace("primary_key: [order_id]", "primary_key: [absent]"));
    for (String[] args :
        new String[][] {
          {"describe", "--diagnostics-format=json"},
          {"compile", "--metrics", "revenue", "--dialect", "trino", "--diagnostics-format=json"}
        }) {
      assertEquals(1, run(invalid, args));
      JsonNode diagnostic = JSON.readTree(stderr.toString()).path("diagnostics").get(0);
      assertEquals("E_INVALID_MODEL", diagnostic.path("code").asText());
      assertEquals("orders.absent", diagnostic.path("member").asText());
      assertTrue(stdout.toString().isEmpty());
    }
    assertEquals(2, run(model("datasets: ["), "describe", "--diagnostics-format=json"));
    assertFailure("E_INVALID_INPUT", "$");
  }

  @Test
  void retriesSearchesAndRequiresTheDiscoveryDialect() throws Exception {
    Path file = model(MODEL);
    for (String command : new String[] {"compile", "explain", "dimensions"}) {
      var args =
          new java.util.ArrayList<>(
              java.util.List.of(
                  command,
                  "--model",
                  file.toString(),
                  "--metrics",
                  "revenue",
                  "--dialect",
                  "trino",
                  "--diagnostics-format=json"));
      if (!command.equals("dimensions")) {
        args.addAll(java.util.List.of("--dimensions", "customers.region"));
      }
      args.addAll(java.util.List.of("--path-search-limit", "0"));
      assertEquals(1, run(args.toArray(new String[0])));
      assertFailure("E_PATH_SEARCH_LIMIT", "relationships");
      args.set(args.size() - 1, "50000");
      assertEquals(0, run(args.toArray(new String[0])));
    }
    assertEquals(
        1,
        run(
            file,
            "dimensions",
            "--metrics",
            "revenue",
            "--dialect",
            "spark",
            "--diagnostics-format=json"));
    assertFailure("E_UNSUPPORTED_DIALECT", "dialect");
    assertEquals(2, run(file, "dimensions", "--metrics", "revenue", "--diagnostics-format=json"));
    assertFailure("E_INVALID_INPUT", "cli");
    assertEquals(2, run(file, "dimensions", "--dialect", "trino", "--diagnostics-format=json"));
    assertFailure("E_INVALID_INPUT", "cli");
    assertTrue(stderr.toString().contains("--metrics"), stderr.toString());
  }

  @Test
  void rejectsBlankDiscoveryMetricsInEitherPosition() throws Exception {
    Path file = model(MODEL);
    for (String[] metrics : new String[][] {{" ", "revenue"}, {"revenue", " "}}) {
      assertEquals(
          2,
          run(
              file,
              "dimensions",
              "--dialect",
              "trino",
              "--metrics",
              metrics[0],
              "--metrics",
              metrics[1],
              "--diagnostics-format=json"));
      assertFailure("E_INVALID_INPUT", "cli");
      assertTrue(stderr.toString().contains("--metrics"));
    }
  }

  private void assertFailure(String code, String location) throws Exception {
    assertEquals("", stdout.toString());
    JsonNode errors =
        JSON.reader()
            .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .readTree(stderr.toString())
            .get("diagnostics");
    assertEquals(1, errors.size());
    assertEquals(code, errors.get(0).get("code").asText());
    assertEquals(location, errors.get(0).get("location").asText());
  }

  private int run(Path model, String... args) {
    String[] withModel = new String[args.length + 2];
    withModel[0] = args[0];
    withModel[1] = "--model";
    withModel[2] = model.toString();
    System.arraycopy(args, 1, withModel, 3, args.length - 1);
    return run(withModel);
  }

  private int run(String... args) {
    stdout.getBuffer().setLength(0);
    stderr.getBuffer().setLength(0);
    return SemanticCompilerMain.run(args, new PrintWriter(stdout), new PrintWriter(stderr));
  }

  private Path model(String content) throws Exception {
    Path file = directory.resolve("model.yaml");
    Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    return file;
  }
}
