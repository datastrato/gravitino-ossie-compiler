/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.ir;

import com.datastrato.gravitino.semantic.compiler.internal.binding.Identifiers;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Pairs Ossie output identifiers with unambiguous SQL column names inside the plan. */
public final class OutputNames {
  private final List<String> keys = new ArrayList<>();
  private final Map<String, String> references = new LinkedHashMap<>();
  private final Map<String, String> labels = new LinkedHashMap<>();
  private final Set<String> repeatedLabels = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

  /**
   * @param names projection identifiers, including delimiters on quoted names
   */
  public OutputNames(List<String> names) {
    Set<String> reserved = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    Set<String> used = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    for (String name : names) {
      if (!reserved.add(labelOf(name))) {
        repeatedLabels.add(labelOf(name));
      }
    }
    int next = 0;
    for (String name : names) {
      String label = labelOf(name);
      String key = label;
      if (!used.add(key)) {
        do {
          key = "_output_" + next++;
        } while (reserved.contains(key));
      }
      keys.add(key);
      references.put(Identifiers.normalize(name), key);
      labels.put(key, label);
    }
  }

  private static String labelOf(String name) {
    return name.startsWith("\"") && name.endsWith("\"") ? Identifiers.normalize(name) : name;
  }

  /**
   * @return internal SQL keys in projection order
   */
  public List<String> keys() {
    return Collections.unmodifiableList(keys);
  }

  /**
   * @param name an ORDER BY identifier as written
   * @return its key, or null if the output was not requested
   */
  public String resolve(String name) {
    return references.get(Identifiers.normalize(name));
  }

  /**
   * @param key internal SQL key
   * @return public column label
   */
  public String label(String key) {
    return labels.getOrDefault(key, key);
  }

  /**
   * @param key internal SQL key
   * @return whether Trino needs a positional sort to distinguish the final labels
   */
  public boolean requiresOrdinal(String key) {
    return repeatedLabels.contains(label(key));
  }

  /**
   * @param selection internal keys
   * @return their labels in selection order
   */
  public List<String> labels(List<String> selection) {
    List<String> result = new ArrayList<>();
    for (String key : selection) {
      result.add(label(key));
    }
    return result;
  }
}
