/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.cli;

import com.datastrato.gravitino.semantic.compiler.api.CompiledQuery;
import com.datastrato.gravitino.semantic.compiler.api.Diagnostic;
import com.datastrato.gravitino.semantic.compiler.api.DimensionCandidate;
import com.datastrato.gravitino.semantic.compiler.api.Explanation;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel;
import com.datastrato.gravitino.semantic.compiler.api.Result;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQueryCompiler;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import javax.annotation.Nullable;

/** Standalone semantic query compiler entry point: model in, SQL or plan out, never execution. */
public final class SemanticCompilerMain {
  private static final ObjectMapper JSON_MAPPER =
      new ObjectMapper()
          .setSerializationInclusion(JsonInclude.Include.NON_NULL)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

  private SemanticCompilerMain() {}

  /**
   * Command-line entry point.
   *
   * @param args command and options
   */
  public static void main(String[] args) {
    int code = run(args, utf8Writer(System.out), utf8Writer(System.err));
    if (code != 0) {
      System.exit(code);
    }
  }

  private static PrintWriter utf8Writer(PrintStream stream) {
    return new PrintWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8), true) {
      @Override
      public boolean checkError() {
        // PrintStream records a failed write without propagating it to its wrapping Writer.
        return super.checkError() || stream.checkError();
      }
    };
  }

  /**
   * Runs the CLI with caller-supplied output streams.
   *
   * @param args command and options
   * @param out SQL, JSON, text tree, or help output
   * @param err diagnostics output
   * @return zero on success, one for a compiler diagnostic, two for invalid input or file access
   *     failure
   */
  public static int run(String[] args, PrintWriter out, PrintWriter err) {
    boolean jsonDiagnostics = requestsJsonDiagnostics(args);
    try {
      int status = runCommand(args, out, err, jsonDiagnostics);
      if (status == 0 && out.checkError()) {
        return cliFailure("Cannot write command output", jsonDiagnostics, err);
      }
      return status;
    } finally {
      out.flush();
      err.flush();
    }
  }

  private static int runCommand(
      String[] args, PrintWriter out, PrintWriter err, boolean jsonDiagnostics) {
    try {
      if (CliArguments.requestsHelp(args)) {
        String command = args[0];
        boolean globalHelp = CliArguments.isHelpFlag(command) || command.equals("help");
        CliHelp.print(globalHelp ? null : command, out);
        return 0;
      }
      if (args.length > 0 && args[0].equals("help")) {
        if (args.length > 2) {
          throw new IllegalArgumentException(
              "Use help [compile|explain|describe|dimensions|dialects]");
        }
        CliHelp.print(args.length == 2 ? args[1] : null, out);
        return 0;
      }
      CliArguments arguments = CliArguments.parse(args);
      if (arguments.command().equals("dialects")) {
        printJson(
            Collections.singletonMap("dialects", SemanticQueryCompiler.create().listDialects()),
            out);
        return 0;
      }
      boolean describe = arguments.command().equals("describe");
      String dialect = describe ? null : arguments.required("dialect");
      Result<OssieModel> loaded = loadModel(arguments.required("model"));
      if (!loaded.isSuccess()) {
        List<Diagnostic> errors = loaded.getDiagnostics();
        return diagnostics(
            errors,
            jsonDiagnostics,
            err,
            errors.get(0).getCode().equals("E_INVALID_INPUT") ? 2 : 1);
      }
      OssieModel model = loaded.getValue();
      if (describe) {
        printJson(ModelDescription.describe(model, JSON_MAPPER), out);
        return 0;
      }
      String limit = arguments.value("path-search-limit");
      SemanticQueryCompiler compiler =
          limit == null
              ? SemanticQueryCompiler.create()
              : SemanticQueryCompiler.createWithPathSearchLimit(searchLimit(limit));
      Result<?> result;
      if (arguments.command().equals("dimensions")) {
        Result<List<DimensionCandidate>> candidates =
            compiler.listDimensions(
                model, QueryInput.references(arguments.values("metrics")), dialect);
        if (candidates.isSuccess()) {
          printJson(candidates.getValue(), out);
          return 0;
        }
        result = candidates;
      } else {
        SemanticQuery query = QueryInput.read(arguments);
        if (arguments.command().equals("explain")) {
          Result<Explanation> explanation = compiler.explain(model, query, dialect);
          if (explanation.isSuccess()) {
            if ("text".equals(arguments.value("format"))) {
              out.print(ExplainText.render(explanation.getValue()));
            } else {
              printJson(explanation.getValue(), out);
            }
            return 0;
          }
          result = explanation;
        } else {
          Result<CompiledQuery> compiled = compiler.compile(model, query, dialect);
          if (compiled.isSuccess()) {
            out.print(compiled.getValue().getSql());
            return 0;
          }
          result = compiled;
        }
      }
      return diagnostics(result.getDiagnostics(), jsonDiagnostics, err, 1);
    } catch (QueryInput.InvalidQuery e) {
      return diagnostics(
          Collections.singletonList(
              new Diagnostic("E_INVALID_QUERY", e.getMessage(), "query", null)),
          jsonDiagnostics,
          err,
          1);
    } catch (IOException | IllegalArgumentException e) {
      return cliFailure(e.getMessage(), jsonDiagnostics, err);
    }
  }

  private static int cliFailure(String message, boolean json, PrintWriter err) {
    return diagnostics(
        Collections.singletonList(new Diagnostic("E_INVALID_INPUT", message, "cli", null)),
        json,
        err,
        2);
  }

  // Recognize the requested error format even when argument parsing itself fails.
  private static boolean requestsJsonDiagnostics(String[] args) {
    for (int i = 0; i < args.length; i++) {
      if ("--diagnostics-format=json".equals(args[i])
          || ("--diagnostics-format".equals(args[i])
              && i + 1 < args.length
              && "json".equals(args[i + 1]))) {
        return true;
      }
    }
    return false;
  }

  private static int searchLimit(String text) {
    try {
      int value = Integer.parseInt(text);
      if (value >= 0) {
        return value;
      }
    } catch (NumberFormatException ignored) {
      // Report the option and its supported range below.
    }
    throw new IllegalArgumentException("--path-search-limit requires a nonnegative 32-bit integer");
  }

  private static int diagnostics(
      List<Diagnostic> diagnostics, boolean json, PrintWriter err, int status) {
    if (json) {
      err.println(
          JSON_MAPPER.valueToTree(Collections.singletonMap("diagnostics", diagnostics)).toString());
    } else {
      diagnostics.forEach(diagnostic -> printDiagnostic(diagnostic, err));
    }
    return status;
  }

  static Result<OssieModel> loadModel(String filename) throws IOException {
    byte[] bytes;
    Path path = Paths.get(filename);
    try {
      bytes = Files.readAllBytes(path);
    } catch (IOException e) {
      throw new IOException(
          "Cannot read model file '"
              + filename
              + "' (resolved to '"
              + path.toAbsolutePath().normalize()
              + "'): "
              + e.getMessage()
              + ". Use an absolute --model path or run from the directory containing the model.",
          e);
    }
    return OssieModel.parse(QueryInput.decodeUtf8(bytes, filename));
  }

  private static void printJson(@Nullable Object value, PrintWriter out) throws IOException {
    out.println(JSON_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value));
  }

  private static void printDiagnostic(Diagnostic diagnostic, PrintWriter err) {
    err.println(
        diagnostic.getCode() + " at " + diagnostic.getLocation() + ": " + diagnostic.getMessage());
    switch (diagnostic.getCode()) {
      case "E_NAME_NOT_FOUND":
        err.println(
            "Hint: Run 'semantic-query-compiler describe --model <model.yaml>' for declared names."
                + " Use model Metric names in --metrics and dataset.field references in"
                + " expressions.");
        break;
      case "E_NO_PATH":
        err.println(
            "Hint: Run 'semantic-query-compiler dimensions --model <model.yaml> --dialect <name>"
                + " --metrics <ref>' to list the fields that can group a metric, or"
                + " 'semantic-query-compiler describe --model <model.yaml>' to find"
                + " relationships.");
        break;
      case "E_NO_ANCHOR":
      case "E_PARTIAL_DIMENSION_REACHABILITY":
      case "E_UNSUPPORTED_FILTER_PATH":
        err.println(
            "Hint: Run 'semantic-query-compiler describe --model <model.yaml>' to find"
                + " relationships, or 'semantic-query-compiler dimensions --model <model.yaml>"
                + " --dialect <name> --metrics <ref>' to list reachable fields. Use a dimension's"
                + " 'using' array or the query's 'filter_using' array to select a path.");
        break;
      case "E_AMBIGUOUS_PATH":
        err.println(
            "Hint: For multiple anchor candidates, select dimensions with one possible start or"
                + " add a metric from the intended dataset. For multiple relationship paths, use"
                + " 'using' on a dimension or 'filter_using' on the filter.");
        break;
      case "E_UNSUPPORTED_DIALECT":
        err.println("Hint: Run 'semantic-query-compiler dialects' to list initialized dialects.");
        break;
      case "E_INVALID_QUERY":
        err.println(
            "Hint: Check required fields and extensions. Dimension expressions and "
                + "cross-dataset filters need --extension entries.");
        break;
      case "E_INVALID_EXPRESSION":
        err.println(
            "Hint: Check SQL syntax and shell quoting at the reported location. "
                + "Use SQL single quotes for string literals. --filter accepts only a "
                + "predicate; put sorting in --order-by. Use --query-file to avoid shell "
                + "quoting inside expressions.");
        break;
      default:
        break;
    }
  }
}
