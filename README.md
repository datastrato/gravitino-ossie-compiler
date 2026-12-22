<!--
  Copyright 2026 Datastrato Inc.
-->

# Ossie Semantic Query Compiler

The compiler turns an [Apache Ossie](https://github.com/apache/ossie) semantic model and a
[Layer 3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/spec_layers.md#layer-3--wide-table-query-interface)
(wide-table) query into one SQL statement for a target engine. Ossie defines four layers: the model,
relational queries over it, wide-table queries, and an ontology. A Layer 3 query names dimensions,
metrics and an optional filter. The compiler derives the joins from the model's relationships,
counts each fact row once per group even when the data violates a declared cardinality, and combines
metrics from several fact datasets. It never executes SQL.

The compiler is available as a Java library and a command-line tool.

## Status

- Version `0.1.0-SNAPSHOT`. It is not published to Maven Central. Build it from source.
- Targets: Trino, StarRocks and PostgreSQL. Trino SQL is tested on Trino 478. See the
  [StarRocks guide](docs/starrocks.md) and the [PostgreSQL guide](docs/postgres.md) for their
  expression subsets and execution validation.
- Models follow Ossie `0.2.0.dev0`. Ossie `0.3.0.dev0` models are also read. Only
  expressions written for the target dialect are compiled, not the portable `OSSIE_SQL_2026`.

## Example

The [retail model](src/test/resources/golden/fixtures/retail/model.yaml) defines `customers`,
`orders` and `returns`, with a relationship from each fact dataset to `customers`. Ask for revenue
and returns by customer region:

```sh
semantic-query-compiler compile --model model.yaml --dialect trino \
  --dimensions customers.region \
  --metrics orders.total_revenue --metrics returns.total_returns
```

The compiler aggregates each fact dataset in its own branch and combines the branches on
`region`. On the [Layer 3 example data](src/test/resources/golden/fixtures/retail/data/setup.sql),
Trino returns:

| region | total_revenue | total_returns |
| --- | ---: | ---: |
| EAST | 350 | 25 |
| WEST | 300 | NULL |
| NORTH | NULL | 10 |

Joining all three tables before aggregating would count customer C1's return once for each of
their two orders, and starting from `orders` would drop NORTH. Run the same request with `explain`
to see the chosen paths and how each branch counts its rows.

## Quick start

Build with JDK 17. The library runs on Java 8 or later.

```sh
./gradlew :cli:installDist
compiler=cli/build/install/semantic-query-compiler/bin/semantic-query-compiler
model=src/test/resources/golden/fixtures/retail/model.yaml

"$compiler" describe --model "$model"
"$compiler" dimensions --model "$model" --dialect trino \
  --metrics orders.total_revenue --metrics returns.total_returns
"$compiler" compile --model "$model" --dialect trino \
  --dimensions customers.region --metrics orders.total_revenue \
  --filter "orders.amount >= 100"
"$compiler" explain --model "$model" --dialect trino \
  --dimensions customers.region --metrics orders.total_revenue --format text
```

`describe` lists the datasets, fields, metrics and relationships of a model. `dimensions` lists
the fields that can group all the given metrics. Run `"$compiler" --help` or
`"$compiler" <command> --help` for every option.

To call the compiler from Java, install the library into your local Maven repository:

```sh
./gradlew :publishToMavenLocal
```

Then depend on `com.datastrato.gravitino:gravitino-ossie-compiler:0.1.0-SNAPSHOT`:

```java
Result<OssieModel> loaded = OssieModel.parse(modelYaml);
SemanticQuery query = SemanticQuery.fromJson(new ObjectMapper().readTree(
    "{\"dimensions\":[\"customers.region\"],\"metrics\":[\"orders.total_revenue\"]}"));
Result<CompiledQuery> result =
    SemanticQueryCompiler.create().compile(loaded.getValue(), query, "trino");
if (result.isSuccess()) {
  System.out.println(result.getValue().getSql());
} else {
  System.err.println(result.getDiagnostics());
}
```

Check `loaded.isSuccess()` before using the model. See the [reference](docs/reference.md) for
query options, the Java API and error codes.

## Limitations

- Layer 2 queries are not supported: SQL over the model, `HAVING`, paths from a one side to a
  many side, and self-relationships.
- Window metrics and aggregates whose arguments read several datasets are rejected.
- When a branch cannot deduplicate on the dimension side, it numbers every row of its fact
  dataset with `ROW_NUMBER() OVER ()`. Trino evaluates that window without partitioning, which
  can be slow on large tables. Filters and dimension expressions that call functions often take
  this path. Explain shows it as `ROW_DEDUPLICATION`.

## Documentation

- [StarRocks](docs/starrocks.md): model expressions, SQL behavior, limitations and local execution tests.

- [PostgreSQL](docs/postgres.md): model expressions, SQL behavior, limitations and local execution tests.

- [Reference](docs/reference.md): CLI, query JSON, extensions, model support, Java API, Explain
  and error codes.
- [Design](design-docs/semantic-query-compiler-design.md): query semantics, architecture and
  design choices.

## Development

`./gradlew build` compiles the code and runs the unit and golden tests. The
[golden cases](src/test/resources/golden/cases) compare SQL, Explain trees and diagnostics.
To update reviewed snapshots for selected cases, run
`./gradlew updateGoldens -PgoldenCases=<case-id>` and review the diff.

With Docker and PyYAML 6.0.3 installed, run the packaged CLI against the same cases and execute the
generated SQL on Trino 478:

```sh
./gradlew test :cli:installDist
python3 -m unittest discover -s src/test/python
python3 src/test/python/trino_acceptance.py
```

Pass `--execute-tpcds` to also compare rows for the TPC-DS SF1 cases.
`python3 src/test/python/tpcds_benchmark.py` measures elapsed time and input bytes against
hand-written SQL.

Pull requests run the Gradle build, Python unit tests, and full Trino acceptance suite, including
all TPC-DS SF1 result comparisons. To also run the Parquet performance benchmarks, select
**Actions → Compiler CI → Run workflow**. The run uploads `tpcds-benchmark.json` as an artifact.

## License

[Apache License 2.0](LICENSE)

The CLI distribution bundles third-party libraries. Their licenses and notices are listed in
[cli/LICENSE.bin](cli/LICENSE.bin) and [cli/NOTICE.bin](cli/NOTICE.bin), which the distribution ships
as `LICENSE` and `NOTICE`. `./gradlew check` fails when that list, the license texts or the notices no
longer match the bundled libraries.
