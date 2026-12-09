<!--
  Copyright 2026 Datastrato Inc.
-->

# Design: Semantic Query Compiler

## Background

A Semantic Model defines business metrics once, but a metric's number still depends on how a query joins, filters and groups the underlying data. When each application or agent writes that SQL itself, the same metric can return different numbers. One caller might join through order date and another through ship date. A join to a one-to-many table can count an order once per matching row. Deriving SQL from the model gives callers the same join and aggregation rules for the same query.

[Apache Ossie](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/spec_layers.md) defines this contract in layers:

| Layer | Defines |
| --- | --- |
| 1. Model | Datasets, fields, relationships and metrics, with expressions in the OSSIE_SQL_2026 language |
| 2. Relational query | SQL over the model, with `AGG()` evaluating each metric without double counting |
| 3. Wide-table query | A request of dimensions, metrics and one filter; the engine chooses the joins |
| 4. Ontology | Business concepts mapped to models |

Phase 1 uses Ossie `8437d59` (`0.2.0.dev0`) as its Layer 3 baseline for requests, joins, aggregation, and error codes. The compiler implements these rules and produces SQL for the target engine. Features beyond Layer 3, such as sorting and pagination, are labeled extensions that apply only when a request asks for them, as [Layer 3 §9](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#9-conformance) allows.

Ossie `3719487` (`0.3.0.dev0`) is the reference for the model and expression differences described below, including `nonportable_extensions` and portable `AGG(dataset.metric)`. The imported Layer 3 conformance cases come from this same revision. [Model Binding](#model-binding) · [Upstream cases](https://github.com/apache/ossie/tree/3719487ff2744b207d0cc9bed66f5406f410dc3d/compliance/wide_table/cases)

## Goals

1. **Layer 3 semantics.** For every query form in [Ossie Layer 3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md), generate SQL with the specified result or report the first applicable [Layer 3 error](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#8-errors). Report a distinct [compiler diagnostic](#errors) if path search exhausts its budget before the planner can decide.
2. **Model-derived joins**: Derive join paths and join types from the model's relationships and any explicit choices in the query, so callers can request metrics without writing joins.
3. **No double counting.** Each aggregate in core Layer 3 counts a row of its home dataset at most once per group, even when the data violates a relationship's declared cardinality ([§4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md?plain=1#L208), [§6 S2](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md?plain=1#L339)).
4. **Explicit extensions**: Offer features beyond Layer 3 only when a request asks for them, and reject an unsupported property instead of ignoring it.
5. **Complete SQL**: Return one SQL statement for the target engine with query values rendered as literals, or diagnostics without SQL.
6. **Pluggable engines**: Generate SQL through a dialect interface, so supporting another engine adds a dialect without changing query planning.
7. **Explainable plans**: Describe the logical plan in model names, including the chosen paths and how branch results combine.
8. **Embeddable.** Provide a standalone Java library that applications and the CLI can call directly.

## Non-Goals

1. **Layer 2 queries**: SQL over the model, HAVING, one-to-many paths and self-relationships need Layer 2, which is left to a later release.
2. **Natural language and model authoring**: Interpreting questions and writing business definitions belong to the caller and the model author.
3. **Execution and caching**: The caller runs the SQL on its engine; the compiler reads no data and caches no results.
4. **Parameterized SQL**: All values are known at compile time, so the compiler does not produce templates for execution-time binding.
5. **Cross-model and multi-engine queries**: One request addresses one model and targets one engine.

## Usage Scenario

An application needs **revenue by customer region**, and then **revenue and returns side by side**. Both examples use the model below, the data of [Layer 3 Appendix B.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#b1-shared-dimensions), and the standalone `semantic-query-compiler` CLI with Trino.

The model declares `customers`, `orders` and `returns`, with a relationship from each fact dataset to `customers`. Each fact dataset declares its own revenue metric. The `orders.customer_id` field reads the source column `o_custkey`.

**`sales-model.yaml` — Semantic Model**

```yaml
version: 0.2.0.dev0
name: sales_model
datasets:
  - name: customers
    source: sales.mart.customers
    primary_key: [customer_id]
    fields:
      - name: customer_id
        expression:
          dialects:
            - dialect: TRINO
              expression: customer_id
      - name: region
        datatype: String
        expression:
          dialects:
            - dialect: TRINO
              expression: region
  - name: orders
    source: sales.mart.orders
    primary_key: [order_id]
    fields:
      - name: order_id
        expression:
          dialects:
            - dialect: TRINO
              expression: order_id
      - name: customer_id
        expression:
          dialects:
            - dialect: TRINO
              expression: o_custkey
      - name: amount
        expression:
          dialects:
            - dialect: TRINO
              expression: amount
    metrics:
      - name: total_revenue
        expression:
          dialects:
            - dialect: TRINO
              expression: SUM(amount)
  - name: returns
    source: sales.mart.returns
    primary_key: [return_id]
    fields:
      - name: return_id
        expression:
          dialects:
            - dialect: TRINO
              expression: return_id
      - name: customer_id
        expression:
          dialects:
            - dialect: TRINO
              expression: customer_id
      - name: amount
        expression:
          dialects:
            - dialect: TRINO
              expression: amount
    metrics:
      - name: total_returns
        expression:
          dialects:
            - dialect: TRINO
              expression: SUM(amount)
relationships:
  - name: orders_to_customers
    from: orders
    to: customers
    from_columns: [customer_id]
    to_columns: [customer_id]
  - name: returns_to_customers
    from: returns
    to: customers
    from_columns: [customer_id]
    to_columns: [customer_id]
```

**1. One metric: revenue of orders of at least 100, by region**

```shell
semantic-query-compiler compile \
  --model sales-model.yaml \
  --dialect trino \
  --dimensions customers.region \
  --metrics orders.total_revenue \
  --filter "orders.amount >= 100"
```

Corresponding SQL output:

```sql
SELECT "r"."region", SUM("orders"."amount") AS "total_revenue"
FROM "sales"."mart"."orders" AS "orders"
LEFT JOIN (
  SELECT DISTINCT "customer_id", "region" FROM "sales"."mart"."customers"
) AS "r" ON "orders"."o_custkey" = "r"."customer_id"
WHERE "orders"."amount" >= 100
GROUP BY "r"."region";
```

| region | total_revenue |
| --- | ---: |
| EAST | 300 |
| WEST | 300 |

The compiler follows the only path from `orders` to `customers` using the source column `o_custkey` behind the field `customer_id`. The subquery `r` supplies each distinct customer and region pair once. An order counts once in each region it matches, even if two customer rows supply that region. The `LEFT JOIN` keeps unmatched orders in the NULL group, and the filter excludes the order of 50 before aggregation. See [Counting Each Row Once](#counting-each-row-once).

**2. Two fact datasets: revenue and returns by region**

```shell
semantic-query-compiler compile \
  --model sales-model.yaml \
  --dialect trino \
  --dimensions customers.region \
  --metrics orders.total_revenue \
  --metrics returns.total_returns
```

Corresponding SQL output:

```sql
WITH "b_orders" AS (
  SELECT "r"."region", SUM("orders"."amount") AS "total_revenue"
  FROM "sales"."mart"."orders" AS "orders"
  LEFT JOIN (
    SELECT DISTINCT "customer_id", "region" FROM "sales"."mart"."customers"
  ) AS "r" ON "orders"."o_custkey" = "r"."customer_id"
  GROUP BY "r"."region"
),
"b_returns" AS (
  SELECT "r"."region", SUM("returns"."amount") AS "total_returns"
  FROM "sales"."mart"."returns" AS "returns"
  LEFT JOIN (
    SELECT DISTINCT "customer_id", "region" FROM "sales"."mart"."customers"
  ) AS "r" ON "returns"."customer_id" = "r"."customer_id"
  GROUP BY "r"."region"
),
"branch_rows" ("region", "total_revenue", "total_returns") AS (
  SELECT "region", "total_revenue", NULL FROM "b_orders"
  UNION ALL
  SELECT "region", NULL, "total_returns" FROM "b_returns"
)
SELECT "region", ANY_VALUE("total_revenue") AS "total_revenue",
       ANY_VALUE("total_returns") AS "total_returns"
FROM "branch_rows"
GROUP BY "region";
```

| region | total_revenue | total_returns |
| --- | ---: | ---: |
| EAST | 350 | 25 |
| WEST | 300 | NULL |
| NORTH | NULL | 10 |

Each metric is aggregated in its own branch from its own dataset, and the branches combine on region. WEST appears only in orders and NORTH only in returns. Joining all three tables before summing would instead count return R1 once for each of customer C1's two orders, giving EAST returns of 50. Starting from `orders` would drop NORTH.

Callers can inspect the generated SQL or submit it to their engine under the [execution permissions](#execution-permissions) of their chosen session. The caller handles the results.

## Query Contract

A query names dimensions, metrics, and an optional filter, as defined in [Layer 3 §3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#3-the-query). The caller never names a join. This section covers what a caller sends and what it gets back.

### Inputs and Outputs

Each compilation takes:

- **Semantic Model:** an [Ossie](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/spec.md) model.
- **Query:** the parts below, plus any [extensions](#extensions) the caller asks for.
- **Dialect:** the SQL dialect of the target engine. It also decides which model expressions are used and how query expressions are parsed.

On success, the compiler returns a `CompiledQuery` containing one SQL statement and a description of its [output columns](#results). The statement contains literal query values and no session statements. On failure, diagnostics identify the error code and the related query parts, members, datasets, and relationships.

Structured results also identify the [compiler build and model's Ossie version](#public-interfaces). Successful compilations of the same model and query with the same dialect and compiler build produce identical SQL at any sufficient [path-search limit](#path-search).

### Execution Permissions

For a filter or a [Phase 2 dimension expression](#dimension-expressions) supplied by a user or agent, the compiler checks expression syntax, model references, and the [function kinds required for planning](#function-binding). For example, `LOWER(customers.region) = 'east'` is a valid filter. Using `SUM(orders.amount) > 0` as a filter gives `E_AGGREGATE_IN_WHERE`.

The calling application decides whether to submit the SQL and chooses the execution identity. If it restricts which functions a user or agent may submit, it enforces that allowlist before execution. Function classification in the compiler serves query planning only. The engine enforces its configured data and function permissions and resource limits. For the region filter, it checks whether the execution identity can read the underlying customer data. [Trino access control](https://github.com/trinodb/trino/blob/478/docs/src/main/sphinx/security/file-system-access-control.md) · [Trino resource groups](https://github.com/trinodb/trino/blob/478/docs/src/main/sphinx/admin/resource-groups.md)

### Query Parts

| Argument | Value | Usage | Example |
| --- | --- | --- | --- |
| `--model` | Semantic Model file | Required | `sales-model.yaml` |
| `--dialect` | Target SQL dialect | Required | `trino` |
| `--dimensions` | Field `dataset.field`; optional `AS alias` | Repeatable | `customers.region` |
| `--metrics` | `dataset.metric` for a dataset-scoped metric, or the name of a model-scoped metric; optional `AS alias` | Repeatable | `orders.total_revenue` |
| `--filter` | Boolean expression over the fields of one dataset | Optional | `"orders.amount >= 100"` |

- A query needs at least one dimension or metric.
- In Phase 1, a dimension names a declared field. A computed dimension gives `E_NAME_NOT_FOUND` by default. A metric entry must name a declared metric.
- The filter runs on each row before aggregation ([Layer 3 §3.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#34-filter)). It therefore refers to fields, not output names, and cannot contain aggregates, metric references, or window functions; a condition on a metric's value would need `HAVING`, which this version does not offer. It reads one dataset, so the compiler can check that every metric reaches it; a [filter over several datasets](#filter-over-several-datasets) is an extension. A filter with no field references, such as `TRUE`, applies to every metric.
- Query expressions use the target dialect. [Function binding](#function-binding) identifies the calls that affect planning. The engine checks function availability and argument types when it runs the SQL.

The compiler versions the query JSON format with each release. Applications use the fields and spellings supported by the compiler version they embed. They pass the same query object to `SemanticQuery.fromJson` that the CLI reads with `--query-file`. The model and dialect are separate CLI arguments.

The core fields follow the [Layer 3 JSON binding](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#37-illustrative-json-binding). Multiword keys added by this compiler use `snake_case`, following the naming of [Ossie model properties](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/ossie-schema.json#L286-L300). Unknown fields and `null` values give `E_INVALID_QUERY`.

| Query field | Type | Defined by | Description |
| --- | --- | --- | --- |
| `dimensions` | array | Layer 3 | Each entry is a field reference string or an object with `field` and an optional `alias`. The compiler adds an optional `using` array of relationship names. |
| `metrics` | array | Layer 3 | Each entry is a metric reference string or an object with `metric` and an optional `alias`. |
| `filter` | string | Layer 3 | Boolean expression. |
| `filter_using` | array | Compiler extension | Ordered relationship names that select the filter's path independently of the dimensions. |
| `inner_join` | array | Compiler extension | Relationships to join with `INNER JOIN`. |
| `order_by` | array | Compiler extension | Objects with `output`, optional `direction` (`ASC` or `DESC`), and optional `nulls` (`FIRST` or `LAST`). |
| `limit`, `offset` | integer | Compiler extension | Nonnegative row count or number of rows to skip. Either activates the [pagination order](#pagination). |
| `extensions` | array | Compiler extension | Names of requested behaviors, such as `cross-dataset-filter`. |

The JSON file for the first [usage example](#usage-scenario) contains the following query.

```json
{
  "dimensions": ["customers.region"],
  "metrics": ["orders.total_revenue"],
  "filter": "orders.amount >= 100"
}
```

### Results

- **Columns:** dimensions in request order, then metrics in request order.
- **Names:** a column is named by its alias, or by the last part of its reference: `customers.region` becomes `region`. Two columns with the same name give `E_NAME_COLLISION`; for example, `orders.total_amount` and `returns.total_amount` need an alias for at least one of them.
- **Rows:** the generated SQL returns one row per distinct combination of dimension values, and NULL counts as one value. For example, an order and a return that both have no customer fall in a single NULL-region row with both values. SQL that matched branches with `=` would lose both values, because `NULL = NULL` is not true. A query with only metrics produces one row before pagination, even when the filter matches nothing. [Sorting](#sorting) or [pagination](#pagination) defines the order of the output rows.

`CompiledQuery.getColumns()` describes these outputs in projection order. Each entry has the final output `name`. For a directly selected field or metric, `member` is its model reference before aliasing and `declaredType` is its Ossie `datatype` when declared. A [Phase 2 dimension expression](#dimension-expressions) has only `name`. Trino reports the actual SQL types in its [execution response](https://trino.io/docs/current/develop/client-protocol.html#important-queryresults-attributes).

**Design choice: report a collision, do not invent names.** The compiler reports a name collision instead of inventing a name such as `orders__total_amount`. Invented names change when the caller adds or removes a column, which breaks code that reads the result by name. An alias is stable, and [Layer 3 §3.3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#33-aliases-and-output-names) requires the error.

### Errors

The compiler uses the error codes of [Layer 3 §8](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#8-errors). When a query has several problems, it reports the first one in that list. The list checks the request first (codes 1–9), then the metric definitions (10–12), then paths (13–17). For example, a query whose model-scoped metric uses a field outside any aggregate, and whose dimension cannot be reached, reports `E_UNAGGREGATED_FINER_GRAIN_REFERENCE`, not `E_NO_PATH`.

Model loading checks document syntax and structure before returning a snapshot. The query checks below apply to operations on a successfully loaded model. A model expression that violates name resolution can still give `E_INVALID_MODEL` when a query selects it.

| Code | Condition | Checked |
| --- | --- | --- |
| `E_INVALID_INPUT` | The supplied model text cannot be parsed as YAML or JSON. | During model loading |
| `E_INVALID_MODEL` | The document contains an unsupported standard property or value shape, a declaration duplicates a name under the [model-loading rules](#name-resolution), or a key or relationship refers to an unknown field or dataset. | During model loading |
| `E_UNSUPPORTED_DIALECT` | The compiler has no support for the requested dialect. | First check in Compile, Explain, and dimension discovery |
| `E_INVALID_MODEL` | The selected expression of a member used by the query violates the [name resolution rules](#name-resolution), such as a model-scoped metric using an unqualified field. | Binding priority 1 (highest) |
| `E_MISSING_EXPRESSION` | A model member used by the query has no expression for the dialect. | Binding priority 2 |
| `E_DUPLICATE_EXPRESSION` | A model member used by the query has more than one expression for the dialect. | Binding priority 3 |
| `E_INVALID_EXPRESSION` | A model or query expression cannot be parsed, or planning requires the kind of a function call that the compiler cannot classify. | Binding priority 4 |
| `E_PATH_SEARCH_LIMIT` | The compiler could not finish checking relationship paths within the [search limit](#path-search). The diagnostic names the home and target datasets and suggests retrying with a higher limit. | During path resolution, including discovery |
| `E_UNSUPPORTED_WINDOW` | A dataset-scoped metric uses a window function without the [Phase 2 window extension](#window-metrics), or an enabled window uses an unsupported frame or input. | After Layer 3 code 17 |
| `E_SQL_GENERATION` | A valid plan cannot be written in the dialect. | Compile only, last |

When binding the requested dimensions, metrics, and filter, Compile and Explain apply the four binding priorities above after Layer 3 checks 1–9 and before checks 10–12. If independent query entries fail with the same code, consider the dimensions in array order, then the metrics in array order, then the filter. Report the first affected entry and name the model member if its expression failed. A key used only in a join is bound once its relationship path has been selected.

### Extensions

Extensions answer queries that Layer 3 rejects or does not define. [Layer 3 §9](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#9-conformance) allows this only when the query asks for it explicitly. There are two kinds:

- **New arguments** exist only in this compiler, so using one is already an explicit request.
- **New behaviors** reuse Layer 3 syntax, such as a filter over two datasets. The query must also name them with `--extension`; otherwise the compiler raises the Layer 3 error.

Phase 1 adds arguments for sorting, pagination, path selection, and matched rows. A filter that references several datasets requires `--extension cross-dataset-filter`. The three [Phase 2 analytical extensions](#phase-2-analytical-extensions) also require explicit opt-in.

#### Sorting

*Why:* Layer 3 leaves row order undefined ([§3.6](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#36-result)) and defers sorting to extensions ([§3.3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#33-aliases-and-output-names), [Appendix A.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#a1-layer-3-options)).

Orders the final rows by output names: `--order-by "total_revenue DESC"`, repeatable.

- NULLs sort as the largest value, so ascending keys put them last and descending keys put them first, unless the key specifies `NULLS FIRST` or `NULLS LAST`. The [SQL generator](#sql-generation) can add a sort key when the dialect lacks explicit NULL placement.
- With `--order-by` alone, only the requested output keys determine row order. If EAST and WEST both have revenue 300, either may come first under `--order-by "revenue DESC"`. Adding `--order-by "region ASC"` puts EAST first.

Every key in the final `ORDER BY` must be orderable in the target engine. This includes dimensions added for [pagination](#pagination). The optional Ossie `datatype` describes a member's logical type. A field declared `Opaque` can read a Trino `ARRAY(VARCHAR)`, which is orderable, or a `MAP(VARCHAR, VARCHAR)`, which is not. With `Opaque` or an omitted `datatype`, the compiler emits the required sort keys. The target engine checks their physical types during SQL analysis. [Ossie data types](https://github.com/apache/ossie/blob/3719487ff2744b207d0cc9bed66f5406f410dc3d/core-spec/spec.md#data-types)

With neither sorting nor pagination, row order is undefined.

#### Pagination

*Why:* Layer 3 defers limits to extensions ([§3.3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#33-aliases-and-output-names), [Appendix A.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#a1-layer-3-options)).

`--offset` skips rows and `--limit` caps how many of the remaining rows to return. Both take nonnegative integers and either can appear on its own. When either is present, the compiler keeps the explicit sort keys first and appends each remaining projected dimension in request order, ascending with NULLs last. The complete dimension tuple identifies one result row, giving tied rows stable positions across pages for unchanged input. With no explicit sort keys, all projected dimensions become sort keys. Each must satisfy the [sort key type requirement](#sorting).

For example, on the regions EAST, NORTH, and WEST, `--limit 1 --offset 1` returns NORTH. A metrics-only query has one row before pagination, so it needs no sort key. An offset of one skips that row.

#### Choosing a Path

*Why:* Layer 3 requires `E_AMBIGUOUS_PATH` when two paths reach the same dataset, even if one is shorter, and offers no way to pick one ([§4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#4-paths)).

`--dimensions "date_dim.month USING (orders_ship_date) AS ship_month"` groups orders by shipment month. The listed relationships must occur in order along the chosen path. With metrics, the dimension's list applies to every component home that needs a join to the target. A home at the target reads the field directly. In a [dimension-only query](#dimension-only-queries), first determine the unique anchor by reachability, then apply each joined dimension's own list to its path from that anchor. For each required join path, a supplied list must select exactly one route or the compiler reports `E_INVALID_QUERY`.

The filter selects its route independently with `--filter-using` (`filter_using` in JSON). If a dimension and the filter select the same route, they read the same joined table instance. An ambiguous route without a selector gives `E_AMBIGUOUS_PATH`, including when a dimension has already selected a route to the filter's dataset.

The compiler assigns table aliases deterministically within each branch and reuses the alias for each reference to the same path prefix. For example, suppose `date_dim.month` reads the source column `month_label`. The first uses of the order-date and ship-date paths could allocate `j1` and `j2` respectively. The caller chooses the relationships and the output column names.

| Query part | Selected relationship | SQL using those table aliases |
| --- | --- | --- |
| `date_dim.month AS order_month` | `orders_order_date` | `j1.month_label AS order_month` |
| `date_dim.month AS ship_month` | `orders_ship_date` | `j2.month_label AS ship_month` |
| Filter `date_dim.month = 'Feb'` | `filter_using = ["orders_ship_date"]` | `WHERE j2.month_label = 'Feb'` |

Changing only `filter_using` to `["orders_order_date"]` binds the filter to `j1.month_label`. Renaming either output column leaves that binding unchanged.

#### Matched Rows Only

*Why:* the lowering always uses `LEFT JOIN` so that unmatched home rows form a NULL group ([§4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#4-paths), [§5.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#54-branches)); callers who want matched rows only need an opt-in.

Drops rows that have no match on a named relationship. That step becomes `INNER JOIN` in every branch that traverses it: with `--inner-join orders_to_customers`, orders without a customer are left out instead of forming a NULL row, while a returns branch is unchanged. Repeatable; `USING (<relationship>, ...)` picks which path to take, and `--inner-join` changes the join type on the chosen path. Without it: unmatched rows are kept.

#### Filter over Several Datasets

*Why:* Layer 3 requires all filter fields to come from one dataset and raises `E_CROSS_DATASET_FILTER` otherwise ([§3.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#34-filter)).

With `--extension cross-dataset-filter`, a Phase 1 query can filter on fields from more than one dataset. For example, `orders.amount > 100 AND customers.region = 'EAST'` selects orders over 100 from customers in the EAST region. Every metric must reach every dataset the filter reads, and the filter is evaluated on each joined row before aggregation.

[Extension Semantics](#extension-semantics) describes how these Phase 1 options change the plan.

**Design choice: new behaviors require `--extension`.** A new behavior needs `--extension` because its syntax looks like an ordinary Layer 3 query. Without the flag, the same query could return a number here and an error on another Layer 3 engine, and the caller would not know that it relied on an extension.

### Compatibility

A query without extensions always has its Layer 3 meaning. A later release adds options only as new optional arguments. Existing queries keep their meaning, and an unknown argument gives `E_INVALID_QUERY` instead of being ignored. For example, letting each metric choose its own date path would be a new option on `--metrics`; queries without it would not change.

Starting with the first non-prerelease version (including `0.x`), changes to the [query JSON](#query-parts) shared by `SemanticQuery.fromJson` and `--query-file` must be additive within each compiler major version. New fields must be optional, and existing fields keep their names, defaults, and meaning so that previously valid queries remain valid after an upgrade. Older releases return `E_INVALID_QUERY` for fields they do not recognize.

## Query Semantics

The compiler returns the rows that [Layer 3 §5](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#5-lowering) defines. This section explains those rules starting from the simplest query. The SQL is the shape the compiler generates; the rows it returns are what Layer 3 requires.

This section uses Layer 3's own terms ([§4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#4-paths), [§5.2](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#52-metric-components), [§5.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#54-branches), [§5.6](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#56-dimension-only-queries)):

| Term | Meaning | Example |
| --- | --- | --- |
| Home dataset | The dataset an aggregate reads its rows from | `orders` for `orders.total_revenue` |
| Path | A chain of relationships, each followed from its many side to its one side | `orders` → `customers` |
| Component | A metric's aggregate part, evaluated at its home dataset | `SUM(orders.amount)` inside `SUM(orders.amount)/COUNT(DISTINCT customers.customer_id)` |
| Branch | A subquery that aggregates components from one home dataset over the same input rows per group | `b_orders` in the [usage scenario](#usage-scenario) |
| Anchor | The dataset that supplies the rows of a query without metrics | `customers` for `customers.region` alone |

A metric decomposes into components. In core Layer 3, components with the same home dataset form one branch. A [Phase 2 cross-dataset aggregate](#aggregates-over-several-datasets) can require separate branches on the same home.

### One Dataset

When the metrics, dimensions, and filter all use one dataset, the query is a plain aggregation:

```sql
SELECT <dimensions>, <aggregates>
FROM <home dataset>
WHERE <filter>
GROUP BY <dimensions>
```

A dataset-scoped metric is one component, even when its expression combines aggregates, such as `SUM(amount) / NULLIF(COUNT(*), 0)`. `COUNT(*)` in a dataset-scoped metric counts the rows of that dataset.

### Following Relationships

A dimension or filter on another dataset is reached through a path ([Layer 3 §4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#4-paths)):

- **Direction:** each step goes from a relationship's `from` dataset (the many side) to its `to` dataset (the one side). A path never visits a dataset twice, and self-relationships are not used.
- **One path:** if several paths lead from a home to the same dataset, the compiler reports `E_AMBIGUOUS_PATH` with two example paths, even when one is shorter. The caller can inspect the choices through [discovery](#dimension-discovery) and [select a path](#choosing-a-path) with `USING (<relationship>, ...)`.
- **No reverse steps:** a dataset may require a step from a one side to a many side. In that case the compiler gives `E_NO_PATH`, and the message says that the query needs Layer 2.
- **Joins.** Each step defaults to a `LEFT JOIN`. A home row with no match stays in a NULL group. Within a branch, the ordered sequence of relationships from its home or anchor to a table identifies that join. Identical path prefixes share one join and one SQL table alias. For example, `orders → customers` and `orders → customers → regions` share the customer join. After paths diverge, each uses its own table instance, even if both later traverse the same relationship. Join conditions, dimensions, and filters refer to the table aliases for their selected prefixes.
- **Join conditions:** each relationship pairs its `from_columns` with its `to_columns` by position, and all pairs must match. These are field names; the compiler replaces each field with its expression, as in the `o_custkey` join of the [usage scenario](#usage-scenario).

`--inner-join <relationship>` changes that step to `INNER JOIN` in every branch that uses the relationship. Rows without a match drop out of those branches; branches that do not use it are unchanged. For example, take an order of 100 matching an EAST customer and an order of 50 with no customer. Revenue by region is EAST 100 and NULL 50; with `--inner-join orders_to_customers` it is EAST 100. If the query also has `returns.total_returns`, unmatched returns still form a NULL row.

**Design choice 1: only many-to-one steps.** A step from one side to many side repeats each home row once per match. Counting an order of 100 once for each of its two tags gives 200, which is a different question from total revenue. Layer 2 can express it; this compiler rejects it rather than guess.

**Design choice 2: no `RIGHT` or `FULL` joins.** The rows of a result come from the datasets of its metrics. A caller might want rows the metrics did not produce, such as every customer including those without orders. A `RIGHT JOIN` would let a dimension dataset add such rows, but the model can already express this: add a metric on `customers`, such as `customers.customer_count`, and its branch brings every customer into the result with NULL revenue. A query with only `customers.region` lists every region.

**Design choice 3: no extra join conditions in the query.** A condition added to `ON` changes which rows match but not which rows are kept. It would also apply only to callers who remember to send it. Put such a condition in the model. For "keep all orders, but take the region only from active customers", add a field on `customers` such as `active_region` with the expression `CASE WHEN status = 'ACTIVE' THEN region END`, or define a dataset over the active customers.

**Design choice 4: `INNER` applies to a relationship, not to a branch.** The caller names a relationship, so the choice means the same thing in every branch that uses it. The alternative, making every join `INNER`, would drop unmatched rows even in branches that never use the named relationship.

#### Path Search

For reachability, visit each reachable dataset once per home. For path selection, traverse forward relationships in model order and keep each path free of repeated datasets. With `USING`, count only paths containing the named relationships in order. A second matching path proves ambiguity. A search reporting zero or one match must establish that there are no further matches.

Each Compile, Explain, or discovery call starts with a fresh, finite search budget shared across its homes and targets. Charge each relationship examined during reachability, path enumeration, and the incremental generation and checking of `USING` choices, including steps that are discarded. For example, a two-join query can require additional steps to check other candidate relationships.

If the next step would exceed the limit, the compiler discards the partial result and returns `E_PATH_SEARCH_LIMIT`. Its message names the two datasets whose relationship paths the compiler could not finish checking. The caller can retry the same request with a higher limit. When a completed check establishes that no metric home can reach a requested dimension, the [reachability rules](#metrics-from-several-datasets) give `E_NO_PATH`.

The Phase 1 default is 10,000 steps per operation for both Java and the CLI. Each release documents its default and verifies it with the [acceptance fixtures](#acceptance-tests). A caller may supply a nonnegative integer limit for a [Java compiler instance](#public-interfaces) or a single [CLI invocation](#cli).

A simple path through a model with N datasets has at most N − 1 steps. Phase 1 aggregation produces one branch per distinct component home. The search budget counts only relationship steps. Hosts decide how long to wait for a result and how much generated SQL to accept.

### Counting Each Row Once

A model declares that each order matches at most one customer, but the data may not follow that rule. If the `customers` table has two rows for C1, both in EAST, a plain `LEFT JOIN` followed by `SUM` counts orders O1 and O2 twice. Layer 3 requires that each home row counts once in each group it matches after the filter, whether or not the data follows the declared cardinality ([§4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md?plain=1#L208), [§6 S2](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md?plain=1#L339)).

Phase 1 can build a **dimension-side lookup** for each first-hop relationship. The first hop must compare corresponding home and dimension key columns with `=`, and every subsequent hop in the lookup must be a `LEFT JOIN`. Follow the selected paths below each first hop and keep distinct tuples of its dimension key and all grouping fields from those paths. Keeping the fields together preserves the combinations that occur in the data. Join each lookup to the home rows using the original first-hop join type and key comparisons. Independent lookups can share one fact scan.

The [usage example](#usage-scenario) looks up distinct `(customer_id, region)` pairs. For the two-hop path `store_sales → customer → customer_address` grouped by state, join customers to addresses inside the lookup, keep distinct `(c_customer_sk, ca_state)` pairs, then left join those pairs to sales. If the address step is an `INNER JOIN`, a sale without a customer must drop out. Moving that step inside the lookup would let the outer left join keep the sale.

Apply a deterministic filter after the joins when the home row and the grouping fields retained by the lookups supply all its inputs. If the filter reads an additional field such as `customers.segment` while grouping by `customers.region`, compute its Boolean result inside the lookup when the entire predicate is deterministic and reads only that lookup. Keep distinct tuples of the join key, grouping fields and Boolean result. Carry a match marker that is true for every lookup row.

After the join, a matched row passes only when its stored result is true. For an unmatched left join, the marker is NULL. Evaluate the predicate with the lookup fields set to NULL, so `segment IS NULL` passes and `segment IS NOT NULL` fails. If a customer matched but all its rows failed the filter, the order contributes to no group.

The compiler builds a **key relation** from the home dataset when the branch has an inner join below the first hop, a first-hop condition outside simple column equalities, or grouping or filtering that the lookup cannot preserve. This includes a filter that needs an omitted dimension field together with a home field or a field from another lookup.

1. Take the distinct values of the required home fields, such as `orders.customer_id`. When a bound filter reads only home fields and is known to be deterministic, also apply it to the home rows before this `DISTINCT`.
2. Join those values along the branch's paths, apply any filter on the joined datasets, and keep the distinct combinations of join values and dimension values.
3. Join every home row to the key relation on the join values, with NULLs treated as equal. Apply a filter on the home dataset, then aggregate.

The aggregation input keeps its home filter even when the key scan also uses it. With orders of 50 and 150 for the same customer, the key survives `orders.amount >= 100`, but only the order of 150 contributes. A volatile predicate such as `rand() < 0.5`, or a predicate whose determinism is unknown after expanding the model fields, stays at its original evaluation point.

For `orders.total_revenue` by `customers.region`, use the four orders from [Layer 3 Appendix B.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#b1-shared-dimensions). In EAST, O1 and O2 for C1 contribute 100 and 200, and O3 for C2 contributes 50. In WEST, O4 for C3 contributes 300. For this example, add a second `(C1, EAST)` row to `customers`. A plain `LEFT JOIN` counts O1 and O2 twice, giving EAST `2 × (100 + 200) + 50 = 650`.

```sql
SELECT kr.region, SUM(o.amount) AS total_revenue
FROM orders o
JOIN (
    SELECT DISTINCT k.customer_id, c.region
    FROM (SELECT DISTINCT o_custkey AS customer_id FROM orders) k
    LEFT JOIN customers c ON k.customer_id = c.customer_id
) kr ON kr.customer_id IS NOT DISTINCT FROM o.o_custkey
GROUP BY kr.region
```

The key relation contains `(C1, EAST)`, `(C2, EAST)`, and `(C3, WEST)`. Each order contributes once, giving EAST `100 + 200 + 50 = 350` and WEST 300. The `orders.amount >= 100` filter in the [usage example](#usage-scenario) excludes O3, leaving 300 in both regions.

`k` takes its customer keys from `orders`. Suppose another order has amount 120 and a NULL customer key, and an EAST customer also has a NULL key. The relationship uses `=`, so the order has no matching customer. The `LEFT JOIN` keeps its key in `kr` as `(NULL, NULL)`. The outer `JOIN` uses `IS NOT DISTINCT FROM` to match the order to its own key in `kr`. The order contributes 120 to the NULL region.

Each home row meets each distinct dimension tuple once, while two orders with the same values still count twice. If a filter reads both the home dataset and a joined dataset (an [extension](#filters)), step 1 also takes the home fields that the filter reads, and step 3 joins on them too. A branch without joins needs no key relation.

**Fact row identity.** Selecting each order once by its primary key would need a key on every dataset with metrics. It would also merge two identical rows when the key does not hold. The general key relation needs no primary key and costs a second read of the required home columns. When NULL keys can survive, Trino 478 can plan the `IS NOT DISTINCT FROM` rejoin as a cross join followed by a filter. In the [two-hop sales example](#performance-tests), the inner address join eliminates rows with a NULL customer key, so sales can rejoin on `=` even though its customer key is nullable.

**Relationship cardinality.** Phase 1 preserves the per-group counts even when the data violates a declared relationship. Skipping deduplication on the strength of trusted cardinality remains [later work](#later). [Layer 3 Appendix A.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#a1-layer-3-options) places that opt-in in a future Layer 2 extension.

### Metrics from Several Datasets

A query can mix metrics from datasets that have no relationship to each other but reach the same dimension dataset, such as `orders` and `returns` both reaching `customers` ([Layer 3 §5.2–§5.5](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#52-metric-components)).

**Components.** A dataset-scoped metric is one component on its dataset. In a model-scoped metric, each aggregate call is a component whose home is the one dataset its arguments read. The compiler rejects a model-scoped metric with:

- a field outside every aggregate, such as `SUM(orders.amount) * customers.rate`. A bare field has one value per row, but a metric must mean the same thing at any grouping, so only aggregates may carry it (`E_UNAGGREGATED_FINER_GRAIN_REFERENCE`);
- an aggregate that reads no dataset, such as `COUNT(*)`, an aggregate whose `FILTER` reads another dataset, or an aggregate whose arguments read several datasets without the [Phase 2 extension](#aggregates-over-several-datasets) (`E_AMBIGUOUS_MEASURE_GRAIN`);
- a window function without the [Phase 2 extension](#window-metrics) (`E_DEFERRED_WINDOWED_METRIC`).

**Reachability.** A dimension or filter dataset must be reachable from every home dataset of every metric ([§5.3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#53-reachability)). Otherwise the compiler reports `E_NO_PATH` when no metric reaches a dimension, `E_PARTIAL_DIMENSION_REACHABILITY` when only some do, and `E_UNSUPPORTED_FILTER_PATH` when a metric cannot reach the filter. The message names the dimension or filter and a metric that cannot reach it.

**Branches.** Components on the same home can share a branch when the joins and deduplication supply the same input rows, with the same multiplicities, in each query group. In core Layer 3, each branch joins its paths, applies the filter, counts each home row once per group as described above, and returns at most one row per combination of dimension values ([§5.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#54-branches)).

**Combining branches.** With more than one branch ([§5.5](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#55-combining-branches-and-evaluating-metrics)):

1. Each grouped branch supplies its dimension values and component values from the same evaluation of its filter. The result has one row for each distinct dimension tuple supplied by any branch, treating NULLs as equal.
2. For each tuple, use the component values from the branch row, including NULL. If a branch supplied no row for that tuple, use each of its components' values on empty input.
3. Without dimensions, each branch has one row and the branches are combined with `CROSS JOIN`, so metrics from unconnected datasets can appear together.
4. Each model-scoped metric is then computed from its component values.

Trino inlines a `WITH` query at each reference. With a filter such as `rand() < 0.5`, reading a branch to collect its keys and reading it again for its values can keep a group key and then drop its only row. The Trino SQL in the [usage scenario](#usage-scenario) reads each grouped branch once, combines the rows with `UNION ALL`, and groups them by the dimension tuple. Each branch supplies at most one row per tuple and fills the other branches' columns with NULL. This lets `ANY_VALUE` select each component's sole non-NULL value, or return NULL when all inputs are NULL. [Trino `WITH` semantics](https://github.com/trinodb/trino/blob/478/docs/src/main/sphinx/sql/select.md#with-clause)

A branch marker distinguishes a missing row from a present row with a NULL component. The engine can compute the branch's empty-input values in one aggregate over its bound input with `WHERE FALSE` and no `GROUP BY`. Evaluate a dataset-scoped metric's entire expression on that input. In the usage scenario the NULL placeholders already supply the empty-input values for both sums. If `b_returns` also projects `COUNT(*) AS return_count`, the marker selects the count for that region when present and the empty count otherwise.

```sql
WITH branch_rows (region, total_revenue, total_returns, return_count, from_returns) AS (
    SELECT region, total_revenue, NULL, NULL, FALSE FROM b_orders
    UNION ALL
    SELECT region, NULL, total_returns, return_count, TRUE FROM b_returns
),
empty_returns AS (
    SELECT COUNT(*) AS return_count
    FROM "sales"."mart"."returns"
    WHERE FALSE
)
SELECT b.region, ANY_VALUE(b.total_revenue) AS total_revenue,
       ANY_VALUE(b.total_returns) AS total_returns,
       CASE WHEN BOOL_OR(b.from_returns) THEN ANY_VALUE(b.return_count)
            ELSE ANY_VALUE(e.return_count) END AS return_count
FROM branch_rows b
CROSS JOIN empty_returns e
GROUP BY b.region
```

For `revenue_per_customer`, the Trino dialect entry uses `CAST(SUM(orders.amount) AS DOUBLE) / COUNT(DISTINCT customers.customer_id)`, the formula from [Ossie case a08](https://github.com/apache/ossie/blob/3719487ff2744b207d0cc9bed66f5406f410dc3d/compliance/wide_table/retail/retail_model.ossie.yaml#L160-L164). On the [Appendix B.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#b1-shared-dimensions) data, the `orders` branch sums 650 and the `customers` branch counts all four customers, including C4, who has no orders. Casting the integer sum to `DOUBLE` before division yields 162.5.

**Design choice: separate branches instead of one join.** Joining every dataset first and aggregating once gives wrong numbers in two ways: a row of one dataset repeats for each match in another (return R1 counted for both of C1's orders), and rows with no match in the first dataset disappear (C4, or the NORTH return). Aggregating each branch before combining its results preserves each home row's contribution.

### Dimension-only Queries

A query without metrics takes its rows from the anchor, the dimension dataset from which every other dimension dataset is reachable ([§5.6](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#56-dimension-only-queries)). No anchor gives `E_NO_ANCHOR`, and more than one gives `E_AMBIGUOUS_PATH`. The filter dataset must be reachable from the anchor (`E_UNSUPPORTED_FILTER_PATH`). For each dimension outside the anchor, the compiler joins along its [selected path](#choosing-a-path). It returns the distinct dimension values. A query with only `customers.region` returns EAST, WEST, and NORTH, including regions without orders.

### Filters

Every branch applies the filter to its joined rows before aggregating them ([Layer 3 §3.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#34-filter)). A row is removed when the filter is FALSE or NULL. For a row without a match, the joined dataset's fields are NULL. For an order without a customer, `customers.region <> 'WEST'` removes the order; `customers.region IS DISTINCT FROM 'WEST'` keeps it.

The filter dataset must be reachable from every metric. A filter on `orders` with a metric on `returns` gives `E_UNSUPPORTED_FILTER_PATH`, because `returns` cannot reach `orders`. A filter without field references, such as `FALSE`, applies to every branch.

With `--extension cross-dataset-filter`, the filter may read several datasets. Each of them must be reachable from every metric, and the filter is evaluated on the joined row.

**Design choice: reject a filter that some metrics cannot reach.** Applying the filter only to the metrics that reach it would put filtered and unfiltered numbers side by side in one row without saying so.

### Extension Semantics

[Extensions](#extensions) above describe how to ask for each one; this section describes what each changes in the lowering.

**Sorting and pagination.** Sorting, offset, and limit apply to the final rows, after branches are combined. The compiler writes the requested sort keys and their NULL placement into the SQL. It adds the remaining dimensions as tie-breakers when a limit or offset is present.

**Choosing a path.** Different homes can each have a unique route to the same dimension. In the usage scenario, orders and returns reach customers through their respective relationships and both work without a selector. When a choice is needed, the dimension takes one [shared `USING` list](#choosing-a-path). Per-metric selectors are a [later extension](#later).

**Matched rows only.** See [Following Relationships](#following-relationships).

**Filter over several datasets.** See [Filters](#filters).

## Model Binding

The compiler reads the model as the [Ossie core specification](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/spec.md) defines it.

The compiler retains the model's declared `version`, a nonblank string. It accepts a newer version when the model uses supported fields and values with compatible meanings. An unsupported field or value shape in the standard model structure gives `E_INVALID_MODEL` with its path. If a future Ossie release changes the meaning of the same field and value, the compiler uses the declared version to interpret that field.

### Name Resolution

| Where a name appears | What it refers to |
| --- | --- |
| Field expression | A column of the dataset's `source` |
| `primary_key`, `unique_keys` | A field of the same dataset |
| `from_columns`, `to_columns` | A field of the `from` or `to` dataset |
| Dataset-scoped metric | A field of the same dataset by its bare name, or a source column as `source.column` |
| Target-dialect expression of a model-scoped metric | A field written as `dataset.field` |
| Query dimension or filter | A field written as `dataset.field` |

In queries and model expressions, logical dataset, field, and metric references follow Ossie Layer 1 identifier normalization. Compare each part of a qualified reference separately. An unquoted identifier folds to uppercase. A double-quoted identifier keeps its case after removing the delimiters and unescaping doubled quotes. For example, `CUSTOMERS.REGION` and `customers.region` identify the same field. The compiler's `USING` extension applies the same rule to relationship names. [Ossie query references](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#L118-L126) · [Ossie identifier normalization](https://github.com/apache/ossie/blob/3719487ff2744b207d0cc9bed66f5406f410dc3d/core-spec/expression_language.md#L96-L106)

At model load, `relationships[].from` and `relationships[].to` must match a declared dataset name exactly. Dataset names, relationship names, and model-scoped metric names must be unique by exact spelling within their respective namespaces. A model may declare both `orders` and `ORDERS`. If it declares only `orders`, then `from: ORDERS` gives `E_INVALID_MODEL`. This interim rule follows the Ossie validator pending clarification of dataset-name matching. [Upstream discussion](https://github.com/apache/ossie/issues/904)

Within each dataset, fields and dataset-scoped metrics share a namespace and must have distinct normalized names. Declaring both `id` and `ID` as unquoted fields in one dataset gives `E_INVALID_MODEL` in either declaration order. Field references in `primary_key`, `unique_keys`, `from_columns`, and `to_columns` use the same comparison within their respective datasets. An unknown field gives `E_INVALID_MODEL`. A join uses the resolved field's expression. [Ossie key declarations](https://github.com/apache/ossie/blob/3719487ff2744b207d0cc9bed66f5406f410dc3d/core-spec/spec.md#L198-L204) · [Ossie field and metric namespace](https://github.com/apache/ossie/blob/3719487ff2744b207d0cc9bed66f5406f410dc3d/core-spec/spec.md#L496-L503)

In `OSSIE_SQL_2026`, a model-scoped metric can use `AGG(dataset.metric)` to evaluate a dataset-scoped metric as one component on its home dataset. Ossie reserves this meaning in the portable language. [Ossie measure evaluation](https://github.com/apache/ossie/blob/3719487ff2744b207d0cc9bed66f5406f410dc3d/core-spec/expression_language.md#L283-L287) · [Layer 3 metric components](https://github.com/apache/ossie/blob/3719487ff2744b207d0cc9bed66f5406f410dc3d/core-spec/wide_table_semantics.md#L221-L225)

Phase 1 binds the [selected target-dialect expression](#expression-selection). If a model-scoped metric's Trino expression uses `AGG(orders.total_revenue)` and `orders.total_revenue` names a metric, the compiler reports `E_INVALID_MODEL`, naming the containing metric and explaining that this reference must identify a field. A [native aggregate declaration](#function-binding) only classifies the function.

In a caller's filter or a [Phase 2 dimension expression](#dimension-expressions), a subquery anywhere in the parsed expression gives `E_INVALID_QUERY`. Before expanding model fields, the binder resolves each free column reference as a declared `dataset.field`. A bare column, a source-qualified name such as `sales.mart.orders.amount`, or an unknown field gives `E_NAME_NOT_FOUND` with the reference and its query location. A recognized metric in a filter gives `E_AGGREGATE_IN_WHERE`. Function names, type names, and locally bound lambda parameters have their SQL meaning. For example, `x` in `any_match(orders.amounts, x -> x > 0)` is a lambda parameter. A constant filter such as `TRUE` needs no field lookup.

When it writes SQL, the compiler replaces each field with its expression and each `source.column` with the column. A model that breaks these rules, for example a model-scoped metric written `SUM(amount)`, gives `E_INVALID_MODEL` naming the metric and the reference ([Ossie name resolution](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/spec.md#name-resolution)).

### Expression Selection

Each field and metric the query uses must have exactly one expression in its `dialects` list for the target dialect. Dialect names ignore case. This includes fields used in join conditions and in the filter. Model loading checks the structure of every declaration. SQL expression parsing and binding apply only to the members the query uses.

| Matching expressions | Result |
| --- | --- |
| One | Use it. |
| None | `E_MISSING_EXPRESSION`, naming the member and the dialects it has. |
| More than one | `E_DUPLICATE_EXPRESSION`. |

`ANSI_SQL` is not a fallback for other dialects. The top-level `sql` expression is written in Ossie's portable `OSSIE_SQL_2026`. Phase 1 compiles only the target-dialect entry.

**Design choice: compile only target-dialect expressions for now.**

- **Production models target known engines**, so each expression can be written in that engine's dialect; the compiler does not need a portable form yet.
- **Portable expression translation depends on the specification revision.** Between October 22 and November 12, 2026, Ossie clarified that `NOT a = b` means `NOT (a = b)`, specified default NULL placement in window ordering, and defined how `ROUND` breaks ties and `/` preserves the fractional part. It also added an ANTLR4 grammar for `OSSIE_SQL_2026` expressions. [Operator precedence](https://github.com/apache/ossie/pull/614) · [Window ordering](https://github.com/apache/ossie/pull/587) · [Numeric rules](https://github.com/apache/ossie/pull/687) · [Expression grammar](https://github.com/apache/ossie/pull/657)
- **Some required functions still differ across engines.** The [expression language](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/expression_language.md?plain=1#L340-L344) lists `DAYOFWEEK` but does not say how days are numbered, and for a Sunday Trino returns 7 while Spark returns 1. Translating such expressions could return numbers the model author did not expect.

[Layer 3 §1.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#14-scope) states conformance for `OSSIE_SQL_2026` expressions, so this version's Layer 3 behavior applies to models that supply an expression for the target dialect. Compiling `OSSIE_SQL_2026` is listed under [Later](#later).

### Function Binding

The binder gives the planner the resolved model fields and the datasets each expression reads. For a model-scoped metric, the Phase 1 binding result also includes the following.

- Each aggregate component with its bound arguments, home dataset, and any `DISTINCT` or `FILTER` modifier.
- The final calculation with references to the component results in place of the aggregate calls. This preserves the operators and their operand order when branches are combined.

For example, binding the net sales metric `SUM(orders.amount) - SUM(returns.amount)` yields one sum on `orders`, one on `returns`, and a final expression that subtracts the returns component from the orders component. A dataset-scoped metric stays one component on its own dataset. The target engine supplies each component's [value on empty input](#metrics-from-several-datasets).

Phase 1 uses Calcite `SqlNode` trees internally for native expressions and SQL rendering. The binder interprets parser-specific calls and supplies the planner with the same information for each dialect. A future `OSSIE_SQL_2026` parser can use this contract as well.

The binder recognizes Calcite's known operators and supported dialect built-ins, including Trino's `count_if` and `approx_percentile`. The model can declare additional aggregate names by dialect in its model-level `GRAVITINO` vendor entry. Each name refers to a function the target engine already implements.

Trino 478 already supplies `geometric_mean` as a built-in aggregate. The following Ossie 0.2 model also declares it explicitly in the string-valued `data` field of `custom_extensions`. Deployments can use the same syntax for aggregate functions provided by a plugin. [Ossie 0.2 custom extensions](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/spec.md#custom-extensions)

```yaml
version: 0.2.0.dev0
custom_extensions:
  - vendor_name: GRAVITINO
    data: '{"aggregate_functions":{"TRINO":["geometric_mean"]}}'
```

An Ossie 0.3 model expresses the same declaration in an object under `nonportable_extensions`. [Ossie 0.3 non-portable extensions](https://github.com/apache/ossie/blob/3719487ff2744b207d0cc9bed66f5406f410dc3d/core-spec/spec.md#non-portable-extensions)

```yaml
version: 0.3.0.dev0
nonportable_extensions:
  - vendor_name: GRAVITINO
    data:
      aggregate_functions:
        TRINO: [geometric_mean]
```

The model reader accepts either form and passes the declared aggregate names to the binder by dialect. A document containing both extension fields gives `E_INVALID_MODEL`.

With either declaration, `geometric_mean(orders.amount) + SUM(returns.amount)` has one component on `orders` and one on `returns`. Compilation, Explain, and dimension discovery use the same declarations. Filter validation uses the same classification to report `E_AGGREGATE_IN_WHERE` and `E_WINDOW_IN_WHERE`. If splitting a metric, validating a filter, or checking a Phase 2 dimension expression requires the kind of an unrecognized call, `E_INVALID_EXPRESSION` identifies the function and its location. Other native calls whose kind does not affect planning pass through to the engine.

### Sources

For a table or view source, dots separate the parts of the name. An unquoted part starts with a letter, digit, or underscore. Subsequent characters can also include a dollar sign or a hyphen. The compiler quotes each part for the target dialect. For example, `sales.mart.order-items` becomes `"sales"."mart"."order-items"` on Trino.

A whole part can be enclosed in backticks or double quotes. Inside the delimiters, dots and whitespace are part of the name, and two consecutive copies of the delimiter represent one literal character. Whitespace outside a quoted part, including on either side of a separating dot, gives `E_INVALID_MODEL`. For example, `sales.mart. orders` is invalid, while `sales.mart." orders"` names a table with a leading space.

For an inline query source, the compiler parses the query in the target dialect and emits it as a derived table, preserving the names of the tables it reads.

The target Trino deployment must expose the catalog, schema, and table or view names declared in the model.

## Compiler Architecture

### Compilation Flow

```mermaid
flowchart LR
  Q["Query and model"] --> V["Validate the query"]
  V --> B["Bind members and split metrics into components"]
  B --> P["Plan paths, branches, and combination"]
  P --> IR["Layer 3 semantic plan"]
  IR --> E["Explain in model terms"]
  IR --> R["Bound relational operations and measure evaluation"]
  L2["Layer 2 SQL binding and planning (later)"] -.-> R
  R --> G["Build Calcite SQL tree"] --> S["Render target SQL"]
```

1. **Validate the query:** check its shape, references, and output names (Layer 3 codes 1–9).
2. **Bind the model members** referenced by the dimensions, metrics, and filter. Select and parse their target-dialect expressions and resolve references. Apply the metric-definition checks (Layer 3 codes 10–12) to the bound expressions and pass the metric components and final calculation to the planner. See [Function Binding](#function-binding).
3. **Plan the branches** after finding paths and checking reachability (codes 13–17). Group components by home dataset, choose how each branch [counts its rows once per group](#counting-each-row-once), and plan the combination, sorting, and pagination steps.
4. **Lower the semantic plan** to relational operations over bound inputs, including measure evaluation for each group.
5. **Generate SQL** from those operations and render one statement in the target dialect.

When a step finds several applicable errors, it reports the one with the highest priority under [Errors](#errors).

### Semantic IR and Explain

The Semantic IR records the Layer 3 planner's decisions in model terms. Each branch records its home dataset, each join's parent, relationship and join type, and the selected paths for the dimensions and filter. This preserves the roles of repeated datasets through SQL generation and Explain. The plan also records the components and their combination, the metric expressions computed from them, and the sorting and pagination steps.

Each metric branch records the planner's deduplication choice. Explain shows the keys and grouping fields for each dimension-side lookup, or the home fields for a general key relation. A plain aggregation on one dataset needs no such step. SQL generation uses the same choice recorded in the branch.

The Java API and CLI expose the Semantic IR as an Explain tree that uses model names.

- `METRIC.expression` shows the metric formula selected for the target dialect, with its model field references intact.
- `FILTER.predicate` shows the applied condition, including its model field references and literal values.
- For a [Phase 2 window metric](#window-metrics), `WINDOW.specification` shows the effective `OVER (...)` clause, including partition keys, ordering, and frame when present. The ordering includes any tie-breakers the planner adds.
- For a `LIMIT` node with only an offset, `getLimit()` returns `null` in Java and the JSON object omits `limit`. An explicit limit of zero is `0` in both.

Both branches of the second [usage example](#usage-scenario) look up distinct customer and region pairs.

```text
Combine on customers.region
├─ Branch orders
│    Join orders_to_customers (LEFT) to customers
│      Look up distinct (customers.customer_id, customers.region)
│    Aggregate orders.total_revenue
└─ Branch returns
     Join returns_to_customers (LEFT) to customers
       Look up distinct (customers.customer_id, customers.region)
     Aggregate returns.total_returns
Output region, total_revenue, total_returns
```

Explain stops before SQL generation. A successful Explain means the query and model are valid for the dialect. Compilation can still fail with `E_SQL_GENERATION`. The [performance tests](#performance-tests) use Trino's own `EXPLAIN` to check physical joins and scan counts.

### Relational Operations and Measure Evaluation

The shared relational plan takes bound relations and join conditions, filters, grouping keys, and projections. Each logical `AGG()` identifies the measure's home relation and how its source rows contribute to a group. The compiler uses this information to [count each source row once per group](#counting-each-row-once) when it emits ordinary aggregate SQL. Phase 1 implements the operations used by Layer 3 queries.

For revenue by region, Layer 3 chooses the `orders_to_customers` relationship. An equivalent Layer 2 query would supply that join explicitly and evaluate the same measure.

```sql
SELECT c.region, AGG(o.total_revenue)
FROM orders o LEFT JOIN customers c ON o.customer_id = c.customer_id
GROUP BY c.region
```

Both paths supply the same bound join, grouping key, and measure to the shared lowering. A future Layer 2 front end would also bind SQL scopes and carry each measure's type and source-row identity through subqueries so an outer `AGG()` evaluates the correct rows. [Ossie Layer 2 subquery semantics](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/relational_semantics.md#77-subqueries-and-ctes).

### SQL Generation

The compiler builds an [Apache Calcite](https://calcite.apache.org/) SQL tree directly from the relational plan, bypassing Calcite validation and optimization. An internal dialect interface parses model and query expressions and renders the target SQL, including identifiers, dates, typed NULLs, and exact decimals.

```java
enum SqlFeature { NULL_SAFE_EQUALITY, EXPLICIT_NULL_ORDERING, AGGREGATE_FILTER }

interface Dialect {
  String name();
  SqlNode parseExpression(String text, String location);
  boolean supportsNative(SqlFeature feature);
  String render(SqlNode sql);
}
```

The shared SQL generator uses the native form when the adapter supports it, including equivalent spellings. Adapters can reuse Calcite's `SqlDialect` for capability checks and NULL ordering. When a native form is unavailable, the generator applies a tested rewrite that preserves the result or reports `E_SQL_GENERATION` with the dialect and the operation.

| Operation | SQL generation |
| --- | --- |
| NULL-safe equality | Model relationship joins compare each pair of key fields with `=`. A NULL home key never matches a NULL dimension key. In the rejoin to the [general key relation](#counting-each-row-once), two NULL values match when the key relation retains them. |
| Explicit NULL ordering | For `k ASC NULLS LAST`, a dialect without explicit NULL placement can sort by `CASE WHEN k IS NULL THEN 1 ELSE 0 END, k ASC`. |
| Aggregate `FILTER` | For `SUM(x) FILTER (WHERE p)`, `SUM(CASE WHEN p THEN x END)` preserves the result, including NULL when no row passes. The same substitution adds a NULL element to `array_agg(x)` for each excluded row. Rewriting a model-declared aggregate requires an equivalent rule for that function. |

Choose the rejoin comparison separately for each home key column. On a path of simple column equalities, an inner join requires a match at every preceding step. The home columns used in the first step of that path therefore have non-NULL values in every surviving row. Compare those columns with `=`. For every other key column, use the dialect's null-safe equality, such as `IS NOT DISTINCT FROM` on Trino or `<=>` on Spark. Both forms compare the original key values directly.

Query values are rendered as literals through the dialect, never by joining strings. Filters, aggregates, the combination, and the final projection stay at the stages the plan defines.

#### Trino expression compatibility

The Trino adapter enables explicit row constructors in Calcite and renders each row node as `ROW(...)`. It represents postfix `AT TIME ZONE` as a distinct operator in the SQL tree so the zone applies to the same operand after rendering, including inside a lambda or a nested row.

The parser bundled with `trinodb/trino:478` produced the same syntax tree for the original expression and the adapter output in the six targeted cases. On the same engine, all six compiled queries matched their hand-written references in result values, SQL types, and NULLs. [Trino Expression Tests](#trino-expression-tests) · [CI run for the engine comparisons](https://github.com/datastrato/gravitino-ossie-compiler/actions/runs/46398096405).

### Supported Dialects

A release supports a dialect after it passes the [golden suite](#acceptance-tests) for all core query behavior in that release, each extension it advertises, and its native expression cases. The production compiler lists and accepts only those dialects. Phase 1 targets Trino. The Spark adapter exercises the interface in tests. A Phase 1 production request specifying Spark returns `E_UNSUPPORTED_DIALECT`.

### Components and Modules

| Component | Responsibility |
| --- | --- |
| Compiler API | Public operations, query objects, results, and diagnostics. |
| Semantic Compiler | Validation, binding, planning, Explain, and dimension discovery. |
| SQL Dialect Support | Expression parsing and SQL rendering for each dialect. |
| Standalone CLI | Reads model files, calls the public API, and writes results and diagnostics. |

The compiler library groups its Java packages as follows.

```text
compiler/
├── api/                 # Public interfaces, query, results, diagnostics
└── internal/
    ├── binding/         # Name resolution, expression selection, components
    ├── planning/        # Paths, branches, deduplication, combination
    ├── ir/              # Layer 3 semantic plan, relational operations, and Explain
    └── sql/             # Dialect interface and Calcite rendering
        └── trino/       # Trino dialect
```

- The `api` package is the only public package. It defines the compiler's model, query, and result types. Calcite types and compiler-provided dialects stay internal. A public dialect SPI can be added later.
- The caller supplies the model in memory. Compilation performs no file or network I/O.

## Compiler Interfaces

### Public Interfaces

Java callers pass YAML or JSON text to `OssieModel.parse(String document)`. The method returns a `Result<OssieModel>`. A caller that already has a compiler and query can load and use a model as follows.

```java
Result<OssieModel> loaded = OssieModel.parse(document);
if (!loaded.isSuccess()) {
    System.err.println(loaded.getDiagnostics().get(0).getMessage());
    return;
}
OssieModel model = loaded.getValue();
Result<CompiledQuery> compiled = compiler.compile(model, query, "trino");
if (compiled.isSuccess()) {
    System.out.println(compiled.getValue().getSql());
} else {
    for (Diagnostic diagnostic : compiled.getDiagnostics()) {
        System.err.println(diagnostic.getCode() + " " + diagnostic.getMessage());
    }
}
```

```java
public interface SemanticQueryCompiler {
    Result<CompiledQuery> compile(OssieModel model, SemanticQuery query, String dialect);

    Result<Explanation> explain(OssieModel model, SemanticQuery query, String dialect);

    Result<List<DimensionCandidate>> listDimensions(OssieModel model, List<String> metrics, String dialect);

    List<String> listDialects();
}
```

- `OssieModel` carries the declared Ossie version, datasets, fields, metrics, relationships, and metadata used in binding and discovery. A named source identifies a table or view. An inline source carries the SQL query that defines the dataset.
- `SemanticQuery` holds the dimensions (reference or expression, alias, `USING` relationships), metrics (reference, alias), filter, filter `USING` relationships, `INNER JOIN` relationships, sort keys, limit, offset, and requested extensions.
- Java callers read `filter_using` through `getFilterUsing()`, `inner_join` through `getInnerJoin()`, and `order_by` through `getOrderBy()`. `SemanticQuery.fromJson(document)` reads the same [query fields](#query-parts) as the CLI's `--query-file`. Serializing a query uses those JSON names as well.
- Check `isSuccess()` before reading the value of a `Result<T>`. On success, `getValue()` returns a non-null value and `getDiagnostics()` is empty. On failure, `getValue()` returns `null` and `getDiagnostics()` contains at least one diagnostic with a code, a message, and the related query parts or model members when available.
- Compile, Explain, and dimension discovery run synchronously. The Java API does not support cancelling a call in progress or setting an execution deadline.
- `SemanticQueryCompiler.create()` uses the release's default [path-search limit](#path-search). After `E_PATH_SEARCH_LIMIT`, create an instance with a larger limit, for example `SemanticQueryCompiler.createWithPathSearchLimit(50_000)`, and repeat the operation on the same model. Each instance uses its configured limit for every call.
- On successful compilation, `getValue()` returns an immutable `CompiledQuery`. Its `getSql()` method returns the SQL string and `getColumns()` returns a non-null `List<OutputColumn>` describing the [projected outputs](#results).
- Model loading, Compile, Explain, and dimension discovery expose version information through `Result.getMetadata()` on both success and failure. `compilerVersion` identifies the compiler build. `ossieVersion` is the input model's declared `version` when available. A future feature with a nonfatal warning can add an optional `warnings` field.
- None of the operations runs SQL or needs an engine connection.

#### Model Reuse and Thread Safety

Before `parse` returns a successful result, it validates the document structure, checks key and relationship references, and builds the snapshot's read-only index of datasets, source names, fields, metrics, and relationships. A structural error gives `E_INVALID_MODEL` at load time and identifies the offending document path or member. A successful snapshot is immutable and ready to share across threads from its first use. A caller can pass it to `listDimensions`, `compile`, and `explain`. Loading a changed document creates a new snapshot.

A `SemanticQueryCompiler` instance and an `OssieModel` snapshot can be shared across threads. Each call binds the expressions it uses in its target dialect and keeps its own plan, diagnostics, and [path-search budget](#path-search).

### Dimension Discovery

`listDimensions(model, metrics, dialect)` returns fields that can group all the requested metrics together in the target dialect. It accepts the same [supported dialects](#supported-dialects) as Compile and Explain. An unsupported dialect gives `E_UNSUPPORTED_DIALECT`. For one metric, pass a singleton list such as `Collections.singletonList("orders.total_revenue")`. An empty list gives `E_INVALID_QUERY`. Repeating a metric has no effect. An unknown metric fails the request with `E_NAME_NOT_FOUND`.

1. Determine each requested metric's component homes from its [target-dialect expression](#expression-selection), using the same binding as compilation. A binding error on a requested metric fails discovery.
2. Intersect the datasets reachable from every distinct home by forward relationships. A home reaches itself. When each home has a unique route to a dataset, no `USING` selector is needed even if the routes have different relationship names.
3. Where a home has alternative routes, compute the choices for `paths`. For one joining home, each choice is a full path. For several, each choice is a `USING` list that selects exactly one route from each joining home. Keep one representative per distinct selectable combination, in model order. Omit the dataset if no shared list works. Finding these choices uses the same [path search budget](#path-search).
4. Omit a candidate field if its expression fails to bind in the target dialect. In that same dialect, check the fields on both sides of every join along the unique routes or the routes selected by each `USING` choice. Return the field only if all keys bind for every home, either on the unique routes or with a shared choice. Return only usable choices and keep the selector even when just one choice survives.

Return each field once in model order, with its dataset and field metadata. An empty intersection is a successful empty list. In the [usage scenario](#usage-scenario), `orders.total_revenue` alone can group by `orders.amount` or `customers.region`. Adding `returns.total_returns` keeps `customers.region` and excludes `orders.amount`.

### CLI

The `semantic-query-compiler` command exposes three query operations.

- `compile` writes only the SQL from `CompiledQuery.getSql()` to standard output.
- `explain`: write the Explain tree to standard output.
- `dimensions --model sales-model.yaml --dialect trino --metrics orders.total_revenue --metrics returns.total_returns` lists shared dimensions for Trino. The command requires `--dialect`. All three commands accept one metric per `--metrics` option. Repeat the option to pass several metrics.

`compile` and `explain` accept the flags in [Query Parts](#query-parts) and [Extensions](#extensions), or a JSON query file. For example, run `semantic-query-compiler compile --model sales-model.yaml --dialect trino --query-file query.json` with the JSON query above.

All commands exit with `0` on success. A structurally invalid model gives `E_INVALID_MODEL` and exit code `1`. A query diagnostic, such as `E_NAME_NOT_FOUND` for an unknown metric, also gives exit code `1`. Invalid arguments, unreadable files, and malformed YAML or JSON give `E_INVALID_INPUT` and exit code `2`.

On failure, standard output is empty and the CLI writes human-readable diagnostics to standard error by default. With `--diagnostics-format json`, it writes one JSON object to standard error for either failure exit code. The object contains a `diagnostics` array. Each entry has `code` and `message`, with `location` and `member` when available. A missing required option or an unreadable file gives `E_INVALID_INPUT`.

If a command reports `E_PATH_SEARCH_LIMIT`, rerun it with a larger limit, for example `--path-search-limit 50000`. The option applies to `compile`, `explain`, and `dimensions`. All three use the release default when the option is omitted.

Each CLI invocation reads the YAML or JSON model file and passes its text to `OssieModel.parse`. The CLI ships as an executable JAR with its dependencies and a launcher script, and runs with just a JVM.

## Alternatives Considered

### Libraries for Parsing and SQL Generation

| Option | What it offers | Decision |
| --- | --- | --- |
| Apache Calcite | Java [expression parser](https://calcite.apache.org/javadocAggregate/org/apache/calcite/sql/parser/SqlParser.html), [SQL tree](https://calcite.apache.org/javadocAggregate/org/apache/calcite/sql/SqlNode.html), and [dialect rendering](https://calcite.apache.org/javadocAggregate/org/apache/calcite/sql/SqlDialect.html). | Chosen. Parsing and rendering run in the JVM. A dialect renderer does not cover the full grammar of its engine, so parsing and rendering are tested separately for each dialect. |
| [`io.trino:trino-parser`](https://github.com/trinodb/trino/tree/478/core/trino-parser) | Parses and formats Trino expressions using Trino's own syntax tree. | Use the target engine's parser for compatibility checks. The Java 17 unit tests use version 435 for fast regression checks. Version 478 requires Java 24 or newer. [435 build target](https://github.com/trinodb/trino/blob/435/pom.xml#L140) · [478 build target](https://github.com/trinodb/trino/blob/478/pom.xml#L151). |
| JSqlParser | Java [parser, tree visitors, and deparser](https://jsqlparser.github.io/JSqlParser/usage.html). | Not chosen. It would work, but its parsing and SQL output still need checking per engine, and it has no dialect rendering comparable to Calcite's. |
| SQLGlot | Python [parser, transpiler, and SQL generator](https://sqlglot.com/sqlglot.html). | Not chosen. Using it from the JVM library would add a Python runtime. |

The compiler library targets Java 8 so applications running on that JVM can embed it. Calcite 1.40.0 builds for Java 8. [Calcite 1.40.0 build settings](https://github.com/apache/calcite/blob/e2e77aaf172ce997b92a9e574b5fcf77a6dc297a/build.gradle.kts#L534-L538).

In the baseline comparison, expressions parsed and formatted by Trino 478 retained their values and SQL types in all six cases when executed on Trino 478. Before the adapter changes, Calcite 1.40.0 matched four and rejected `AT TIME ZONE` and a standalone `ROW(1, 'a')` during parsing. [Trino expression compatibility](#trino-expression-compatibility).

### Complete Semantic Layers

[MetricFlow](https://docs.getdbt.com/docs/build/join-logic) plans joins from entities, but it runs in [Python](https://github.com/dbt-labs/metricflow/blob/fe4b8c1ccb72a8ca77494b345777eff20a714119/pyproject.toml) and uses its own model and query formats. [Cube](https://github.com/cube-js/cube/blob/d5a2ad9bc7d99c4dd526e4ef79c7a275074330f1/docs-mintlify/reference/core-data-apis/rest-api/reference.mdx#L129-L172) generates SQL through a service API, which adds a service dependency. Neither reads Ossie models or follows Layer 3, so either would need a translation layer for models and queries. Their join rules and query formats ([MetricFlow](https://docs.getdbt.com/docs/build/metricflow-commands), [Cube](https://docs.cube.dev/reference/core-data-apis/rest-api/query-format)) were useful references for this design.

## Task Breakdown

### Phase 1: Layer 3 Compiler

- [ ] Add the compiler library with the public API, query objects, `CompiledQuery`, `Result` with shared version metadata, and diagnostics.
- [ ] Implement query validation and the error order of [Errors](#errors).
- [ ] Implement [Model Binding](#model-binding), including name resolution, keys and relationship columns as fields, dataset-scoped metrics, expression selection, function binding, and query sources.
- [ ] Implement reachability, bounded path search, `USING`, and `--inner-join`.
- [ ] Implement branch planning with dimension-side lookups and general key relations, branch combination, and dimension-only queries.
- [ ] Implement sorting, pagination, and the opt-in `cross-dataset-filter` extension. A filter that reads several datasets without the extension gives `E_CROSS_DATASET_FILTER`.
- [ ] Implement the dialect interface, Calcite rendering, and the Trino dialect; add the Spark test dialect.
- [ ] Implement Explain and dimension discovery across the requested metrics.
- [ ] Package the standalone CLI with the shared model loader, executable JAR, and launcher.
- [ ] Add the golden corpus and differential tests in [Acceptance Tests](#acceptance-tests), generate the rule coverage index in CI, and run the result checks on Trino.
- [ ] Run the TPC-DS plan checks and execution benchmark in [Performance Tests](#performance-tests).
- [ ] Write the user documentation.

### Phase 2 Tasks

- [ ] [Dimension expressions](#dimension-expressions).
- [ ] [Window metrics](#window-metrics).
- [ ] [Aggregates over several datasets](#aggregates-over-several-datasets).

### Later

- [ ] Compile `OSSIE_SQL_2026` expressions once their semantics are settled, including `AGG(dataset.metric)` references in model-scoped metrics.
- [ ] Per-metric paths and filters.
- [ ] Layer 2 queries: SQL over the model, `HAVING`, and one-to-many paths.
- [ ] More dialects, such as Spark.
- [ ] Add an optional planning hook to `SemanticQueryCompiler`. A host supplies only facts, such as verified relationship cardinalities and metadata about candidate pre-aggregations or materialized views. The planner skips a key relation or substitutes a source only when the rewrite preserves the query result. Adding the hook preserves the `compile` and `explain` signatures and, for callers using the default configuration, the SQL and Explain plans they receive.

## Acceptance Tests

Each golden case lives in a directory named by its stable ID.

```text
golden/
  rules.yaml                   # Supported rules and documented error codes
  cases/<case-id>/
    case.yaml
    query.json
    model.yaml                 # For a case with its own model
    data/                      # Optional case-specific input data
    expected/
      plan.json                # Logical Explain tree
      trino.sql                # One SQL snapshot per target dialect
      result.csv               # Expected rows
      error.json               # Failing operation and expected error code
  fixtures/<fixture-id>/
    model.yaml
    data/                      # Optional shared input data
```

`query.json` holds the request. `case.yaml` lists the target dialects and uses `covers` to identify the Layer 3 or extension rules that the case verifies. A case supplies its own model and optional data, or names a shared fixture in `case.yaml`. Include the expected files that apply to each tested operation.

Use the [shared dimensions example in Layer 3 Appendix B.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#b1-shared-dimensions) as the first fixture.

**Rule coverage.** Maintain `golden/rules.yaml` from the specification and this design. List each supported Phase 1 rule by a stable ID and each documented Layer 3 or compiler error by its code. Link each entry to its defining section. CI generates an index with one row per entry, including entries with no cases. For each case, add its directory name to the rows listed under `covers` in `case.yaml` and to the row for each code asserted in `expected/error.json`.

Mark evaluation of portable `AGG(dataset.metric)` as [Later](#later) in the inventory. Its Phase 1 cases cover target-dialect expression selection and name resolution.

PR CI fails if any documented error code has no case or an existing case fails its assertions. It lists supported rules that still lack cases so the suite can grow over several PRs. Phase 1 acceptance requires a passing case for every supported rule and documented error code.

When Ossie support changes, update the rule inventory and sync the [upstream Layer 3 cases](https://github.com/apache/ossie/tree/3719487ff2744b207d0cc9bed66f5406f410dc3d/compliance/wide_table/cases) for the affected rules. Record each imported case's upstream ID and source commit in `case.yaml`. For example, importing `e24_ambiguous_path_dimension` and `e25_ambiguous_path_filter` adds both IDs to the `E_AMBIGUOUS_PATH` row.

For shared cases, the model supplies equivalent expressions for each target dialect. Run each compile and Explain case through the Java API and the packaged CLI with the same model, query, dialect, and compiler build. This includes inline query sources. Compare each SQL string byte for byte with `expected/<dialect>.sql`, reading it from `CompiledQuery.getSql()` for the Java API. For Explain, compare the node types, model names, attribute values, and inputs with the tree in `expected/plan.json`. Refresh snapshots explicitly and review their diffs with the compiler change.

For revenue and returns by region, both Explain branches must show a customer lookup and each SQL branch must join distinct customer and region pairs. For the [two-hop sales-by-state case](#performance-tests) with an inner address join, Explain must show a key relation on `store_sales.ss_customer_sk` and the SQL must join sales back to that relation.

Execute the SQL from each successful compilation on a pinned version of each target engine. For the volatile-filter case below, check the counts in every returned row because the set of regions can vary. For all other successful cases, compare the rows with the same independently specified values in `expected/result.csv`. Preserve column order, NULLs, and duplicate rows. Compare paginated rows in order. For sorting alone, check the requested key order and accept any ordering within a tie. For a failure, compare the diagnostic code with the code in `expected/error.json` for that operation, including which error takes precedence when several apply. Phase 1 runs the production suite on Trino.

| Case | Expected result |
| --- | --- |
| [Layer 3 Appendix B](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#appendix-b-worked-examples-non-normative) examples | Each returns the rows or error that the appendix states. |
| Usage scenario | Revenue by region with the filter returns EAST 300 and WEST 300; revenue and returns return EAST 350/25, WEST 300/NULL, NORTH NULL/10. |
| Duplicate dimension rows | Add a second `(C1, EAST)` customer row to the Appendix B.1 data. Compiled revenue by region is EAST 350 and WEST 300. A plain join gives EAST 650. Change the added row to `(C1, WEST)` and the compiled result is EAST 350 and WEST 600, with O1 and O2 counted once in each region. Two identical orders without a primary key count twice. |
| Fact filter on a key relation | Give one customer orders of 50 and 150. Under the general key-relation plan, `orders.amount >= 100` restricts both the distinct home keys and the aggregate input. The customer's group receives 150. With a volatile home predicate, its original filter is the only evaluation on the fact rows. |
| Unmatched rows and `INNER` | An order of 100 with an EAST customer and one of 50 without a customer give EAST 100 and NULL 50; with `--inner-join orders_to_customers`, EAST 100; unmatched returns still form a NULL row. |
| NULL groups across branches | An order and a return that both have no customer give one row with a NULL region and both values, not two NULL rows and not lost values. |
| Paths | Order date and ship date to `date_dim` give `E_AMBIGUOUS_PATH`; with `USING (orders_ship_date)`, an order placed in January and shipped in February counts in February. A reverse-only dimension gives `E_NO_PATH`. |
| Two date roles and a filter | Select both date roles in [Choosing a Path](#choosing-a-path). An order for 100 is placed in January and shipped in February. An order for 40 follows the reverse dates. Without a filter both groups are returned. With `date_dim.month = 'Feb'`, selecting the ship-date path for the filter returns only `(Jan, Feb, 100)`. Selecting the order-date path returns only `(Feb, Jan, 40)`. Explain identifies the selected relationship for each dimension and the filter. Omitting `filter_using` on the filtered request gives `E_AMBIGUOUS_PATH` in both Compile and Explain. |
| Shared join prefixes | Two fields selected through `orders_order_date` share one date join. If the order-date and ship-date paths both continue from `date_dim` to `calendar_period` through the same relationship, each date role joins its own calendar instance. |
| Path search | With three routes in declaration order and a selector matching only the third, Compile and Explain select that route. Set a one-step limit through the Java factory and the CLI option. A two-hop chain gives `E_PATH_SEARCH_LIMIT` in Compile, Explain, and discovery, naming the endpoints of the interrupted check and returning no partial result. Retrying with a sufficient limit produces the same results as the default on this fixture. |
| Unfinished search and confirmed absence | Compile `store_sales.total` by `customer_address.ca_state` through `store_sales → customer → customer_address`. Repeat with only the relationship from `customer` to `customer_address` removed. With a limit of one step, both models give `E_PATH_SEARCH_LIMIT`. With a sufficient limit, the connected model compiles and the disconnected model gives `E_NO_PATH`. Explain makes the same distinction. |
| Several datasets | With the [Trino expression for `revenue_per_customer`](#metrics-from-several-datasets), return one row with 162.5, matching the [expected result for Ossie case a08](https://github.com/apache/ossie/blob/3719487ff2744b207d0cc9bed66f5406f410dc3d/compliance/wide_table/cases/a08_model_metric_components/expected.txt#L21-L23). Unconnected metrics without dimensions return one row. |
| Missing branch and NULL component | With no WEST returns, `COUNT(*)` is 0, `SUM(amount)` is NULL, and `NULLIF(COUNT(*), 1)` is 0. With one EAST return, the last expression is NULL. Two returns in the NULL region give that group a count of 2. |
| Volatile filter across branches | Give each region one order and leave returns empty. Request order and return counts by region with `rand() < 0.5`. Every returned region has one order and zero returns. The Trino SQL snapshot references each grouped branch once during combination. |
| Metrics only, empty input | A query with only `orders.total_revenue` and a filter that matches no rows returns one row with NULL; `orders.order_count` returns 0. |
| Dimension-only queries | A query with only `customers.region` returns EAST, WEST, and NORTH, including regions without orders. Two datasets that cannot anchor all dimensions give `E_NO_ANCHOR`; two candidate anchors give `E_AMBIGUOUS_PATH`. |
| Dimension-only path selection | Order O1 has a January order date and a February ship date, both linked to `date_dim`. Select `orders.order_id` and `date_dim.month USING (orders_ship_date) AS ship_month` with no metrics. Explain shows `orders_ship_date` from the `orders` anchor, and executing the compiled SQL returns `(O1, February)`. Omitting `USING` gives `E_AMBIGUOUS_PATH` in both Compile and Explain. |
| Discovery | Through both the Java API and the CLI, `orders.total_revenue` alone returns the fields of `orders` and `customers`. Adding `returns.total_returns` returns only the fields of `customers`, with no selector needed. Repeating either metric gives the same list. Disconnected metrics give an empty list. An empty request gives `E_INVALID_QUERY`. An unknown metric fails the whole request with `E_NAME_NOT_FOUND`. |
| Discovery expression binding | Make `orders.total_revenue`, `returns.total_returns`, and both joins to `customers` usable in Trino and the Spark test adapter. Define `customers.region` only for Trino and `customers.tier` only for Spark. Trino discovery lists `region` and omits `tier`. The Spark test adapter lists `tier` and omits `region`. Explicitly selecting the omitted field in either dialect gives `E_MISSING_EXPRESSION`. |
| Discovery metric homes | Give a model-scoped revenue metric equivalent expressions over two copies of the same data. Trino uses `SUM(orders.amount)` and the Spark test adapter uses `SUM(orders_copy.amount)`. With no relationships, each lists fields from its own source. Removing the requested metric's expression for the target dialect makes discovery fail with `E_MISSING_EXPRESSION`. |
| Discovery with path choices | With one home and two date relationships, return both paths. If two homes reach a common dataset whose `placed_on` and `shipped_on` relationships lead to `date_dim`, return `["placed_on"]` and `["shipped_on"]`. Each choice must compile with both metrics. If only the source key for `shipped_on` lacks a Trino expression, return only `["placed_on"]`, which still compiles with both metrics. If each home instead has its own two direct relationships to `date_dim`, omit the date fields. |
| Errors | Each Layer 3 and compiler code has a case, and queries with two problems report the first in order. |
| Production dialects | Phase 1 `listDialects()` lists Trino alone. `compile`, `explain`, and `listDimensions` return `E_UNSUPPORTED_DIALECT` for Spark. The packaged CLI reports the same diagnostic for `dimensions --dialect spark` with a valid model and metric. |
| CLI diagnostics | Compile a known metric and check exit code `0` and SQL on standard output. With an unknown metric, check exit code `1` and `E_NAME_NOT_FOUND` at `metrics`. With `--dialect` missing, check exit code `2` and `E_INVALID_INPUT`. Both failures leave standard output empty. Run them in the default text format and with `--diagnostics-format json`. In JSON mode, parse the entire standard error stream as one object and check the entries in `diagnostics`. |
| Query JSON and Java names | For revenue by region with the filter `customers.region = 'EAST'`, set `filter_using` and `inner_join` to `["orders_to_customers"]` and `order_by` to `[{"output":"region"}]`. The CLI query file and the equivalent Java `SemanticQuery` compile to identical SQL. Reading and writing the query JSON preserves all three keys and their values. A camelCase spelling of any of these keys gives `E_INVALID_QUERY`. |
| Sorting and pagination | With region values EAST, NORTH, WEST, and NULL, `--limit 2` returns EAST and NORTH. Adding `--offset 2`, or using that offset alone, returns WEST and NULL. For two regions tied at revenue 300, sorting by revenue descending allows either order. Adding `--limit 1` returns EAST and adding `--offset 1` to that page request returns WEST. A metrics-only query with limit zero or offset one returns no rows. |
| Explain pagination | Explain a query with only `offset: 5` for pagination. The `LIMIT` node has offset `5`, its Java `getLimit()` returns `null`, and its CLI JSON omits `limit`. Adding `limit: 0` gives `0` in both. |
| Non-orderable sort key | Give the source column `tags` the Trino type `MAP(VARCHAR, VARCHAR)` and omit its model `datatype`. Grouping by `tags` returns 100 in revenue for each of `{"channel":"web"}` and `{"channel":"store"}`. Adding only `--order-by "revenue DESC"` sorts solely on revenue and returns both groups in either order. With `--limit 1`, both the unsorted request and the revenue-sorted request compile with `tags` in the final ordering. Trino reports `TYPE_MISMATCH` for that key during SQL analysis. |
| Pagination with an `Opaque` dimension | Declare `orders.tags` as `Opaque`. Give the store and web groups revenue of 100 each. Compile with `--order-by "revenue DESC" --limit 1` and run the same SQL against both source types. With `ARRAY(VARCHAR)` tags, the first page returns `['store']` and 100. With the map tags above, Trino reports `TYPE_MISMATCH` on `tags`. Removing the limit sorts only on revenue and returns both groups for either source. |
| Dialect rewrites | With native NULL ordering disabled in a test adapter, ascending NULLs-last order matches the native result. With aggregate `FILTER` disabled, filtered `SUM` still returns the reference value. A filtered `array_agg` with no equivalent rewrite gives `E_SQL_GENERATION` during compilation. |
| Model binding | A join uses `o_custkey` for the field `customer_id`; composite keys compare every column; a member without a Trino expression gives `E_MISSING_EXPRESSION`. |
| Model metric references | Give `revenue_per_customer` only the portable expression `CAST(AGG(orders.total_revenue) AS DOUBLE) / COUNT(DISTINCT customers.customer_id)`. On Trino, Compile and Explain give `E_MISSING_EXPRESSION`. Adding the [Trino expression over fields](#metrics-from-several-datasets) yields 162.5 on the same four-customer data. Replacing that Trino expression with the portable formula gives `E_INVALID_MODEL` in Compile and Explain, identifying `orders.total_revenue` as a metric where `revenue_per_customer` requires a field. |
| Compiled query | Select `customers.region AS area` and `orders.total_revenue AS revenue` in the usage model. `getColumns()` returns `area` (`customers.region`, `String`) followed by `revenue` (`orders.total_revenue`, no declared type). Adding `datatype: Integer` to the metric gives `revenue` the declared type `Integer`. The SQL from `getSql()` and CLI standard output both match the SQL snapshot. |
| Explain expressions | Define the model-scoped metric `total_revenue` as `SUM(orders.amount)` on Trino and map `orders.amount` to `source.order_total`. Explain the metric with the filter `orders.amount > 100`. In the Java tree and CLI JSON, `METRIC.expression` shows `SUM(orders.amount)` and `FILTER.predicate` shows `orders.amount > 100`. |
| Result values and versions | For Compile, Explain, and dimension discovery, a valid request gives `isSuccess() == true`, a non-null value, and empty diagnostics. An unknown metric gives `isSuccess() == false`, a null value, and an `E_NAME_NOT_FOUND` diagnostic. Both outcomes report the compiler build and the model's declared Ossie version in `getMetadata()`. |
| Model loading | Parse the usage model in YAML and JSON and check that both snapshots produce identical SQL. Change a primary key to an unknown field. The loader returns `E_INVALID_MODEL` identifying the field and the CLI exits with `1` and the same code. Malformed model text gives `E_INVALID_INPUT` at load time and CLI exit code `2`. |
| Key field case | Declare `customers.id` with the Trino expression `source.customer_key`. Compile orders by customer region with `to_columns: [id]` and again with `to_columns: [ID]`. Both models load and produce identical SQL that reads `customer_key` from the customers source. Changing only the case of a field reference in `primary_key`, `unique_keys`, or `from_columns` gives the same result. Add a second unquoted field `ID` mapped to a different source column. Loading the model gives `E_INVALID_MODEL` in either declaration order. |
| Query name matching | Compile `orders.total_revenue AS revenue` by `customers.region USING (orders_to_customers) AS area`. Repeat with `ORDERS.TOTAL_REVENUE`, `CUSTOMERS.REGION`, and `ORDERS_TO_CUSTOMERS`, keeping both aliases. Both queries select the same relationship and physical columns and return the same grouped totals. With only the unquoted field `region` declared, `customers."REGION"` resolves to it and `customers."region"` gives `E_NAME_NOT_FOUND`. |
| Model reuse | Load the usage model once. With one compiler and the same snapshot, compile revenue by region, explain total returns, discover dimensions for both metrics, and compile a request for an unknown metric. Run these calls serially and concurrently. Both runs reuse the same structural index and produce identical per-call results and diagnostics. |
| Source names | Compile `sales.mart.orders`, `sales.mart.order-items`, and `sales.mart.2024_orders` through the Java API and CLI. Trino SQL quotes each of the three parts and preserves the table name. Repeat with the last part `"order.items"` and with the same part in backticks. Both produce `"sales"."mart"."order.items"`. For the table `order"items`, both entry points compile `sales.mart."order""items"` to SQL containing `FROM "sales"."mart"."order""items"`. |
| Source whitespace | Compiling `sales.mart. orders` gives `E_INVALID_MODEL`. With `sales.mart." orders"`, the generated SQL preserves the leading space in the table name. |
| Model error precedence | Define a model-scoped `bad_total` with the Trino expression `SUM(amount)`. Compile and Explain succeed for `orders.total_revenue` alone and report `E_INVALID_MODEL` for `bad_total` alone. Requesting both `missing_metric` and `bad_total` in either order gives `E_NAME_NOT_FOUND` for `missing_metric`. |
| Binding error priority | Select two metrics, one with no Trino expression and one with two. Compile and Explain identify the metric missing a Trino expression in either request order. Pair a metric with malformed Trino SQL with a model-scoped metric that references a field outside every aggregate. Both operations report `E_INVALID_EXPRESSION` before Layer 3 check 10. |
| Binding error location | Select two metrics that both lack a Trino expression. Compile and Explain name the first requested metric. Swapping the metrics changes which one is named. Repeat with two malformed Trino expressions. When a selected dimension and a selected metric both lack Trino expressions, both operations name the dimension. |
| Ossie document version | Changing only `version` to a newer label with compatible field semantics produces identical SQL. Adding an unknown property `foo` to the first dataset makes loading fail with `E_INVALID_MODEL` at `$.datasets[0].foo`. |
| Inline query source | The Java API and CLI compile `SELECT * FROM sales.mart.orders` as a derived table. Executing the SQL returns the same rows as the case that references `sales.mart.orders` by name. |
| Net sales | For the [net sales expression](#function-binding), Explain shows an `orders` sum and a `returns` sum. With order amounts of 100 and 50 and a return of 20, the compiled query returns 130. |
| Built-in aggregates | `count_if(orders.amount > 0)` and `approx_percentile(orders.amount, 0.95)`, each added to `SUM(returns.amount)`, produce separate orders and returns components. |
| Model-declared aggregate | The [function binding example](#function-binding) returns 11 for two orders of 1.0 and returns of 3 and 7. Explain shows the two homes and discovery lists their shared dimensions. Using the declared aggregate in a row filter gives `E_AGGREGATE_IN_WHERE`. For a plugin aggregate named `geo_mean`, declaring it only for another dialect gives `E_INVALID_EXPRESSION` naming `geo_mean` in the Trino filter. Declaring it for Trino gives `E_AGGREGATE_IN_WHERE`. |
| Aggregate declaration formats | Compile the model-declared aggregate through the Java API and the CLI with equivalent Ossie 0.2 and 0.3 models. Both formats produce identical Trino SQL. A model document containing both extension fields gives `E_INVALID_MODEL`. |
| Filter over several datasets | For `orders.total_revenue` on the Appendix B.1 data, `orders.amount > 100 AND customers.region = 'EAST'` gives `E_CROSS_DATASET_FILTER` by default. Enabling `cross-dataset-filter` returns 200. Adding `returns.total_returns` then gives `E_UNSUPPORTED_FILTER_PATH` because returns cannot reach orders. |
| Query expression binding | Compile and Explain accept the filter `TRUE`. In a filter, a scalar subquery gives `E_INVALID_QUERY`, while `amount > 0` and `orders.missing_field > 0` give `E_NAME_NOT_FOUND` at the reference. A filter on `orders.total_revenue > 0` gives `E_AGGREGATE_IN_WHERE`. Each failure identifies the filter and returns no SQL. |
| Default handling of analytical expressions | A computed dimension gives `E_NAME_NOT_FOUND`. A window metric gives `E_DEFERRED_WINDOWED_METRIC` at model scope and `E_UNSUPPORTED_WINDOW` at dataset scope. A model-scoped aggregate whose arguments read several datasets gives `E_AMBIGUOUS_MEASURE_GRAIN`. |

### Trino Expression Tests

Collect every Trino field and metric expression in the golden models and every SQL expression in their queries, including filters and computed dimensions. Collect the same inputs from the models and queries generated by each differential seed. Use the parser bundled with the target Trino image to compare the syntax trees of the original expression and the SQL rendered by the adapter. Run the adapter with the compiler's usual quoting of model identifiers and compare before expanding logical fields into physical expressions. If a case deliberately supplies an expression the compiler rejects during parsing, assert the expected diagnostic. Expressions that parse but fail later in binding still receive the tree comparison.

Six targeted golden cases also check execution on that image. They cover an `ARRAY` constructor, a standalone `ROW(1, 'a')` field expression, `TRY_CAST` on invalid input, `AT TIME ZONE` across midnight, a metric with `SUM(...) FILTER (WHERE ...)`, and a query filter such as `any_match(orders.amounts, x -> x > 0)`. Give the fixture a field named `x` to check that the lambda parameter keeps its local meaning during field binding. Execute each compiled query and its hand-written reference with the same data and session settings. Require matching result values, SQL types, and NULLs.

### Differential Tests

Phase 1 runs a bounded set of fixed seeds in CI. Generate small models, data, and queries with one or two fact branches, paths of up to two forward steps, simple filters, and `SUM` or `COUNT`. Include duplicate dimension keys, repeated home rows, missing matches, and NULLs.

Exercise both the dimension-side lookup and the general key relation on the same orders grouped by `customers.region` and filtered by `customers.segment`. An order of 100 matches two EAST customer rows with different non-NULL segments. An order of 40 matches a WEST customer with a NULL segment, and an order of 25 has no matching customer. Under `segment IS NOT NULL`, expect only EAST 100. Under `segment IS NULL`, expect WEST 40 and NULL 25. Selecting just one of the two EAST segments must also give EAST 100.

An independent test evaluator reads the generated inputs directly. For each individual home row, enumerate the distinct dimension tuples it matches after filtering and contribute once to each group. Aggregate each branch separately and combine its groups with those of the other branches, treating NULL dimension values as equal. Compare the expected rows with the result of executing the compiled SQL on Trino. On a mismatch, record the seed, model, data, and query, then add the minimized case to the golden corpus.

### Performance Tests

Use an Ossie model over a subset of TPC-DS. Keep five baseline queries covering one fact, a two-hop path, two facts sharing a dimension, a selective filter on a fact, and dimensions only. Add a case grouping `store_sales.total` by both `item.i_category` and `customer.c_current_addr_sk` with `store_sales.ss_ticket_number < 1000`. It exercises two independent dimension lookups on one filtered fact. Give each query a hand-written SQL equivalent and check that both return the same rows.

In PR CI, run `EXPLAIN (TYPE DISTRIBUTED)` on the compiled SQL with a pinned Trino version, scale factor, table statistics, and session settings. Record the scan limit for each fact table and the expected join conditions for each case. Fail the check if the plan exceeds a scan limit or introduces an unexpected cross join or filter-only join on a large input.

For the two-hop sales-by-state case on Trino 478, require one `store_sales` scan and two left equi-joins. Run the same query with `--inner-join customer_to_customer_address` to exercise the general key relation. For that case, allow at most two `store_sales` scans and require an equi-join back to sales on the nullable `BIGINT` customer key. Compare each query with its own hand-written reference. Check the null-safe rejoin separately on a small key relation containing both NULL and zero. Each key must match its own group, and duplicate fact rows must contribute separately.

For Phase 1 acceptance, execute both SQL forms on the same stored TPC-DS data with the same resources and session settings. Compare median elapsed time over repeated runs and physical input bytes with per-query limits calibrated against the hand-written SQL. Keep the limits with the cases so changes to SQL generation can be measured again.

On Trino 478 with TPC-DS SF1, the general plan for the two independent lookups scanned `store_sales` twice. The null-safe join back to the fact table appeared as a `CrossJoin` followed by a filter under both automatic and disabled join reordering. Copying the fact predicate into the distinct-key scan applied it to both scans and retained the cross join. In the dimension-side rewrite, deduplicating each dimension's join key and grouping field yielded one fact scan and two left equi-joins. Require that plan shape for this case. Check both forms against the per-row evaluator on duplicate fact rows, duplicate dimension rows, NULLs, and unmatched keys before comparing elapsed time and bytes.

Earlier SF1 plans for the two-fact example scanned each fact four times when reading branches separately for keys and values. Combining the grouped branches with `UNION ALL` and `GROUP BY` reduced that count to two before dimension-side deduplication.

## Phase 2 Analytical Extensions

Each of these behaviors requires its name in the request's `extensions` array or a CLI `--extension` flag.

### Dimension Expressions

A Layer 3 dimension names a model field. The `dimension-expressions` extension lets a caller group by an expression over fields of one dataset. A dimension used by many queries belongs in the model as a field. [Layer 3 query parts](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#32-query-parts)

For example, `--extension dimension-expressions --dimensions "date_trunc('month', orders.order_date) AS order_month"` groups orders by month. In JSON the dimension object supplies `expression` and `alias` in place of `field`. The alias is required and names the output column. The referenced dataset determines reachability and join paths. The expression must be scalar and follows the [name resolution rules](#name-resolution) for query expressions. The compiler rejects aggregate and window calls.

### Window Metrics

The `window-metrics` extension evaluates model- or dataset-scoped metrics that use window functions. For example, `--extension window-metrics --metrics cumulative_sales --dimensions date_dim.d_date` requests a running total. Layer 3 defers windowed model-scoped metrics and lists result-level window functions as an extension. [Layer 3 metric components](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#52-metric-components) · [Layer 3 extension options](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#a1-layer-3-options)

For a metric such as `SUM(SUM(store_sales.sales_price)) OVER (ORDER BY date_dim.d_date ROWS UNBOUNDED PRECEDING)`, the binder passes the window's partition keys, sort keys, and frame to the planner. The compiler computes the inner aggregates as components, combines the branches, and then evaluates the window before the final sorting and pagination. The semantic plan records this window step for Explain.

- Every `PARTITION BY` expression must be a query dimension. `ORDER BY` can use query dimensions or aggregates at the query's grain, such as ranking brands by total sales within each store. A missing dimension gives `E_UNSUPPORTED_WINDOW`, naming the metric and the dimension to add.
- `ROWS` and `RANGE` frames with literal bounds are supported. `GROUPS` frames and bounds from parameters give `E_UNSUPPORTED_WINDOW`.
- Without a NULL placement, ascending window keys put NULLs last and descending keys put them first.
- When the result depends on the order of rows with equal keys, the compiler adds the remaining query dimensions to the window's `ORDER BY`, in request order. This applies to `ROWS` frames and to `ROW_NUMBER`, `NTILE`, `LAG`, `LEAD`, `FIRST_VALUE`, `LAST_VALUE`, and `NTH_VALUE`. It does not apply to `RANGE` frames or to `RANK`, `DENSE_RANK`, `PERCENT_RANK`, and `CUME_DIST`, which already give equal rows the same result.

**Window ordering.** A running total by date over rows grouped by date and store, with two stores selling 100 and 200 on the same day, could give either (100, 300) or (200, 300), and the answer could change between runs. Adding the remaining dimensions makes the result repeatable. Doing the same for `RANGE` frames would change their meaning, because a `RANGE` frame includes every row with the same key.

### Aggregates over Several Datasets

With `--extension multi-dataset-aggregates --metrics line_revenue`, a caller can request a model-scoped metric defined as `SUM(order_lines.quantity * products.price)`. Layer 3 defers aggregates whose arguments read several datasets. [Layer 3 metric components](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#52-metric-components)

Among the datasets its arguments read, exactly one must reach all the others. That dataset is the home. If none or more than one qualifies, the compiler reports `E_AMBIGUOUS_MEASURE_GRAIN`, naming the datasets. The other datasets join to the home like dimensions. Within each query group, each home row contributes once per distinct combination of joined argument values that this aggregate reads. An order line without a product still counts in the other metrics of the query.

If two components require different input rows per group, aggregate them separately, then [combine their grouped results](#metrics-from-several-datasets). For example, one order line of quantity 2 matches prices 10 and 20. The `line_revenue` component sees both prices and sums `2 * 10 + 2 * 20`. The `order_lines.total_quantity` metric, defined as `SUM(quantity)`, counts the original line once.

### Phase 2 Acceptance Cases

| Case | Expected result |
| --- | --- |
| Dimension expressions | With `dimension-expressions` enabled, `date_trunc('month', orders.order_date) AS order_month` groups by month. The output column metadata contains only the name `order_month`. |
| Dimension expression binding | With the extension enabled and an alias supplied, a scalar subquery gives `E_INVALID_QUERY`. A bare column or `orders.missing_field` gives `E_NAME_NOT_FOUND` at the dimension entry in both Compile and Explain. |
| Window metrics | With `window-metrics` enabled, group by date and store and request a running total ordered by date with `ROWS UNBOUNDED PRECEDING`. The result is repeatable. In the Java tree and CLI JSON, `WINDOW.specification` orders by date then store and preserves the frame. A `GROUPS` frame gives `E_UNSUPPORTED_WINDOW`. |
| Aggregates over several datasets | With `multi-dataset-aggregates` enabled, request `line_revenue` and `order_lines.total_quantity` together with no dimensions. One order line of quantity 2 matching prices 10 and 20 gives one row `(60, 2)`. A model with no unique home for `line_revenue` gives `E_AMBIGUOUS_MEASURE_GRAIN`. |
