/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.datastrato.gravitino.semantic.compiler.internal.CompilerFailure;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Reads the golden models with the compiler's YAML scalar and document rules. */
public final class GoldenModelDocuments {
  private GoldenModelDocuments() {}

  public static void main(String[] files) throws IOException {
    ObjectMapper json = new ObjectMapper();
    ObjectNode documents = json.createObjectNode();
    for (String file : files) {
      try {
        documents.set(file, OssieModelReader.readDocument(Files.readString(Path.of(file))));
      } catch (CompilerFailure invalid) {
        // The runner requires both operations to expect E_INVALID_INPUT for an unreadable model.
      }
    }
    json.writeValue(System.out, documents);
  }
}
