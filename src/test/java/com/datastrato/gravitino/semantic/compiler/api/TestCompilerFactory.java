/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.api;

import com.datastrato.gravitino.semantic.compiler.internal.planning.PathFinder;
import com.datastrato.gravitino.semantic.compiler.internal.sql.Dialect;
import com.datastrato.gravitino.semantic.compiler.internal.sql.RestrictedTrinoDialect;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Installs the test-only dialect capabilities selected by conformance fixtures. */
public final class TestCompilerFactory {
  private TestCompilerFactory() {}

  public static SemanticQueryCompiler create(int limit, Dialect dialect) {
    return new SemanticCompilerImpl(limit, dialect);
  }

  /** Compiles a fixture with the test dialect and an optional path-search budget. */
  public static void main(String[] args) throws IOException {
    ObjectMapper mapper = new ObjectMapper();
    Result<OssieModel> model = OssieModel.parse(Files.readString(Path.of(args[0])));
    SemanticQuery query = mapper.readValue(Path.of(args[1]).toFile(), SemanticQuery.class);
    Result<?> result = model;
    if (model.isSuccess()) {
      int pathBudget = args.length > 2 ? Integer.parseInt(args[2]) : PathFinder.DEFAULT_BUDGET;
      result =
          create(pathBudget, new RestrictedTrinoDialect())
              .compile(model.getValue(), query, "trino");
    }
    mapper.writeValue(System.out, result);
  }
}
