/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import com.datastrato.gravitino.semantic.compiler.internal.CompilerFailure;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.annotation.Nullable;

/** Immutable registry of the dialects the compiler ships with. */
public final class DialectRegistry {
  private final Map<String, Dialect> dialects;

  /**
   * Creates a registry with case-insensitive dialect identifiers.
   *
   * @param dialects dialects in diagnostic display order
   * @throws IllegalArgumentException if dialect identifiers are duplicated ignoring case
   */
  public DialectRegistry(Dialect... dialects) {
    Map<String, Dialect> registered = new LinkedHashMap<>();
    for (Dialect dialect : dialects) {
      String name = dialect.name();
      if (name == null || name.trim().isEmpty()) {
        throw new IllegalArgumentException(
            "Empty dialect identifier from " + dialect.getClass().getName());
      }
      String key = name.toUpperCase(Locale.ROOT);
      if (registered.containsKey(key)) {
        throw new IllegalArgumentException("Duplicate dialect: " + key);
      }
      registered.put(key, dialect);
    }
    this.dialects = Collections.unmodifiableMap(registered);
  }

  /**
   * Lists the registered dialects.
   *
   * @return immutable alphabetically ordered uppercase names
   */
  public List<String> names() {
    List<String> names = new ArrayList<>(dialects.keySet());
    Collections.sort(names);
    return Collections.unmodifiableList(names);
  }

  /**
   * Resolves a dialect or reports an unsupported-dialect diagnostic.
   *
   * @param dialect requested dialect
   * @param location diagnostic location
   * @return matching implementation
   */
  public Dialect require(@Nullable String dialect, String location) {
    Dialect found = dialect == null ? null : dialects.get(dialect.toUpperCase(Locale.ROOT));
    if (found == null) {
      throw new CompilerFailure(
          "E_UNSUPPORTED_DIALECT",
          (dialects.isEmpty()
                  ? "No dialects are installed"
                  : "Supported dialect"
                      + (dialects.size() == 1 ? ": " : "s: ")
                      + String.join(", ", dialects.keySet()))
              + "; received: "
              + dialect,
          location,
          null);
    }
    return found;
  }
}
