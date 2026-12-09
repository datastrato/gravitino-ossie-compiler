<!--
  Copyright 2026 Datastrato Inc.
-->

# Using the semantic query compiler

Run these examples from the repository root with JDK 17. The Gradle distribution
contains a launcher and an executable JAR. The commands read UTF-8 model and
query files and write their output to standard output.

```sh
./gradlew :cli:installDist
compiler=cli/build/install/semantic-query-compiler/bin/semantic-query-compiler
model=src/test/resources/golden/fixtures/retail/model.yaml

"$compiler" dialects
"$compiler" describe --model "$model"
```

`dialects` lists Trino in this release. `describe` lists datasets, fields,
metrics and relationships in declaration order. To find the fields that can
group several metrics together, repeat `--metrics` for each one.

```sh
"$compiler" dimensions --model "$model" --dialect trino \
  --metrics orders.total_revenue --metrics returns.total_returns
```

## Compile a query

The retail model defines two measures on separate datasets. Both can be
grouped by `customers.region`. Each fact dataset contributes its own aggregate
at that grain.

```sh
"$compiler" compile --model "$model" --dialect trino \
  --dimensions customers.region \
  --metrics orders.total_revenue --metrics returns.total_returns
```

`compile` writes a single SQL statement. Run it on a Trino instance that
exposes the sources named in the model. To inspect the chosen join paths and
the grouping of each measure, run the same request with `explain`.

```sh
"$compiler" explain --model "$model" --dialect trino \
  --dimensions customers.region \
  --metrics orders.total_revenue --metrics returns.total_returns --format text
```

The default Explain output is JSON. When several relationship paths are
available, use the selectors returned by `dimensions` to name the path in a
dimension's `using` list or the query's `filter_using` list.

| Option | Purpose |
| --- | --- |
| `--dimensions`, `--metrics` | Select fields and metrics. Repeat the option for each selection and use `AS` to set an output name. |
| `--filter`, `--filter-using` | Filter rows and select a relationship path for the filter. |
| `--inner-join` | Keep matched rows on the named relationship. |
| `--order-by`, `--limit`, `--offset` | Sort or paginate the output. Sort keys refer to output names. |
| `--extension` | Enable an optional behavior such as `cross-dataset-filter` or `dimension-expressions`. |

## Read a query from JSON

Save this request as `query.json`. The selections are the same as in the CLI
example.

```json
{
  "dimensions": ["customers.region"],
  "metrics": ["orders.total_revenue", "returns.total_returns"]
}
```

```sh
"$compiler" compile --model "$model" --dialect trino --query-file query.json
```

Supply the complete query in the file when using `--query-file`. Exit code
`0` means success, `1` indicates a compiler diagnostic, and `2` indicates
invalid command input or a file error. Use `--diagnostics-format json` to read a
single object with a `diagnostics` array from standard error for either failure.
JSON query files use `filter_using`, `inner_join` and `order_by`. Ordinary sorts use
the requested keys. Pagination appends the remaining dimensions for a stable order.

## Embed the Java library

Use the types in `com.datastrato.gravitino.semantic.compiler.api`. The caller
supplies YAML or JSON model text. Loading validates the model structure and references
before the model can be passed to the compiler.

```java
Result<OssieModel> loaded = OssieModel.parse(modelText);
if (!loaded.isSuccess()) {
  Diagnostic error = loaded.getDiagnostics().get(0);
  System.err.println(error.getCode() + " at " + error.getLocation());
  return;
}
OssieModel model = loaded.getValue();
SemanticQueryCompiler compiler = SemanticQueryCompiler.create();
SemanticQuery query = new SemanticQuery(
    Collections.singletonList(SemanticQuery.Dimension.reference("customers.region")),
    Arrays.asList(SemanticQuery.Metric.reference("orders.total_revenue"),
                  SemanticQuery.Metric.reference("returns.total_returns")),
    null, null, null, null, null, null, null);

Result<CompiledQuery> result = compiler.compile(model, query, "trino");
if (result.isSuccess()) {
  System.out.print(result.getValue().getSql());
} else {
  System.err.println(result.getDiagnostics().get(0).getCode());
}
```

`explain(model, query, "trino")` returns the logical plan. For each join branch, it shows the
dimension lookups or the general key relation used to generate SQL.
`listDimensions(model, metrics, "trino")` returns the fields shared by the given metrics.
On success, `getValue().getColumns()` lists output names, original model members
and declared types in projection order. `getMetadata()` reports compiler and
model versions on success and failure. Reuse the same immutable model snapshot
across calls and threads to share its structural index.

If a search returns `E_PATH_SEARCH_LIMIT`, retry with a higher limit through
`SemanticQueryCompiler.createWithPathSearchLimit(50_000)` or the CLI option
`--path-search-limit 50000`. The default is 10,000 per operation. The caller
chooses the execution identity and any function allowlist before submitting SQL.
The engine enforces its data and function permissions.
