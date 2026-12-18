# Internal StarRocks adapter

This change adds the native syntax and rendering implementation for StarRocks 4.1.4.
It depends on the shared dialect capabilities and aggregate rewrites. The adapter implementation
was introduced separately from production registration. The subsequent enablement change registers
StarRocks in the Java API and CLI; see [StarRocks usage](starrocks.md).

## Components

- The unmodified [official grammar](../src/main/antlr/starrocks/README.md) is pinned to
  StarRocks 4.1.4 (`4a9848edf03f5c936dac664b2d52527f48e72eb0`) and generated in a private package.
- `StarRocksSyntax` protects literal, comment and native type boundaries.
- `StarRocksNative` retains native AST structure around bindable field operands and lambda scope.
- `StarRocksDialect` integrates the grammar, Calcite SQL tree, native function classification and
  target rendering. Parsing a function does not establish that every overload or argument is valid.
- The packaged catalogs contain 546 scalar names and 268 aggregate names exported from
  `4.1.4-4a9848e`. Compilation loads these files locally and makes no engine connection.
- `StarRocksArrayFilters` preserves excluded-row, genuine NULL, ordering and DISTINCT semantics.

The adapter assumes the default StarRocks string/operator profile. It does not promise compatibility
with ANSI_QUOTES, NO_BACKSLASH_ESCAPES or PIPES_AS_CONCAT sessions.

## Independent tests

```shell
./gradlew build :cli:installDist
```

Grammar and dialect tests cover quoting, native arrays/maps/JSON/lambdas, null-safe comparison,
casts, conditional aggregates, classification boundaries and invalid/trailing statements.
`TestStarRocksAdapterPlanning` injects the adapter through the existing test factory to test binding,
planning, rendering, Explain and dimension discovery without changing production registration.
Before enablement, the adapter PR verifies that the default API lists only Trino and rejects
StarRocks. The enablement PR updates that assertion to verify public registration.

Golden fixtures, the public API/CLI integration suite, engine acceptance runner and user usage
documentation are introduced by the subsequent enablement change.
