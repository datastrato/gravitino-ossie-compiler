/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.cli;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/** Parses {@code semantic-query-compiler} command lines into a command and option values. */
final class CliArguments {
  static final List<String> COMMANDS =
      Arrays.asList("compile", "explain", "describe", "dimensions", "dialects");
  // A multiline SQL value can start with a -- comment.
  private static final Pattern OPTION_TOKEN = Pattern.compile("--[\\w-]+(?:=[^\\r\\n]*)?");
  private static final List<String> QUERY_OPTIONS =
      Arrays.asList(
          "metrics",
          "dimensions",
          "filter",
          "filter-using",
          "inner-join",
          "order-by",
          "limit",
          "offset",
          "extension");
  private static final List<String> REPEATED =
      Arrays.asList("metrics", "dimensions", "filter-using", "inner-join", "order-by", "extension");

  private final String command;
  private final Map<String, List<String>> options;

  private CliArguments(String command, Map<String, List<String>> options) {
    this.command = command;
    this.options = options;
  }

  static boolean isHelpFlag(String argument) {
    return "--help".equals(argument) || "-h".equals(argument);
  }

  static boolean requestsHelp(String[] args) {
    for (int i = 0; i < args.length; i++) {
      String argument = args[i];
      if (isHelpFlag(argument)) {
        return true;
      }
      if (i > 0 && argument.startsWith("--") && argument.indexOf('=') < 0) {
        String name = argument.substring(2);
        if (allowed(args[0], name) && hasSeparateValue(args, i, name)) {
          i++;
        }
      }
    }
    return false;
  }

  static CliArguments parse(String[] args) {
    if (args.length == 0 || !COMMANDS.contains(args[0])) {
      throw new IllegalArgumentException(
          "Expected 'compile', 'explain', 'describe', 'dimensions' or 'dialects'; "
              + "use --help for usage");
    }
    String command = args[0];
    Map<String, List<String>> options = new LinkedHashMap<>();
    for (int i = 1; i < args.length; i++) {
      String argument = args[i];
      if (!argument.startsWith("--")) {
        throw new IllegalArgumentException(
            "Expected an option, received: "
                + argument
                + ". Repeat --metrics, --dimensions, --filter-using, --inner-join, "
                + "--order-by or --extension for each additional item.");
      }
      int equals = argument.indexOf('=');
      String name = argument.substring(2, equals < 0 ? argument.length() : equals);
      if (!allowed(command, name)) {
        throw new IllegalArgumentException(
            "Unknown option for " + command + ": --" + name + "; use " + command + " --help");
      }
      String value;
      if (equals >= 0) {
        value = argument.substring(equals + 1);
      } else {
        if (!hasSeparateValue(args, i, name)) {
          throw new IllegalArgumentException("Missing value for --" + name);
        }
        value = args[++i];
      }
      List<String> values = options.computeIfAbsent(name, key -> new ArrayList<>());
      if (!REPEATED.contains(name) && !values.isEmpty()) {
        throw new IllegalArgumentException("--" + name + " may appear only once");
      }
      values.add(value);
    }
    if (options.containsKey("query-file")) {
      for (String name : options.keySet()) {
        if (QUERY_OPTIONS.contains(name)) {
          throw new IllegalArgumentException(
              "--query-file cannot be combined with --"
                  + name
                  + "; put all query fields in the JSON file");
        }
      }
    }
    for (String option : Arrays.asList("format", "diagnostics-format")) {
      if (!options.containsKey(option)) {
        continue;
      }
      String format = options.get(option).get(0);
      if (!format.equals("json") && !format.equals("text")) {
        throw new IllegalArgumentException("--" + option + " must be json or text");
      }
    }
    CliArguments parsed = new CliArguments(command, options);
    if (command.equals("dimensions")) {
      parsed.required("metrics");
    }
    return parsed;
  }

  String command() {
    return command;
  }

  List<String> values(String name) {
    return options.getOrDefault(name, Collections.emptyList());
  }

  @Nullable
  String value(String name) {
    List<String> values = values(name);
    return values.isEmpty() ? null : values.get(0);
  }

  String required(String name) {
    List<String> values = values(name);
    if (values.isEmpty() || values.stream().anyMatch(value -> value.trim().isEmpty())) {
      throw new IllegalArgumentException("--" + name + " is required and must not be empty");
    }
    return values.get(0);
  }

  private static boolean hasSeparateValue(String[] args, int optionIndex, String option) {
    if (optionIndex + 1 >= args.length) {
      return false;
    }
    String argument = args[optionIndex + 1];
    if (!argument.startsWith("--")) {
      return true;
    }
    // A SQL line comment can itself look like an option assignment.
    if ((option.equals("filter") || option.equals("dimensions"))
        && (argument.indexOf('\n') >= 0 || argument.indexOf('\r') >= 0)) {
      return true;
    }
    int equals = argument.indexOf('=');
    if (equals >= 0 && allowed(args[0], argument.substring(2, equals))) {
      return false;
    }
    return !OPTION_TOKEN.matcher(argument).matches();
  }

  private static boolean allowed(String command, String name) {
    if (name.equals("diagnostics-format")) {
      return true;
    }
    if (command.equals("dialects")) {
      return false;
    }
    if (command.equals("describe")) {
      return name.equals("model");
    }
    if (command.equals("dimensions")) {
      return name.equals("model")
          || name.equals("dialect")
          || name.equals("metrics")
          || name.equals("path-search-limit");
    }
    return QUERY_OPTIONS.contains(name)
        || name.equals("path-search-limit")
        || name.equals("model")
        || name.equals("dialect")
        || name.equals("query-file")
        || (command.equals("explain") && name.equals("format"));
  }
}
