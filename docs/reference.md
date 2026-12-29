<!--
  Copyright 2026 Datastrato Inc.
-->

# Reference

This page describes the command-line tool, the query format, the supported model features, the
Java API, Explain output and error codes. The [README](../README.md) shows how to build and run
the compiler. The [design](../design-docs/semantic-query-compiler-design.md) explains how queries
are planned.

StarRocks usage and dialect-specific limits are described in the [StarRocks guide](starrocks.md).
PostgreSQL usage and dialect-specific limits are described in the
[PostgreSQL guide](postgres.md).

Examples use the [retail model](../src/test/resources/golden/fixtures/retail/model.yaml).

## Command-line tool

```text
semantic-query-compiler <command> [options]
```

| Command | Output |
| --- | --- |
| `compile` | One SQL statement. The command never executes it. |
| `explain` | The semantic plan as JSON, or as a text tree with `--format text`. |
| `dimensions` | JSON list of the fields that can group all the given metrics, with path choices. |
| `describe` | JSON description of the model's datasets, fields, metrics and relationships. |
| `dialects` | A JSON object whose `dialects` array lists the supported dialect names in uppercase, such as `{"dialects": ["POSTGRES", "STARROCKS", "TRINO"]}`. |

Options take the form `--name value` or `--name=value`. Repeat an option marked *repeatable* once
per value. `--help` or `-h` after a command prints its options.

| Option | Commands | Description |
| --- | --- | --- |
| `--model <path>` | all but `dialects` | Required. A local Ossie model in YAML or JSON. |
| `--dialect <name>` | `compile`, `explain`, `dimensions` | Required. The target dialect, case-insensitive. |
| `--metrics <ref>` | `compile`, `explain`, `dimensions` | Repeatable. A metric, such as `orders.total_revenue`. In `compile` and `explain`, add `AS alias` to name the output column; `dimensions` takes the plain metric reference. |
| `--dimensions <ref>` | `compile`, `explain` | Repeatable. A field, such as `customers.region`, optionally followed by `USING (relationship, ...)` and `AS alias`. |
| `--filter <expr>` | `compile`, `explain` | A row filter applied before aggregation. |
| `--filter-using <name>` | `compile`, `explain` | Repeatable. A relationship that selects the filter's path. |
| `--inner-join <name>` | `compile`, `explain` | Repeatable. A relationship joined with `INNER JOIN` instead of `LEFT JOIN`. |
| `--order-by <key>` | `compile`, `explain` | Repeatable. `<output> [ASC\|DESC] [NULLS FIRST\|LAST]`. |
| `--limit <n>`, `--offset <n>` | `compile`, `explain` | Nonnegative row count and rows to skip. |
| `--extension <name>` | `compile`, `explain` | Repeatable. Enables an [extension](#extensions). |
| `--query-file <path>` | `compile`, `explain` | Reads the query from a [JSON document](#query-json). Cannot be combined with query options. |
| `--format <json\|text>` | `explain` | Output format. Default `json`. |
| `--path-search-limit <n>` | `compile`, `explain`, `dimensions` | [Path search](#path-search-limit) budget. Default 10,000. |
| `--diagnostics-format <text\|json>` | all | Error output format. Default `text`. |

Results go to standard output and diagnostics to standard error. On failure standard output is
empty.

| Exit code | Meaning |
| --- | --- |
| `0` | Success, or help was printed. |
| `1` | A compiler diagnostic, including an invalid model. |
| `2` | Invalid arguments, an unreadable file, or malformed YAML or JSON (`E_INVALID_INPUT`). |

With `--diagnostics-format json`, standard error holds one JSON object:

```json
{"diagnostics":[{"code":"E_NAME_NOT_FOUND","message":"Unknown metric nope","location":"metrics","member":"nope"}]}
```

## Query JSON

`--query-file` and the Java method `SemanticQuery.fromJson` read the same document. The core
fields follow the
[Layer 3 JSON binding](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#37-illustrative-json-binding).
Unknown fields and `null` values give `E_INVALID_QUERY`.

| Field | Type | Description |
| --- | --- | --- |
| `dimensions` | array | A field reference string, or an object with `field`, optional `alias` and optional `using` (relationship names). With `dimension-expressions`, an object with `expression` and a required `alias`. |
| `metrics` | array | A metric reference string, or an object with `metric` and optional `alias`. |
| `filter` | string | Boolean row filter. |
| `filter_using` | array | Relationship names that select the filter's path. |
| `inner_join` | array | Relationship names joined with `INNER JOIN`. |
| `order_by` | array | Objects with `output`, optional `direction` (`ASC` or `DESC`) and optional `nulls` (`FIRST` or `LAST`). |
| `limit`, `offset` | integer | Nonnegative row count and rows to skip. |
| `extensions` | array | Names of [extensions](#extensions) to enable. |

```json
{
  "dimensions": [{"field": "customers.region", "alias": "area"}],
  "metrics": ["orders.total_revenue", "returns.total_returns"],
  "filter": "customers.region <> 'NORTH'",
  "order_by": [{"output": "total_revenue", "direction": "DESC"}],
  "limit": 10
}
```

The `dimensions`, `metrics` and `filter` fields come from Layer 3. The other fields are compiler
additions and are spelled in `snake_case`. From the first stable release, changes to this format
within a major version only add optional fields.

## Query behavior

A query needs at least one dimension or metric. The compiler returns the rows that
[Layer 3 §5](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#5-lowering)
defines.

### Results

- **Columns:** dimensions in request order, then metrics in request order.
- **Names:** the alias, or the last part of the reference. `customers.region` becomes `region`.
  Two columns with the same name give `E_NAME_COLLISION`, so `orders.total_amount` and
  `returns.total_amount` need an alias for at least one of them.
- **Rows:** one row per distinct combination of dimension values. NULL counts as one value. A
  query with only metrics returns one row, even when the filter matches nothing.
- **Order:** undefined unless the query sorts or paginates.

### Filters

The filter is evaluated on each joined row before aggregation, so it refers to fields such as
`orders.amount`, not to output names. It cannot contain aggregates, metric references or window
functions. A row is removed when the filter is FALSE or NULL. For a row without a match, the
joined dataset's fields are NULL: for an order without a customer, `customers.region <> 'WEST'`
removes the order and `customers.region IS DISTINCT FROM 'WEST'` keeps it.

By default the filter reads one dataset, and every metric must reach that dataset. A filter with
no field references, such as `TRUE`, applies to every metric.

### Sorting

`--order-by` sorts the final rows by output names. Without `NULLS FIRST` or `NULLS LAST`, NULLs
sort as the largest value: last in ascending order and first in descending order. Only the
requested keys decide the order, so tied rows can appear in any order.

### Pagination

`--offset` skips rows and `--limit` caps the rows returned. When either is present, the compiler
appends each projected dimension that is not already a sort key, ascending with NULLs last. Tied
rows then keep stable positions across pages. Every sort key must be orderable in the target
engine. Trino reports an error for a key such as a `MAP` column.

### Choosing a path

A dimension or filter on another dataset is reached by following relationships from the many side
to the one side. When two paths lead to the same dataset, the compiler reports `E_AMBIGUOUS_PATH`.
In the [date roles model](../src/test/resources/golden/fixtures/date-roles/model.yaml), orders
reach `date_dim` through both `orders_order_date` and `orders_ship_date`. Select a path by
listing its relationships in the order they occur:

```sh
--dimensions "date_dim.month USING (orders_ship_date) AS ship_month"
--filter "date_dim.month = 'Feb'" --filter-using orders_ship_date
```

The filter selects its path independently of the dimensions. If a dimension and the filter select
the same path, they read the same joined table. Run `dimensions` to list the valid choices.

### Matched rows only

Each step is a `LEFT JOIN` by default, so a fact row with no match forms a NULL group.
`--inner-join <relationship>` changes that step to `INNER JOIN` in every branch that uses the
relationship. Branches that do not use it are unchanged.

### Extensions

An extension that reuses Layer 3 syntax must be named with `--extension` or in `extensions`.
Without it, the query gets its Layer 3 meaning or error.

| Extension | Effect |
| --- | --- |
| `cross-dataset-filter` | The filter may read several datasets, such as `orders.amount > 100 AND customers.region = 'EAST'`. Every metric must reach each of them. Without the extension, this filter gives `E_CROSS_DATASET_FILTER`. |
| `dimension-expressions` | A dimension may be an expression over the fields of one dataset, such as `lower(customers.region) AS region_key`. The alias is required. Aggregates and window functions are rejected. Without the extension, an expression gives `E_NAME_NOT_FOUND`. |

## Models

The compiler reads models defined by the
[Ossie core specification](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/spec.md).
It keeps the declared `version`. An unsupported property or value shape gives `E_INVALID_MODEL`
with its document path, such as `$.datasets[0].foo`.

### Expressions

Each field and metric that a query uses needs exactly one expression for the target dialect in
its `dialects` list. Dialect names ignore case. None gives `E_MISSING_EXPRESSION`, and more than
one gives `E_DUPLICATE_EXPRESSION`. `ANSI_SQL` is not a fallback for other dialects.

| Where a name appears | What it refers to |
| --- | --- |
| Field expression | A column of the dataset's `source`. |
| Dataset-scoped metric | A field of the same dataset by its bare name. |
| Model-scoped metric, query dimension or filter | A field written as `dataset.field`. |
| `primary_key`, `unique_keys`, `from_columns`, `to_columns` | A field of the dataset. |

Logical names follow Ossie identifier normalization: an unquoted name folds to uppercase, so
`CUSTOMERS.REGION` and `customers.region` are the same field. A double-quoted name keeps its case.

### Sources

A table or view source is a dot-separated name such as `sales.mart.orders`. The compiler quotes
each part for the target dialect. A part can be enclosed in double quotes or backticks to include
dots or spaces, such as `sales.mart."order.items"`. An inline query source is emitted as a
derived table. The target engine must expose the names declared in the model.

### Additional aggregate functions

The compiler recognizes standard SQL aggregates and Trino built-ins such as `count_if` and
`approx_percentile`. To use another aggregate in a model-scoped metric, declare it for the
dialect in the model's `GRAVITINO` vendor entry. In an Ossie 0.2 model:

```yaml
custom_extensions:
  - vendor_name: GRAVITINO
    data: '{"aggregate_functions":{"TRINO":["geometric_mean"]}}'
```

In an Ossie 0.3 model:

```yaml
nonportable_extensions:
  - vendor_name: GRAVITINO
    data:
      aggregate_functions:
        TRINO: [geometric_mean]
```

A model with both fields gives `E_INVALID_MODEL`. When planning needs the kind of a call that the
compiler cannot classify, it reports `E_INVALID_EXPRESSION`.

### Path search limit

Each operation has a budget of relationship steps for finding paths, 10,000 by default. If the
search runs out, the compiler reports `E_PATH_SEARCH_LIMIT` with the two datasets it could not
finish checking. Retry with `--path-search-limit 50000` or
`SemanticQueryCompiler.createWithPathSearchLimit(50_000)`.

## Java API

All public types are in `com.datastrato.gravitino.semantic.compiler.api`.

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
  System.out.println(result.getValue().getSql());
} else {
  System.err.println(result.getDiagnostics().get(0).getCode());
}
```

The `SemanticQuery` constructor takes the [query fields](#query-json) in table order.
`SemanticQuery.fromJson(JsonNode)` reads the same JSON document as the CLI.

| Method | Returns |
| --- | --- |
| `OssieModel.parse(String)` | A model snapshot from YAML or JSON text. |
| `compile(model, query, dialect)` | A `CompiledQuery`. `getSql()` is the statement and `getColumns()` lists each output name, its model member and its declared type. |
| `explain(model, query, dialect)` | An `Explanation` whose `getPlan()` is the [Explain](#explain) tree. |
| `listDimensions(model, metrics, dialect)` | The fields shared by the metrics, each with its path choices. |
| `listDialects()` | A `List<String>` of the supported dialect names, uppercase and in alphabetical order. It is returned directly, not in a `Result`. |

- `OssieModel.parse`, `compile`, `explain` and `listDimensions` return a `Result` holding the value
  above. Check `isSuccess()` first. On success `getValue()` is non-null and `getDiagnostics()` is
  empty. On failure `getValue()` is null and each diagnostic has a code, a message, and a location
  and member when available.
- A `Result`'s `getMetadata()` always reports the compiler version. It reports the model's declared
  Ossie version when the version can be read from the model, and null otherwise, such as for
  malformed YAML or JSON or a model without `version`.
- A model snapshot and a compiler are immutable and can be shared across threads. Reuse a
  snapshot to share its index.
- The compiler performs no file or network I/O and does not run SQL. Calls are synchronous and
  cannot be cancelled.

## Explain

The plan is a tree of nodes. Each node has a `type`, its properties and its ordered `inputs`.
Expressions use model names, not physical columns.

| Type | Meaning |
| --- | --- |
| `OUTPUT` | Final output columns. |
| `LIMIT` | Offset and limit. With only an offset, `limit` is omitted in JSON and `getLimit()` is null. |
| `SORT` | Final sort keys, including the keys added for pagination. |
| `METRIC` | A metric and its expression, computed from component values. |
| `COMBINE` | Branches merged on the dimension keys. |
| `BRANCH` | The components that share one home dataset. |
| `AGGREGATE` | The component aggregates of a branch and its grouping. |
| `ROW_DEDUPLICATION` | Each original fact row counts once per dimension tuple. The fact rows are numbered with `ROW_NUMBER()`. |
| `FILTER` | The row filter. |
| `DIMENSION_LOOKUP` | Distinct join keys and grouping fields read on the dimension side, so each fact row matches each tuple once. |
| `JOIN` | One relationship step and its join type. |
| `DATASET` | The home dataset of a branch. |

## Error codes

When a query has several problems, the compiler reports the first one in the order of
[Layer 3 §8](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#8-errors).
The compiler's own checks on member expressions run after the Layer 3 request checks and before
the metric definition checks.

| Code | Condition |
| --- | --- |
| `E_INVALID_INPUT` | The model text cannot be parsed, or the CLI arguments or files are invalid. |
| `E_INVALID_MODEL` | The model has an unsupported property, a duplicate name or an unknown reference, or a selected expression breaks the name resolution rules. |
| `E_UNSUPPORTED_DIALECT` | The dialect is not supported. |
| `E_INVALID_QUERY` | The query is malformed, such as an unknown field, a negative limit, an unknown relationship, an unknown extension, or a `USING` list that does not select exactly one path. |
| `E_EMPTY_AGGREGATION_QUERY` | The query has no dimensions and no metrics. |
| `E_NAME_NOT_FOUND` | A dimension, metric or field reference is unknown. |
| `E_METRIC_IN_DIMENSIONS` | A dimension names a metric. |
| `E_FIELD_IN_METRICS` | A metric entry names a field. |
| `E_AGGREGATE_IN_WHERE` | The filter contains an aggregate or a metric. |
| `E_WINDOW_IN_WHERE` | The filter contains a window function. |
| `E_CROSS_DATASET_FILTER` | The filter reads several datasets without `cross-dataset-filter`. |
| `E_NAME_COLLISION` | Two output columns have the same name. |
| `E_MISSING_EXPRESSION` | A member used by the query has no expression for the dialect. |
| `E_DUPLICATE_EXPRESSION` | A member used by the query has several expressions for the dialect. |
| `E_INVALID_EXPRESSION` | An expression cannot be parsed, or planning needs the kind of an unrecognized function. |
| `E_UNAGGREGATED_FINER_GRAIN_REFERENCE` | A model-scoped metric uses a field outside every aggregate. |
| `E_AMBIGUOUS_MEASURE_GRAIN` | An aggregate in a model-scoped metric reads no dataset or several datasets. |
| `E_DEFERRED_WINDOWED_METRIC` | A model-scoped metric uses a window function. |
| `E_UNSUPPORTED_WINDOW` | A dataset-scoped metric uses a window function. |
| `E_NO_PATH` | No metric reaches a dimension. The message says whether reaching it needs a step from a one side to a many side, which could double count, or no relationships connect the datasets. |
| `E_PARTIAL_DIMENSION_REACHABILITY` | Only some metrics reach a dimension. |
| `E_UNSUPPORTED_FILTER_PATH` | A metric, or the anchor of a dimension-only query, cannot reach the filter. |
| `E_AMBIGUOUS_PATH` | Several paths, or several anchors, are possible and none is selected. |
| `E_NO_ANCHOR` | In a query without metrics, no dimension dataset reaches all the others. |
| `E_PATH_SEARCH_LIMIT` | The path search ran out of budget. |
| `E_SQL_GENERATION` | A valid plan cannot be written in the dialect. |
