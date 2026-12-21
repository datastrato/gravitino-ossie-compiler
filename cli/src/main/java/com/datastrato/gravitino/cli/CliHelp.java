/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.cli;

import java.io.PrintWriter;
import javax.annotation.Nullable;

/** Prints command and option help for {@code semantic-query-compiler}. */
final class CliHelp {
  private CliHelp() {}

  static void print(@Nullable String command, PrintWriter out) {
    if (command != null && !CliArguments.COMMANDS.contains(command)) {
      throw new IllegalArgumentException(
          "Unknown command: " + command + "; use --help for commands");
    }
    if (command == null) {
      out.println(
          String.join(
              System.lineSeparator(),
              "Usage: semantic-query-compiler <command> [options]",
              "",
              "Compile a local Ossie model into SQL for the target dialect.",
              "Commands:",
              "  compile     Write one SQL statement to stdout; never execute it.",
              "  explain     Write semantic plan JSON; --format text prints an operator tree.",
              "  describe    Write model metrics, datasets/fields and relationships as JSON.",
              "  dimensions  Write fields shared by all requested metrics, with candidate paths.",
              "  dialects    Write installed dialect names as JSON; no model is required.",
              "",
              "Start with dialects and describe --model <model.yaml> to discover valid names.",
              "Use <command> --help or help <command> for options and examples.",
              "",
              "Example (substitute your model's path and Metric name):",
              "  semantic-query-compiler compile --model sales.yaml --dialect trino --metrics"
                  + " orders.total_sales"));
    } else if (command.equals("compile") || command.equals("explain")) {
      queryHelp(command, out);
    } else if (command.equals("describe")) {
      out.println(
          String.join(
              System.lineSeparator(),
              "Usage: semantic-query-compiler describe --model <model.yaml>",
              "",
              "--model <path>  Required local UTF-8 Ossie YAML model; JSON documents also work.",
              "",
              "Returns JSON with model, optional description, datasets, metrics, relationships.",
              "Datasets contain named fields, metadata and declared expression dialect names.",
              "Metrics contain names, metadata and dialect expressions. Relationships contain",
              "names, endpoints and key columns. Arrays retain model declaration order.",
              "Use dataset.field references in --dimensions and model Metric names in --metrics.",
              "SQL keywords or names containing spaces need the target dialect's identifier"
                  + " quotes.",
              "This lists declarations. It does not validate expressions, choose join paths,",
              "contact sources or execute anything.",
              "",
              "Example: semantic-query-compiler describe --model sales.yaml"));
    } else if (command.equals("dimensions")) {
      out.println(
          String.join(
              System.lineSeparator(),
              "Usage: semantic-query-compiler dimensions --model <model.yaml> --dialect <name>"
                  + " --metrics <ref> [--metrics <ref> ...]",
              "",
              "--model <path>    Required local UTF-8 Ossie model in YAML or JSON.",
              "--dialect <name>   Required target dialect.",
              "--path-search-limit <n>  Maximum search work for this invocation (default 10000).",
              "--diagnostics-format <text|json>  Error output format (default text).",
              "--metrics <ref>    Repeat for each metric, such as orders.total_sales. At least one"
                  + " is required.",
              "",
              "Returns JSON candidates: dataset, field, and candidate paths for fields",
              "reachable through more than one relationship path. A field is listed only",
              "when every requested metric can reach it through a usable forward path.",
              "",
              "Example: semantic-query-compiler dimensions --model sales.yaml --dialect trino"
                  + " --metrics orders.total_sales"));
    } else {
      out.println(
          String.join(
              System.lineSeparator(),
              "Usage: semantic-query-compiler dialects",
              "",
              "Returns JSON: {\"dialects\":[\"STARROCKS\",\"TRINO\"]} for the default distribution.",
              "Names are uppercase, sorted and case-insensitive when passed to --dialect."));
    }
    out.println(
        String.join(
            System.lineSeparator(),
            "Option syntax: --name value or --name=value. Quote an entire value containing spaces.",
            "--help/-h shows help without loading files.",
            "Results go to stdout, diagnostics to stderr; failure leaves stdout empty.",
            "Exit codes: 0 success/help, 1 compiler diagnostic, 2 invalid input or file failure."));
  }

  private static void queryHelp(String command, PrintWriter out) {
    out.println(
        "Usage: semantic-query-compiler "
            + command
            + " --model <model.yaml> --dialect <name> [query options | --query-file <query.json>]");
    if (command.equals("explain")) {
      out.println("--format <json|text>  Explain output format. Default: json (model, plan).");
      out.println(
          "JSON nodes have a type, operator properties and ordered inputs. Text renders the same"
              + " tree.");
    }
    out.println(
        String.join(
            System.lineSeparator(),
            "",
            "compile: Write one SQL statement without executing it.",
            "explain: Write a semantic plan tree without generating or executing SQL.",
            "",
            "--model <path>            Required local UTF-8 Ossie model in YAML or JSON.",
            "--dialect <name>          Required target dialect (case-insensitive). Run 'dialects'"
                + " to list names.",
            "--path-search-limit <n>   Maximum search work for this invocation (default 10000).",
            "--diagnostics-format <text|json>  Error output format (default text).",
            "--query-file <path>       JSON query document; cannot mix with query flags.",
            "",
            "Query options (repeatable flags marked *):",
            "  --dimensions <ref>*     'dataset.field [USING (relationship, ...)] [AS alias]'.",
            "                          With dimension-expressions, use 'expression AS alias'.",
            "  --metrics <ref>*        model metric reference; 'ref AS alias' sets the output"
                + " name.",
            "  --filter <expr>         row predicate over fields of one dataset.",
            "  --filter-using <name>*  relationship names that select the filter's path.",
            "  --inner-join <name>*    relationship names joined with INNER JOIN instead of LEFT.",
            "  --order-by <key>*       '<output> [ASC|DESC] [NULLS FIRST|LAST]' over output names.",
            "  --limit <n>             nonnegative maximum rows.",
            "  --offset <n>            nonnegative rows to skip; default 0.",
            "  --extension <name>*     enable a behavior extension such as dimension-expressions,",
            "                          or cross-dataset-filter.",
            "",
            "JSON query document shape:",
            "  {\"dimensions\":[{\"field\":\"customers.region\",\"using\":[\"orders_to_customers\"]}],",
            "   \"metrics\":[{\"metric\":\"orders.total_sales\",\"alias\":\"total\"}],",
            "   \"filter\":\"orders.amount > 0\",\"filter_using\":[\"orders_to_customers\"],",
            "   \"inner_join\":[\"orders_to_customers\"],",
            "   \"order_by\":[{\"output\":\"region\",\"direction\":\"DESC\",\"nulls\":\"FIRST\"}],",
            "   \"limit\":10,\"offset\":0,\"extensions\":[\"dimension-expressions\"]}",
            "",
            "Examples:",
            "  semantic-query-compiler compile --model sales.yaml --dialect trino \\",
            "      --metrics orders.total_sales --dimensions customers.region",
            "  semantic-query-compiler explain --model sales.yaml --dialect trino \\",
            "      --metrics orders.total_sales --dimensions customers.region --format text"));
  }
}
