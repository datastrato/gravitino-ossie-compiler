/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.cli;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.SqlTokenPatterns.COMMENT;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.SqlTokenPatterns.DOUBLE_QUOTED;
import static com.datastrato.gravitino.semantic.compiler.internal.sql.SqlTokenPatterns.STRING;

import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.Dimension;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.Metric;
import com.datastrato.gravitino.semantic.compiler.api.SemanticQuery.SortKey;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/** Decodes CLI query flags or a JSON query document into a {@link SemanticQuery}. */
final class QueryInput {
  private static final ObjectMapper JSON_MAPPER =
      new ObjectMapper()
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
  private static final String IDENTIFIER =
      "(?:[\\p{L}_][\\p{L}\\p{N}_$]*|\"(?:[^\"]++|\"\")++\"|`(?:[^`]++|``)++`)";
  private static final Pattern NAME = Pattern.compile(IDENTIFIER);
  private static final Pattern REFERENCE =
      Pattern.compile("(" + IDENTIFIER + ")\\s*\\.\\s*(" + IDENTIFIER + ")");
  private static final Pattern RELATIONSHIPS =
      Pattern.compile("\\(\\s*" + IDENTIFIER + "(?:\\s*,\\s*" + IDENTIFIER + ")*+\\s*\\)");
  // Skip literals, quoted identifiers, comments and nested calls when looking for a CLI clause.
  private static final Pattern TOKEN =
      Pattern.compile(
          String.join(
              "|", STRING, DOUBLE_QUOTED, "`(?:[^`]++|``)*+`", COMMENT, "[()]", "\\b(?:AS|USING)\\b"),
          Pattern.CASE_INSENSITIVE);
  private static final Pattern SORT =
      Pattern.compile(
          "(?is)^\\s*("
              + IDENTIFIER
              + "|\\S+)(?:\\s+(ASC|DESC))?(?:\\s+NULLS\\s+(FIRST|LAST))?\\s*$");

  private QueryInput() {}

  static SemanticQuery read(CliArguments arguments) throws IOException {
    if (arguments.value("query-file") != null) {
      return readFile(arguments.required("query-file"));
    }
    List<Dimension> dimensions = new ArrayList<>();
    boolean expressions = arguments.values("extension").contains("dimension-expressions");
    for (String value : arguments.values("dimensions")) {
      dimensions.add(dimension(value, expressions));
    }
    List<Metric> metrics = new ArrayList<>();
    for (String value : arguments.values("metrics")) {
      metrics.add(metric(value));
    }
    List<SortKey> orderBy = new ArrayList<>();
    for (String value : arguments.values("order-by")) {
      orderBy.add(sortKey(value));
    }
    return new SemanticQuery(
        dimensions,
        metrics,
        arguments.value("filter"),
        references(arguments.values("filter-using")),
        references(arguments.values("inner-join")),
        orderBy,
        number(arguments.value("limit"), "--limit"),
        number(arguments.value("offset"), "--offset"),
        arguments.values("extension"));
  }

  /** Valid JSON whose contents violate the query contract. */
  static final class InvalidQuery extends IllegalArgumentException {
    InvalidQuery(String message, Throwable cause) {
      super(message, cause);
    }
  }

  private static SemanticQuery readFile(String filename) throws IOException {
    byte[] bytes;
    try {
      bytes = Files.readAllBytes(Paths.get(filename));
    } catch (IOException e) {
      throw new IOException("Cannot read query file '" + filename + "': " + e.getMessage(), e);
    }
    String content = decodeUtf8(bytes, filename);
    JsonNode document;
    try {
      document = JSON_MAPPER.readTree(content);
    } catch (IOException e) {
      throw new IllegalArgumentException(
          "Malformed JSON in query file '" + filename + "': " + e.getMessage(), e);
    }
    if (document == null || document.isMissingNode()) {
      throw new IllegalArgumentException("Empty query file: " + filename);
    }
    try {
      return SemanticQuery.fromJson(document);
    } catch (IllegalArgumentException e) {
      throw new InvalidQuery("Invalid query file '" + filename + "': " + e.getMessage(), e);
    }
  }

  static String decodeUtf8(byte[] bytes, String filename) throws IOException {
    try {
      String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
      return text.startsWith("\uFEFF") ? text.substring(1) : text;
    } catch (CharacterCodingException e) {
      throw new IOException("Invalid UTF-8 in '" + filename + "'", e);
    }
  }

  private static Dimension dimension(String value, boolean expressions) {
    String[] selection = splitAlias(value.trim());
    String input = selection[0];
    List<String> using = new ArrayList<>();
    int clause = clauseAt(input, "USING");
    if (clause >= 0) {
      String path = input.substring(clause + "USING".length()).trim();
      if (!RELATIONSHIPS.matcher(path).matches()) {
        throw new IllegalArgumentException("Invalid USING path: " + path);
      }
      Matcher names = NAME.matcher(path);
      while (names.find()) {
        using.add(identifier(names.group()));
      }
      input = input.substring(0, clause).trim();
    }
    Matcher reference = REFERENCE.matcher(input);
    if (reference.matches()) {
      String field = identifier(reference.group(1)) + "." + identifier(reference.group(2));
      return new Dimension(field, null, selection[1], using);
    }
    return expressions
        ? new Dimension(null, input, selection[1], using)
        : new Dimension(input, null, selection[1], using);
  }

  private static Metric metric(String value) {
    String[] selection = splitAlias(value.trim());
    return new Metric(reference(selection[0]), selection[1]);
  }

  private static String[] splitAlias(String value) {
    int clause = clauseAt(value, "AS");
    if (clause < 0) {
      return new String[] {value, null};
    }
    String alias = value.substring(clause + "AS".length()).trim();
    if (!NAME.matcher(alias).matches()) {
      throw new IllegalArgumentException("Invalid output alias: " + alias);
    }
    return new String[] {value.substring(0, clause).trim(), identifier(alias)};
  }

  private static int clauseAt(String value, String keyword) {
    Matcher tokens = TOKEN.matcher(value);
    int depth = 0;
    while (tokens.find()) {
      String token = tokens.group();
      if (token.equals("(")) {
        depth++;
      } else if (token.equals(")")) {
        depth--;
      } else if (depth == 0
          && token.equalsIgnoreCase(keyword)
          && tokens.start() > 0
          && Character.isWhitespace(value.charAt(tokens.start() - 1))) {
        return tokens.start();
      }
    }
    return -1;
  }

  static List<String> references(List<String> input) {
    List<String> result = new ArrayList<>();
    for (String name : input) {
      result.add(reference(name.trim()));
    }
    return result;
  }

  private static String reference(String name) {
    Matcher parts = REFERENCE.matcher(name);
    return parts.matches()
        ? identifier(parts.group(1)) + "." + identifier(parts.group(2))
        : identifier(name);
  }

  private static String identifier(String value) {
    // The API uses double quotes to distinguish case-sensitive names. Convert the CLI's
    // backtick spelling to the equivalent API identifier and retain double quotes.
    if (value.length() >= 2 && value.startsWith("`") && value.endsWith("`")) {
      return "\""
          + value.substring(1, value.length() - 1).replace("``", "`").replace("\"", "\"\"")
          + "\"";
    }
    return value;
  }

  private static SortKey sortKey(String value) {
    Matcher sort = SORT.matcher(value);
    if (!sort.matches()) {
      throw new IllegalArgumentException(
          "Invalid --order-by '" + value + "'; use '<output> [ASC|DESC] [NULLS FIRST|LAST]'");
    }
    String direction = sort.group(2) == null ? null : sort.group(2).toUpperCase(Locale.ROOT);
    String nulls = sort.group(3) == null ? null : sort.group(3).toUpperCase(Locale.ROOT);
    return new SortKey(identifier(sort.group(1)), direction, nulls);
  }

  @Nullable
  private static Long number(@Nullable String value, String option) {
    if (value == null) {
      return null;
    }
    try {
      long parsed = Long.parseLong(value.trim());
      if (parsed < 0) {
        throw new IllegalArgumentException(option + " must be nonnegative, got " + value);
      }
      return parsed;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          option + " must be a nonnegative integer, got " + value, e);
    }
  }
}
