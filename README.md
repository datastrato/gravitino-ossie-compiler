<!--
  Copyright 2026 Datastrato Inc.
-->

# Ossie Semantic Query Compiler

The compiler turns an Apache Ossie Layer 3 query into SQL. Java callers supply an
Ossie model and a query, and receive a SQL statement with its projected columns or a diagnostic.

Build and test the Java library with JDK 17 and the Gradle wrapper.

```sh
./gradlew build
```

For installation, query examples and Java embedding, see the [user guide](docs/usage.md).

The library targets Java 8. Its public types are in
`com.datastrato.gravitino.semantic.compiler.api`.

## Conformance tests

Run `./gradlew test` to compare the Java API's SQL, Explain trees, and diagnostics
against the [golden cases](src/test/resources/golden/cases). Each case identifies
the rules it covers. The test suite writes the index to
`build/golden-actual/rule-coverage.tsv`. To update reviewed SQL and plan snapshots
for selected cases, run `./gradlew updateGoldens -PgoldenCases=<case-id>` and
inspect the resulting diff.

Imported Apache Ossie cases record their upstream IDs and revisions in their
manifests. Their attribution is in the [golden fixture NOTICE](src/test/resources/golden/NOTICE).

In an expected result CSV, `\N` stands for SQL NULL. Prefix a literal leading
backslash with a second backslash, so `\\N` represents the string `\N`.
Use `true` and `false` for Boolean columns. The runner compares `REAL` and
`DOUBLE` at their declared precision, so `1.0E7` and `10000000.0` match.
A grouped floating-point dimension may return either sign of zero. For metrics,
the comparison checks the sign.
In arrays, rows and maps, a `DECIMAL` can be a JSON number such as `2.10`.
Use Base64 for `VARBINARY` values, for example `EjQ=` for `X'1234'`.
Represent a MAP with ARRAY, ROW or MAP keys as a JSON array of `[key, value]` pairs.
Write `TIME WITH TIME ZONE` and `TIMESTAMP WITH TIME ZONE` values in UTC,
including those inside collections. This distinguishes the two occurrences of a
local clock time during a daylight-saving change.

With JDK 17 on PATH, Docker and PyYAML 6.0.3 installed, run the packaged CLI
against the shared cases and execute the generated SQL on Trino 478.

```sh
./gradlew test :cli:installDist
python3 -m unittest discover -s src/test/python
python3 src/test/python/trino_acceptance.py
```

The runner checks the Trino expression trees from every golden model and query and
each differential seed against the target image's parser. For cases with a
hand-written SQL reference, it compares the result rows and column types on
Trino. The runner checks the distributed TPC-DS SF1 plans and executes both
two-hop strategies against their references. Pass `--execute-tpcds` to compare
rows for the other SF1 cases. Search-limit fixtures also run through the packaged
CLI. A test-only Java adapter disables native aggregate filters and null ordering.
The runner executes its rewritten SQL on Trino and compares it with native SQL.

To measure median elapsed time and physical input bytes on stored SF1 data, run
`python3 src/test/python/tpcds_benchmark.py`. It writes the measured and
reference values to `build/tpcds-benchmark.json`.
