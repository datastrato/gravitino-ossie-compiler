<!--
  Copyright 2026 Datastrato Inc.
-->

# StarRocks

The target release is **StarRocks 4.1.4**. OSSIE and the shared compiler planner define query
semantics; the official StarRocks 4.1 reference and the pinned 4.1.4 grammar define target SQL.
Execution acceptance checks the actual release with `current_version()`. LineSQL is only a
secondary reference for test ideas. It is not a dependency or a feature-support authority.

The adapter reads Layer 1 models and accepts Layer 3 requests, then emits one SQL statement.
The caller executes it. It does not add a Layer 2 query entry point.

## Connecting a registered Gravitino model

The calling application can resolve a model by `catalog.schema.model`, load its current
definition through the Gravitino client, and pass an in-memory snapshot to the compiler.
No YAML file is required: `OssieModel.parse` also accepts JSON. The model identifier locates
the model; dataset source identifiers locate the physical tables used by the generated SQL.

Gravitino's native response is not itself an Ossie document. The integration must adapt
the model name, declared Ossie version, comment and definition. In particular, native
`source.namespace` plus `source.name` becomes an escaped table identifier, and `primaryKey`,
`uniqueKeys`, `fromColumns`, `toColumns`, `dimension.isTime`, `aiContext` and `customExtensions`
use their Ossie property names. Vendor data and expressions remain unchanged. Reuse
Gravitino's document converter when the chosen client version provides it, or test an
explicit adapter against that version; do not apply a naming strategy to opaque payloads.

The application is responsible for model and source permissions, model-version selection,
execution identity and submitting the resulting SQL. Compile success does not prove that
the target session can resolve or read a source catalog. Loading by model name and compiling
a dimensions/metrics request remains Layer 3.

## Build and use

Build with JDK 17. The library and CLI run on Java 8 or later:

```shell
./gradlew build :cli:installDist
compiler=cli/build/install/semantic-query-compiler/bin/semantic-query-compiler
model=src/test/resources/golden/fixtures/starrocks-retail/model.yaml
"$compiler" dialects
"$compiler" compile --model "$model" --dialect starrocks \
  --dimensions customers.region \
  --metrics orders.total_revenue --metrics returns.total_returns
"$compiler" explain --model "$model" --dialect starrocks \
  --dimensions customers.region --metrics orders.total_revenue --format text
"$compiler" dimensions --model "$model" --dialect starrocks \
  --metrics orders.total_revenue --metrics returns.total_returns
```

The fixture reads `starrocks_compiler` tables; change those source names to your database or
catalog. Every referenced member needs a StarRocks expression. Trino is not a fallback:

```yaml
expression:
  dialects:
    - dialect: STARROCKS
      expression: SUM(amount)
    - dialect: TRINO
      expression: SUM(amount)
```

The Java API is unchanged. Check the result and diagnostics before reading SQL:

```java
Result<CompiledQuery> result =
    SemanticQueryCompiler.create().compile(model, query, "starrocks");
```

## Reviewable implementation layers

The shared [aggregate FILTER rules](aggregate-filters.md), [planning and binding capabilities](dialect-capabilities.md),
are introduced together by the shared-capabilities PR. The [internal adapter](starrocks-adapter.md)
includes the [pinned grammar frontend](../src/main/antlr/starrocks/README.md), binding and rendering.
This enablement change registers that adapter and adds public API/CLI integration, golden cases
and acceptance tooling. The adapter reuses shared hooks rather than target-name checks in the planner.

## Implementation and official references

The [unmodified official grammar](../src/main/antlr/starrocks/README.md) is pinned to tag
`4.1.4`, commit `4a9848edf03f5c936dac664b2d52527f48e72eb0`. It validates expressions before binding
and validates the complete generated statement. Calcite still supplies the shared SQL tree.
Native syntax that Calcite cannot represent is retained around structured, bindable operands;
lambda parameters and native type syntax are kept out of model-field resolution.

There is no small hand-maintained function allowlist. The packaged catalogs were exported with
`SHOW FULL BUILTIN FUNCTIONS` from `4.1.4-4a9848e`: 546 scalar names and 268 aggregate names.
Acceptance checks these classifications against the running engine. This identifies function
kinds, not all valid overloads; the engine validates types and argument values. Compilation
loads these resources locally and never connects to StarRocks.

| Area | Official definition | Compiler behavior and execution evidence |
| --- | --- | --- |
| Identifiers and strings | [4.1.4 lexer](https://github.com/StarRocks/starrocks/blob/4.1.4/fe/fe-grammar/src/main/antlr/com/starrocks/grammar/StarRocksLex.g4) | Backticks, single/double quotes, escaped quotes and backslashes; literal contents never become field references. |
| Comparisons and operators | [Operators](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_WHERE_operator/), [4.1.4 grammar](https://github.com/StarRocks/starrocks/blob/4.1.4/fe/fe-grammar/src/main/antlr/com/starrocks/grammar/StarRocks.g4) | `<=>`, arithmetic, boolean expressions and native operator precedence, including `DIV` and `||`. |
| Joins | [JOIN](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_JOIN/) | Shared relationship planning; repeated keys, unmatched rows, multi-hop paths and INNER JOIN are executed in acceptance. |
| Aggregates | [GROUP BY](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_GROUP_BY/) | Standard aggregates and target-native aggregate classification. Multi-fact bitmap, NDV, HLL and array results retain their own empty-input values. |
| Aggregate filters | [FILTER](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_GROUP_BY/#parameters) | Conditional arguments for SUM/COUNT/AVG/MIN/MAX, including DISTINCT. Arrays use packed values and predicates so excluded rows do not become NULL elements; Ordering, DISTINCT and genuine NULL elements are retained, including ordered distinct filters. |
| Arrays and lambdas | [Array functions](https://docs.starrocks.io/docs/category/array/), [Lambda expressions](https://docs.starrocks.io/docs/sql-reference/sql-functions/Lambda_expression/) | Typed arrays, subscripts, ARRAY_MAP, ARRAY_FILTER and ARRAY_SLICE; lambda scope and source-field binding are checked by actual result tests. |
| Maps and JSON | [MAP](https://docs.starrocks.io/docs/sql-reference/data-types/semi_structured/Map/), [JSON](https://docs.starrocks.io/docs/sql-reference/data-types/semi_structured/Json/) | Native constructors, map subscripts, PARSE_JSON and JSON arrows. |
| Casts and time | [CAST](https://docs.starrocks.io/docs/sql-reference/sql-functions/cast/), [DATETIME](https://docs.starrocks.io/docs/sql-reference/data-types/date-types/DATETIME/) | Native types including STRING, LARGEINT, DECIMAL256 and complex casts; DATETIME literals preserve microseconds. DATETIME(p) is not in the 4.1.4 type grammar. |
| Volatile fields | [RAND](https://docs.starrocks.io/docs/sql-reference/sql-functions/math-functions/rand/) | Safe volatile calls or complete complex fields are projected once before join fan-out; unsupported caller guards produce diagnostics. UUID, seeded RAND and volatile lambdas are checked across groups and output aliases. |
| Sorting and pagination | [ORDER BY](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_ORDER_BY/), [LIMIT](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_LIMIT/), [OFFSET](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_OFFSET/) | Explicit NULL placement, LIMIT/OFFSET, offset-only and BIGINT boundary cases. |
| Inline sources | [Subquery](https://docs.starrocks.io/docs/sql-reference/sql-statements/table_bucket_part_index/SELECT/SELECT_subquery/) | One read-only native query; multiple statements, parameters, EXPLAIN and INTO OUTFILE are rejected as dataset sources. |

The official grammar includes some productions the engine analyzer does not implement. For
example, 4.1.4 rejects bracket slicing `a[1:2]`; use its supported `ARRAY_SLICE(a, offset, length)`.
Grammar acceptance alone is not execution compatibility.

### Preserving Layer 3 results

StarRocks does not use the shared planner's correlated dimension lookup optimization. The
[official Lateral Join documentation](https://docs.starrocks.io/docs/using_starrocks/Lateral_join/)
excludes subqueries. A dialect capability selects the existing fact-row deduplication strategy:
original fact rows are numbered before joining, so even physically identical facts remain
separate and repeated dimension matches count once per group. Explain reports
`ROW_DEDUPLICATION`. The unpartitioned window can be expensive on large fact tables.

For native multi-fact aggregates, the compiler computes the actual aggregate over an empty
input and uses that value only for groups absent from its branch. Pure built-in formulas can
use an uncorrelated one-row relation, avoiding LATERAL and preserving each aggregate's return
type and empty value. Expressions that may raise explicit errors or call unclassified UDFs
retain the existing guarded strategy; they need a target-supported equivalent before they
can use an uncorrelated empty-input calculation.

Array FILTER lowering keeps `(value, predicate)` together during aggregation, filters the
packed rows and extracts the values afterwards. This retains a genuine NULL element while
removing an excluded row. It preserves ordering and DISTINCT, including `ARRAY_AGG_DISTINCT(value ORDER BY ...)`
and `ARRAY_AGG(DISTINCT value ORDER BY ...)`. Named sort keys, multiple keys, ASC/DESC,
and explicit NULL placement stay inside the packed ARRAY_AGG. Filtering happens before
removing duplicate values, so an excluded duplicate cannot hide a retained value.

StarRocks documents that [ARRAY_DISTINCT may reorder its output](https://docs.starrocks.io/docs/sql-reference/sql-functions/array-functions/array_distinct/).
For ordered arrays the adapter instead retains the first position of every value in the
sorted, filtered array with ARRAY_POSITION and ARRAY_FILTER; NULL is a searchable value.
A singleton ARRAY_MAP binds the array once, avoiding repeated aggregate evaluation or
resampling volatile values. Unordered arrays continue to use ARRAY_DISTINCT. The stable
path needs linear auxiliary space and can take quadratic time for large arrays; it does
not impose a silent size limit. Empty/all-excluded inputs remain NULL; retained NULLs
produce a real array element, with duplicate NULLs reduced to one. StarRocks 4.1.4's direct
ARRAY_AGG FILTER produces NULL placeholders for excluded rows, so passing the expression
through directly would not satisfy the compiler's row-filter semantics.

Custom aggregate kinds use the existing model `GRAVITINO.aggregate_functions` declaration.
Scalar UDFs can appear in model field expressions and are sampled as complete fields. The
application remains responsible for deploying its UDFs and supplying valid signatures.

The supported session profile uses the default string/operator modes (`ONLY_FULL_GROUP_BY`
in the acceptance image). `ANSI_QUOTES`, `NO_BACKSLASH_ESCAPES` and `PIPES_AS_CONCAT` are not
this adapter's profile. NULL ordering is made explicit. Offset-only requests use
`Long.MAX_VALUE - offset`; explicit limits are capped to that bound so the engine's
`limit + offset` calculation cannot overflow.

The compiler's existing Layer 3 boundaries still apply: no Layer 2 SQL interface, HAVING,
one-to-many paths, self-relationships, window metrics or cross-dataset aggregate arguments.
These are semantic-interface boundaries, not claims that StarRocks lacks those SQL features.

## Local validation

`./gradlew build` runs Java/CLI tests, reviewed SQL and Explain snapshots, and CLI license
checks. The official grammar generator is build-only; its dependencies are not added to the
runtime. Upstream grammar attribution ships in the library and CLI NOTICE files.

With Docker running and PyMySQL 1.1.2 installed:

```shell
./gradlew :cli:installDist
python3 -m unittest discover -s src/test/python -p test_starrocks_results.py
python3 src/test/python/starrocks_acceptance.py
```

The default is `starrocks/allin1-ubuntu:4.1.4`; the runner checks the exact release and its
function catalog. It executes packaged CLI output and compares results with independently
specified values, cross-group sample invariants and twelve seeded row-oracle cases.
SQL and `report.json` are written to `build/starrocks-acceptance/`.

For an existing test engine:

```shell
python3 src/test/python/starrocks_acceptance.py --host 127.0.0.1 --port 9030 --user root
```

Set `STARROCKS_TEST_PASSWORD` if needed. The runner creates and drops only its UUID database;
it starts/removes its own container when no host is supplied. Other releases require explicit
`--image` and `--expected-version` arguments. The earlier 3.5.21 run is supplemental evidence,
not the target compatibility baseline.

The re-split branch passed 525 library tests, 28 CLI tests and all 11 Python unit tests
(including five result-comparator tests). The earlier 4.1.4 execution run passed all 52 cases
(37 fixed, three volatile-sampling checks and twelve seeded randomized cases); the community
also reproduced that result. This PR reorganization did not rerun the engine: production
compiler code, execution fixtures and runner are unchanged from the validated implementation.
Generated SQL and the execution report are written under `build/starrocks-acceptance/` when
the commands above are rerun.


### Ordered distinct filter regression coverage

The adapter tests cover both spellings, ASC/DESC, NULLS FIRST/LAST, implicit ASC,
multiple/different sort keys, integer DIV, volatile values, global and multi-fact grouping,
and parser round-trips of generated SQL. The acceptance fixture adds thirteen cases for
ordered duplicate values, retained NULLs, FALSE/UNKNOWN filters, other sort keys and DIV.
These new engine-result expectations have compilation coverage; they were not executed
against StarRocks as part of the 2026-12-16 update (SQL execution was explicitly excluded).
