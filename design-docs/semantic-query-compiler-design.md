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

Layer 3 defines the request, join and aggregation rules, and error codes. The compiler implements these rules and produces SQL for the target engine. Features beyond Layer 3, such as sorting and pagination, are labeled extensions that apply only when a request asks for them, as [Layer 3 §9](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#9-conformance) allows.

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
JOIN (
  SELECT DISTINCT "k"."customer_id", "customers"."region"
  FROM (SELECT DISTINCT "o_custkey" AS "customer_id" FROM "sales"."mart"."orders") AS "k"
  LEFT JOIN "sales"."mart"."customers" AS "customers"
    ON "k"."customer_id" = "customers"."customer_id"
) AS "r" ON "orders"."o_custkey" IS NOT DISTINCT FROM "r"."customer_id"
WHERE "orders"."amount" >= 100
GROUP BY "r"."region";
```

| region | total_revenue |
| --- | ---: |
| EAST | 300 |
| WEST | 300 |

The request names no join. The compiler finds the only path from `orders` to `customers`, joins it with `LEFT JOIN` so orders without a customer stay in a NULL group, and writes the join condition with the source column `o_custkey` behind the field `customer_id`. The filter applies before aggregation, so the order of 50 is excluded. The subquery `r` lists each customer key with its distinct regions, and each order joins it once, so an order is not counted twice when the customer table has two rows for its customer; see [Counting Each Row Once](#counting-each-row-once).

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
  JOIN (
    SELECT DISTINCT "k"."customer_id", "customers"."region"
    FROM (SELECT DISTINCT "o_custkey" AS "customer_id" FROM "sales"."mart"."orders") AS "k"
    LEFT JOIN "sales"."mart"."customers" AS "customers"
      ON "k"."customer_id" = "customers"."customer_id"
  ) AS "r" ON "orders"."o_custkey" IS NOT DISTINCT FROM "r"."customer_id"
  GROUP BY "r"."region"
),
"b_returns" AS (
  SELECT "r"."region", SUM("returns"."amount") AS "total_returns"
  FROM "sales"."mart"."returns" AS "returns"
  JOIN (
    SELECT DISTINCT "k"."customer_id", "customers"."region"
    FROM (SELECT DISTINCT "customer_id" FROM "sales"."mart"."returns") AS "k"
    LEFT JOIN "sales"."mart"."customers" AS "customers"
      ON "k"."customer_id" = "customers"."customer_id"
  ) AS "r" ON "returns"."customer_id" IS NOT DISTINCT FROM "r"."customer_id"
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

Callers can inspect the generated SQL or run it on their engine; execution and result handling remain the caller's responsibility.

## Query Contract

A query names dimensions, metrics, and an optional filter, as defined in [Layer 3 §3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#3-the-query). The caller never names a join. This section covers what a caller sends and what it gets back.

### Inputs and Outputs

Each compilation takes:

- **Semantic Model:** an [Ossie](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/spec.md) model.
- **Query:** the parts below, plus any [extensions](#extensions) the caller asks for.
- **Dialect:** the SQL dialect of the target engine. It also decides which model expressions are used and how query expressions are parsed.

It returns either:

- **SQL:** one statement, with query values written as literals and no session statements.
- **Diagnostics:** no SQL, and an error code with the related query parts, members, datasets, and relationships.

Structured results also identify the [compiler build and model's Ossie version](#public-interfaces). The same model, query, dialect, and compiler build always give the same SQL.

### Query Parts

| Argument | Value | Usage | Example |
| --- | --- | --- | --- |
| `--model` | Semantic Model file | Required | `sales-model.yaml` |
| `--dialect` | Target SQL dialect | Required | `trino` |
| `--dimensions` | Field `dataset.field`; optional `AS alias` | Repeatable | `customers.region` |
| `--metrics` | `dataset.metric` for a dataset-scoped metric, or the name of a model-scoped metric; optional `AS alias` | Repeatable | `orders.total_revenue` |
| `--filter` | Boolean expression over the fields of one dataset | Optional | `"orders.amount >= 100"` |

- A query needs at least one dimension or metric.
- A dimension must name a field, and a metric must name a metric.
- The filter runs on each row before aggregation ([Layer 3 §3.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#34-filter)). It therefore refers to fields, not output names, and cannot contain aggregates, metric references, or window functions; a condition on a metric's value would need `HAVING`, which this version does not offer. It reads one dataset, so the compiler can check that every metric reaches it; a [filter over several datasets](#filter-over-several-datasets) is an extension. A filter with no field references, such as `TRUE`, applies to every metric.
- Query expressions use the target dialect. [Function binding](#function-binding) identifies the calls that affect planning. The engine checks function availability and argument types when it runs the SQL.

The CLI can also read a query from a JSON file with `--query-file`. Pass the model and dialect as separate CLI arguments. The query follows the [Layer 3 JSON shape](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#37-illustrative-json-binding), with the extension fields added. Unknown fields and `null` values give `E_INVALID_QUERY`.

| Query field | Type | Description |
| --- | --- | --- |
| `dimensions` | array | Each entry is a field reference string, or an object with `field` or `expression`, and optional `alias` and `using` (array of relationship names). |
| `metrics` | array | Each entry is a metric reference string, or an object with `metric` and optional `alias`. |
| `filter` | string | Boolean expression. |
| `filterUsing` | array | Relationship names for the filter's path. |
| `innerJoin` | array | Relationships to join with `INNER JOIN`. |
| `orderBy` | array | Objects with `output`, optional `direction` (`ASC` or `DESC`), and optional `nulls` (`FIRST` or `LAST`). |
| `limit`, `offset` | integer | Nonnegative row count or number of rows to skip. Either activates the [pagination order](#pagination). |
| `extensions` | array | Names of requested behaviors, such as `cross-dataset-filter`. |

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

On successful compilation, `columns` describes these outputs in projection order. Each entry has the final output `name`. For a directly selected field or metric, `member` is its model reference before aliasing and `declaredType` is its Ossie `datatype` when declared. A dimension supplied as an expression has only `name`. Trino reports the actual SQL types in its [execution response](https://trino.io/docs/current/develop/client-protocol.html#important-queryresults-attributes).

**Design choice: report a collision, do not invent names.** The compiler reports a name collision instead of inventing a name such as `orders__total_amount`. Invented names change when the caller adds or removes a column, which breaks code that reads the result by name. An alias is stable, and [Layer 3 §3.3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#33-aliases-and-output-names) requires the error.

### Errors

The compiler uses the error codes of [Layer 3 §8](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#8-errors). When a query has several problems, it reports the first one in that list. The list checks the request first (codes 1–9), then the metric definitions (10–12), then paths (13–17). For example, a query whose model-scoped metric uses a field outside any aggregate, and whose dimension cannot be reached, reports `E_UNAGGREGATED_FINER_GRAIN_REFERENCE`, not `E_NO_PATH`.

Problems that Layer 3 does not cover use compiler codes. Each one has a fixed place in the same order:

| Code | Condition | Checked |
| --- | --- | --- |
| `E_UNSUPPORTED_DIALECT` | The compiler has no support for the requested dialect. | Before everything else |
| `E_INVALID_MODEL` | The model uses an unsupported standard field or value shape, or breaks an Ossie rule such as [Name Resolution](#name-resolution). | Before the query |
| `E_MISSING_EXPRESSION` | A model member used by the query has no expression for the dialect. | After Layer 3 codes 1–9 |
| `E_DUPLICATE_EXPRESSION` | A model member has more than one expression for the dialect. | After Layer 3 codes 1–9 |
| `E_INVALID_EXPRESSION` | A model or query expression cannot be parsed, or planning requires the kind of a function call that the compiler cannot classify. | After Layer 3 codes 1–9 |
| `E_PATH_SEARCH_LIMIT` | The operation needs more [relationship search work](#path-search) than its budget allows. The diagnostic identifies the home and target datasets of the interrupted search. | During path resolution, including discovery |
| `E_UNSUPPORTED_WINDOW` | A window metric uses a frame or input the [window extension](#evaluating-window-metrics) does not support, or a dataset-scoped metric uses a window function without that extension. | After Layer 3 code 17 |
| `E_SQL_GENERATION` | A valid plan cannot be written in the dialect. | Compile only, last |

### Extensions

Extensions answer queries that Layer 3 rejects or does not define. [Layer 3 §9](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#9-conformance) allows this only when the query asks for it explicitly. There are two kinds:

- **New arguments** exist only in this compiler, so using one is already an explicit request.
- **New behaviors** reuse Layer 3 syntax, such as a filter over two datasets. The query must also name them with `--extension`; otherwise the compiler raises the Layer 3 error.

The first four extensions below are new arguments; the last four are new behaviors.

#### Sorting

*Why:* Layer 3 leaves row order undefined ([§3.6](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#36-result)) and defers sorting to extensions ([§3.3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#33-aliases-and-output-names), [Appendix A.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#a1-layer-3-options)).

Orders the final rows by output names: `--order-by "total_revenue DESC"`, repeatable.

- NULLs sort as the largest value, so ascending keys put them last and descending keys put them first, unless the key specifies `NULLS FIRST` or `NULLS LAST`. The [SQL generator](#sql-generation) can add a sort key when the dialect lacks explicit NULL placement.
- **Ties:** when rows have the same sort values, such as EAST and WEST both with revenue 300, the compiler appends the remaining dimension outputs in request order, each ascending with NULLs last. The complete dimension tuple identifies a single result row.

Every key in the final `ORDER BY` must be orderable in the target engine. This includes explicit sort keys and dimensions added to break ties or to paginate. When only the engine knows a key's physical type, the compiler emits the full ordering and the engine checks the key during SQL analysis.

With neither sorting nor pagination, row order is undefined.

#### Pagination

*Why:* Layer 3 defers limits to extensions ([§3.3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#33-aliases-and-output-names), [Appendix A.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#a1-layer-3-options)).

`--offset` skips rows and `--limit` caps how many of the remaining rows to return. Both take nonnegative integers and either can appear on its own. When either is supplied without `--order-by`, the compiler orders by all projected dimensions in request order, ascending with NULLs last. Each of these dimensions must satisfy the [same type requirement as an explicit sort key](#sorting). For example, on the regions EAST, NORTH, and WEST, `--limit 1 --offset 1` returns NORTH. A metrics-only query has one row before pagination, so it needs no sort key. An offset of one skips that row.

#### Choosing a Path

*Why:* Layer 3 requires `E_AMBIGUOUS_PATH` when two paths reach the same dataset, even if one is shorter, and offers no way to pick one ([§4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#4-paths)).

`--dimensions "date_dim.month USING (orders_ship_date) AS ship_month"` groups orders by shipment month. The listed relationships must occur in order along the chosen path. With metrics, the dimension's list applies to every component home that needs a join to the target. A home at the target reads the field directly. In a [dimension-only query](#dimension-only-queries), first determine the unique anchor by reachability, then apply each joined dimension's own list to its path from that anchor. For each required join path, a supplied list must select exactly one route or the compiler reports `E_INVALID_QUERY`. `--filter-using` chooses a path for the filter by the same rule. An ambiguous path without a selector gives `E_AMBIGUOUS_PATH`.

#### Matched Rows Only

*Why:* the lowering always uses `LEFT JOIN` so that unmatched home rows form a NULL group ([§4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#4-paths), [§5.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#54-branches)); callers who want matched rows only need an opt-in.

Drops rows that have no match on a named relationship. That step becomes `INNER JOIN` in every branch that traverses it: with `--inner-join orders_to_customers`, orders without a customer are left out instead of forming a NULL row, while a returns branch is unchanged. Repeatable; `USING (<relationship>, ...)` picks which path to take, and `--inner-join` changes the join type on the chosen path. Without it: unmatched rows are kept.

#### Dimension Expressions

*Why:* a Layer 3 dimension names a model field ([§3.2](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#32-query-parts)); grouping by a computed expression is not part of the query.

Groups by an expression computed from the fields of one dataset: `--extension dimension-expressions --dimensions "date_trunc('month', orders.order_date) AS order_month"` groups by month when the model has only `order_date`. The expression needs an alias. A dimension that many queries use belongs in the model as a field; this extension is for one-off analysis. Without the flag: `E_NAME_NOT_FOUND`.

#### Filter over Several Datasets

*Why:* Layer 3 requires all filter fields to come from one dataset and raises `E_CROSS_DATASET_FILTER` otherwise ([§3.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#34-filter)).

Lets the filter read more than one dataset: `--extension cross-dataset-filter --filter "orders.status = 'COMPLETE' AND customers.segment = 'SMB'"` keeps completed orders of SMB customers. Every metric must reach every dataset the filter reads. The filter is then checked on each joined row. Without the flag: `E_CROSS_DATASET_FILTER`.

#### Window Metrics

*Why:* Layer 3 explicitly defers windowed model-scoped metrics as `E_DEFERRED_WINDOWED_METRIC` ([§5.2](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#52-metric-components)) and lists result-level window functions in [Appendix A.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#a1-layer-3-options).

Computes metrics that use window functions, such as a running total: `--extension window-metrics --metrics cumulative_sales --dimensions date_dim.d_date`. Without the flag: `E_DEFERRED_WINDOWED_METRIC` for a model-scoped metric, and `E_UNSUPPORTED_WINDOW` for a dataset-scoped one.

#### Aggregates over Several Datasets

*Why:* Layer 3 defers aggregate arguments that read several datasets as `E_AMBIGUOUS_MEASURE_GRAIN` ([§5.2](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#52-metric-components)).

Computes an aggregate whose argument reads several datasets, such as a metric `line_revenue` defined as `SUM(order_lines.quantity * products.price)`: `--extension multi-dataset-aggregates --metrics line_revenue`. Without the flag: `E_AMBIGUOUS_MEASURE_GRAIN`.

[Extension Semantics](#extension-semantics) describes how each extension changes the plan.

**Design choice: new behaviors require `--extension`.** A new behavior needs `--extension` because its syntax looks like an ordinary Layer 3 query. Without the flag, the same query could return a number here and an error on another Layer 3 engine, and the caller would not know that it relied on an extension.

### Compatibility

A query without extensions always has its Layer 3 meaning. A later release adds options only as new optional arguments. Existing queries keep their meaning, and an unknown argument gives `E_INVALID_QUERY` instead of being ignored. For example, letting each metric choose its own date path would be a new option on `--metrics`; queries without it would not change.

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

A metric decomposes into components. In core Layer 3, components with the same home dataset form one branch. The [Phase 2 cross-dataset aggregate](#evaluating-aggregates-over-several-datasets) can require separate branches on the same home.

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
- **Joins:** each step becomes a `LEFT JOIN`. A home row with no match stays in a NULL group. When two paths share their first steps, the compiler emits those joins once. For example, `customers.segment` and `regions.country` reach through `orders → customers` and `orders → customers → regions`; the branch emits `LEFT JOIN customers` once, not once per path.
- **Join conditions:** each relationship pairs its `from_columns` with its `to_columns` by position, and all pairs must match. These are field names; the compiler replaces each field with its expression, as in the `o_custkey` join of the [usage scenario](#usage-scenario).

`--inner-join <relationship>` changes that step to `INNER JOIN` in every branch that uses the relationship. Rows without a match drop out of those branches; branches that do not use it are unchanged. For example, take an order of 100 matching an EAST customer and an order of 50 with no customer. Revenue by region is EAST 100 and NULL 50; with `--inner-join orders_to_customers` it is EAST 100. If the query also has `returns.total_returns`, unmatched returns still form a NULL row.

**Design choice 1: only many-to-one steps.** A step from one side to many side repeats each home row once per match. Counting an order of 100 once for each of its two tags gives 200, which is a different question from total revenue. Layer 2 can express it; this compiler rejects it rather than guess.

**Design choice 2: no `RIGHT` or `FULL` joins.** The rows of a result come from the datasets of its metrics. A caller might want rows the metrics did not produce, such as every customer including those without orders. A `RIGHT JOIN` would let a dimension dataset add such rows, but the model can already express this: add a metric on `customers`, such as `customers.customer_count`, and its branch brings every customer into the result with NULL revenue. A query with only `customers.region` lists every region.

**Design choice 3: no extra join conditions in the query.** A condition added to `ON` changes which rows match but not which rows are kept. It would also apply only to callers who remember to send it. Put such a condition in the model. For "keep all orders, but take the region only from active customers", add a field on `customers` such as `active_region` with the expression `CASE WHEN status = 'ACTIVE' THEN region END`, or define a dataset over the active customers.

**Design choice 4: `INNER` applies to a relationship, not to a branch.** The caller names a relationship, so the choice means the same thing in every branch that uses it. The alternative, making every join `INNER`, would drop unmatched rows even in branches that never use the named relationship.

#### Path Search

For reachability, visit each reachable dataset once per home. For path selection, traverse forward relationships in model order and keep each path free of repeated datasets. With `USING`, count only paths containing the named relationships in order. A second matching path proves ambiguity. A search reporting zero or one match must establish that there are no further matches.

Each Compile, Explain, or discovery operation has one finite search budget across all homes and targets. Charge each relationship examined during reachability, path enumeration, and the incremental generation and checking of `USING` choices, including steps that are discarded. The next step beyond the budget gives `E_PATH_SEARCH_LIMIT` and discards the partial result. This covers searches that visit many branches before finding even one path. Set and document one default per compiler release using the [acceptance fixtures](#acceptance-tests), so every entry point applies the same budget.

A simple path through a model with N datasets has at most N − 1 steps. Phase 1 aggregation produces one branch per distinct component home. Additional limits on generated SQL bytes and elapsed time belong to the host's request policy.

### Counting Each Row Once

A model declares that each order matches at most one customer, but the data may not follow that rule. If the `customers` table has two rows for C1, both in EAST, a plain `LEFT JOIN` followed by `SUM` counts orders O1 and O2 twice. Layer 3 requires that each home row counts once in each group it matches after the filter, whether or not the data follows the declared cardinality ([§4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md?plain=1#L208), [§6 S2](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md?plain=1#L339)).

When a branch has joins, the compiler builds a **key relation**:

1. Take the distinct values of the home fields that the branch joins on, such as `orders.customer_id`.
2. Join those values along the branch's paths, apply any filter on the joined datasets, and keep the distinct combinations of join values and dimension values.
3. Join every home row to the key relation on the join values, with NULLs treated as equal. Apply a filter on the home dataset, then aggregate.

For example, a query asks for `orders.total_revenue` by `customers.region`. `orders` has O1 (C1, 100), O2 (C1, 250), and O3 (C2, 300). `customers` declares `id` unique but lists C1 twice in EAST; the data violates the declared cardinality. A plain `LEFT JOIN` pairs O1 and O2 with both C1 rows and returns 700 for EAST instead of 350. The branch becomes:

```sql
SELECT kr.region, SUM(o.amount) AS total_revenue
FROM orders o
JOIN (
    SELECT DISTINCT k.customer_id, c.region
    FROM (SELECT DISTINCT customer_id FROM orders) k
    LEFT JOIN customers c ON k.customer_id = c.id
) kr ON kr.customer_id IS NOT DISTINCT FROM o.customer_id
GROUP BY kr.region
```

The inner query produces one row each for (C1, EAST) and (C2, WEST). Every order matches its key-relation row exactly once, so EAST is 350 and WEST is 300.

Each home row meets each distinct dimension value once, so duplicate customer rows do not repeat an order, while two orders with the same values still count twice. If a filter reads both the home dataset and a joined dataset (an [extension](#filters)), step 1 also takes the home fields that the filter reads, and step 3 joins on them too. A branch without joins needs no key relation. [Usage Scenario](#usage-scenario) shows the SQL.

**Design choice 1: a key relation instead of `DISTINCT` on a primary key.** Selecting each order once by its primary key would need a key on every dataset with metrics. It would also merge two identical rows when the key does not hold. The key relation needs no key. It costs a second read of the home's join fields. A later release could skip it when the planner has [evidence for the cardinality of the path](#later), using the trusted-relationship extension suggested in [Layer 3 Appendix A.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#a1-layer-3-options).

**Design choice 2: do not trust declared cardinality.** The data may violate what the model declares. Without this check, a broken relationship returns a number that looks right but is not. Layer 3 requires a correct result or an error, never a silently wrong number.

### Metrics from Several Datasets

A query can mix metrics from datasets that have no relationship to each other but reach the same dimension dataset, such as `orders` and `returns` both reaching `customers` ([Layer 3 §5.2–§5.5](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#52-metric-components)).

**Components.** A dataset-scoped metric is one component on its dataset. In a model-scoped metric, each aggregate call is a component whose home is the one dataset its arguments read. The compiler rejects a model-scoped metric with:

- a field outside every aggregate, such as `SUM(orders.amount) * customers.rate`. A bare field has one value per row, but a metric must mean the same thing at any grouping, so only aggregates may carry it (`E_UNAGGREGATED_FINER_GRAIN_REFERENCE`);
- an aggregate that reads no dataset, such as `COUNT(*)`, an aggregate whose `FILTER` reads another dataset, or, without the [extension](#evaluating-aggregates-over-several-datasets), an aggregate that reads several datasets (`E_AMBIGUOUS_MEASURE_GRAIN`);
- a window function, without the [extension](#evaluating-window-metrics) (`E_DEFERRED_WINDOWED_METRIC`).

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

**Sorting and pagination.** Sorting, offset, and limit apply to the final rows, after branches are combined. The compiler writes the NULL placement and the tie-breaking dimensions into the SQL, so the order does not depend on engine defaults.

**Choosing a path.** Different homes can each have a unique route to the same dimension. In the usage scenario, orders and returns reach customers through their respective relationships and both work without a selector. When a choice is needed, the dimension takes one [shared `USING` list](#choosing-a-path). Per-metric selectors are a [later extension](#later).

**Matched rows only.** See [Following Relationships](#following-relationships).

**Dimension expressions.** A dimension can be an expression over the fields of one dataset, with an alias, such as `date_trunc('month', orders.order_date) AS order_month`. It belongs to that dataset for path and reachability rules. It cannot contain aggregates or window functions.

**Filter over several datasets.** See [Filters](#filters).

#### Evaluating Window Metrics

A window metric is a model-scoped metric that applies a window function to aggregates, such as a running total `SUM(SUM(store_sales.sales_price)) OVER (ORDER BY date_dim.d_date ROWS UNBOUNDED PRECEDING)`. The compiler:

1. computes the inner aggregates as components, and combines the branches;
2. runs the window over the combined rows, before sorting and pagination.

Rules:

- Every `PARTITION BY` expression must be a query dimension. `ORDER BY` can use query dimensions or aggregates at the query's grain, such as ranking brands by total sales within each store. A missing dimension gives `E_UNSUPPORTED_WINDOW`, naming the metric and the dimension to add.
- A dataset-scoped metric with a window function follows the same rules, and also needs the extension.
- `ROWS` and `RANGE` frames with literal bounds are supported. `GROUPS` frames and bounds from parameters give `E_UNSUPPORTED_WINDOW`.
- Without a NULL placement, ascending window keys put NULLs last and descending keys put them first.
- When the result depends on the order of rows with equal keys, the compiler adds the remaining query dimensions to the window's `ORDER BY`, in request order. This applies to `ROWS` frames and to `ROW_NUMBER`, `NTILE`, `LAG`, `LEAD`, `FIRST_VALUE`, `LAST_VALUE`, and `NTH_VALUE`. It does not apply to `RANGE` frames or to `RANK`, `DENSE_RANK`, `PERCENT_RANK`, and `CUME_DIST`, which already give equal rows the same result.

**Design choice: break ties in the window.** A running total by date over rows grouped by date and store, with two stores selling 100 and 200 on the same day, could give either (100, 300) or (200, 300), and the answer could change between runs. Adding the remaining dimensions makes the result repeatable. Doing the same for `RANGE` frames would change their meaning, because a `RANGE` frame includes every row with the same key.

#### Evaluating Aggregates over Several Datasets

With `--extension multi-dataset-aggregates`, a model-scoped aggregate may read several datasets, such as `SUM(order_lines.quantity * products.price)`. Among the datasets its arguments read, exactly one must reach all the others. That dataset is the home. If none or more than one qualifies, the compiler reports `E_AMBIGUOUS_MEASURE_GRAIN`, naming the datasets. The other datasets join to the home like dimensions. Within each query group, each home row contributes once per distinct combination of joined argument values that this aggregate reads. An order line without a product still counts in the other metrics of the query.

If two components require different input rows per group, aggregate them separately, then [combine their grouped results](#metrics-from-several-datasets). For example, one order line of quantity 2 matches prices 10 and 20. The `line_revenue` component sees both prices and sums `2 * 10 + 2 * 20`. The `order_lines.total_quantity` metric, defined as `SUM(quantity)`, counts the original line once.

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

In `OSSIE_SQL_2026`, a model-scoped metric can use `AGG(dataset.metric)` to evaluate a dataset-scoped metric as one component on its home dataset. Ossie reserves this meaning in the portable language. [Ossie measure evaluation](https://github.com/apache/ossie/blob/34e4d3752b8bc35cb5d6afbfa079bf89cffccb72/core-spec/expression_language.md#L279-L288) and [Layer 3 metric components](https://github.com/apache/ossie/blob/34e4d3752b8bc35cb5d6afbfa079bf89cffccb72/core-spec/wide_table_semantics.md#L223-L225).

Phase 1 binds the [selected target-dialect expression](#expression-selection). If a model-scoped metric's Trino expression uses `AGG(orders.total_revenue)` and `orders.total_revenue` names a metric, the compiler reports `E_INVALID_MODEL`, naming the containing metric and explaining that this reference must identify a field. A [native aggregate declaration](#function-binding) only classifies the function.

In a caller's filter or an enabled dimension expression, a subquery anywhere in the parsed expression gives `E_INVALID_QUERY`. Before expanding model fields, the binder resolves each free column reference as a declared `dataset.field`. A bare column, a source-qualified name such as `sales.mart.orders.amount`, or an unknown field gives `E_NAME_NOT_FOUND` with the reference and its query location. A recognized metric in a filter gives `E_AGGREGATE_IN_WHERE`. Function names, type names, and locally bound lambda parameters have their SQL meaning. For example, `x` in `any_match(orders.amounts, x -> x > 0)` is a lambda parameter. A constant filter such as `TRUE` needs no field lookup.

When it writes SQL, the compiler replaces each field with its expression and each `source.column` with the column. A model that breaks these rules, for example a model-scoped metric written `SUM(amount)`, gives `E_INVALID_MODEL` naming the metric and the reference ([Ossie name resolution](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/spec.md#name-resolution)).

### Expression Selection

Each field and metric the query uses must have exactly one expression in its `dialects` list for the target dialect. Dialect names ignore case. This includes fields used in join conditions and in the filter. Members the query does not use are not parsed.

| Matching expressions | Result |
| --- | --- |
| One | Use it. |
| None | `E_MISSING_EXPRESSION`, naming the member and the dialects it has. |
| More than one | `E_DUPLICATE_EXPRESSION`. |

`ANSI_SQL` is not a fallback for other dialects. The top-level `sql` expression is written in Ossie's portable `OSSIE_SQL_2026`. Phase 1 compiles only the target-dialect entry.

**Design choice: compile only target-dialect expressions for now.**

- **Production models target known engines**, so each expression can be written in that engine's dialect; the compiler does not need a portable form yet.
- **`OSSIE_SQL_2026` is still changing.** In the last month Ossie changed how `NOT a = b` parses ([#614](https://github.com/apache/ossie/pull/614)), set the default NULL order in window functions ([#587](https://github.com/apache/ossie/pull/587)), fixed `ROUND` and `/` ([#687](https://github.com/apache/ossie/pull/687)), and added its first formal grammar ([#657](https://github.com/apache/ossie/pull/657)).
- **Some required functions still differ across engines.** The [expression language](https://github.com/apache/ossie/blob/2692b1cc4708fdcf6a91e597ca928a9bc9d0da60/core-spec/expression_language.md?plain=1#L340-L344) lists `DAYOFWEEK` but does not say how days are numbered, and for a Sunday Trino returns 7 while Spark returns 1. Translating such expressions could return numbers the model author did not expect.

[Layer 3 §1.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#14-scope) states conformance for `OSSIE_SQL_2026` expressions, so this version's Layer 3 behavior applies to models that supply an expression for the target dialect. Compiling `OSSIE_SQL_2026` is listed under [Later](#later).

### Function Binding

The binder gives the planner the resolved model fields and the datasets each expression reads. For a model-scoped metric, the binding result has three further parts.

- Each aggregate component with its bound arguments, home dataset, and any `DISTINCT` or `FILTER` modifier.
- Each window call with its `OVER` clause, including partition keys, sort keys, and frame when present. The planner uses this information to enforce the [window rules](#evaluating-window-metrics).
- The final calculation with references to the component results in place of the aggregate calls. This preserves the operators and their operand order when branches are combined.

For example, binding the net sales metric `SUM(orders.amount) - SUM(returns.amount)` yields one sum on `orders`, one on `returns`, and a final expression that subtracts the returns component from the orders component. A dataset-scoped metric stays one component on its own dataset. The target engine supplies each component's [value on empty input](#metrics-from-several-datasets).

Phase 1 uses Calcite `SqlNode` trees internally for native expressions and SQL rendering. The binder interprets parser-specific calls and supplies the planner with the same information for each dialect. A future `OSSIE_SQL_2026` parser can use this contract as well.

The binder recognizes Calcite's known operators and supported dialect built-ins, including Trino's `count_if` and `approx_percentile`. The model can declare additional aggregate names by dialect in its model-level `GRAVITINO` vendor entry. Each name refers to a function the target engine already implements.

In an Ossie 0.2 model, `custom_extensions` carries the declaration for Trino's `geometric_mean` in a string-valued `data` field. [Ossie 0.2 custom extensions](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/spec.md#custom-extensions)

```yaml
version: 0.2.0.dev0
custom_extensions:
  - vendor_name: GRAVITINO
    data: '{"aggregate_functions":{"TRINO":["geometric_mean"]}}'
```

An Ossie 0.3 model expresses the same declaration in an object under `nonportable_extensions`. [Ossie 0.3 non-portable extensions](https://github.com/apache/ossie/blob/34e4d3752b8bc35cb5d6afbfa079bf89cffccb72/core-spec/spec.md#non-portable-extensions)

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

The compiler renders table and view identifiers as declared in the model. For example, `sales.mart.orders` becomes `"sales"."mart"."orders"` on Trino. For an inline query source, the compiler parses the query in the target dialect and emits it as a derived table, preserving the names of the tables it reads.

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
2. **Bind the model members** used by the query. Select and parse their target-dialect expressions, resolve references, and pass the metric components and final calculation to the planner (codes 10–12). See [Function Binding](#function-binding).
3. **Plan:** find paths and check reachability (codes 13–17), group components into branches, add the key relations, and plan the combination, window, sorting, and pagination steps.
4. **Lower the semantic plan** to relational operations over bound inputs, including measure evaluation for each group.
5. **Generate SQL** from those operations and render one statement in the target dialect.

Each step stops at the first error, so the error order of [Errors](#errors) follows from the order of the steps.

### Semantic IR and Explain

The Semantic IR records the Layer 3 planner's decisions in model terms. For each branch it records the home dataset, the joins with their relationship and join type, the key relation, the filter, and the components. It also records the combination, the metric expressions computed from components, and the window, sorting, and pagination steps.

Explain returns the Semantic IR as a tree that uses model names. For the second query of the [usage scenario](#usage-scenario):

```text
Combine on customers.region
├─ Branch orders
│    Join orders_to_customers (LEFT) to customers
│    Key relation on orders.customer_id
│    Aggregate orders.total_revenue
└─ Branch returns
     Join returns_to_customers (LEFT) to customers
     Key relation on returns.customer_id
     Aggregate returns.total_returns
Output region, total_revenue, total_returns
```

Explain stops before SQL generation. A successful Explain means the query and model are valid for the dialect; compilation can still fail with `E_SQL_GENERATION`.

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
| NULL-safe equality | Use the dialect's comparison for nullable join keys, such as `IS NOT DISTINCT FROM` on Trino or `<=>` on Spark. Two NULL keys match. A NULL key and a non-NULL key do not match. |
| Explicit NULL ordering | For `k ASC NULLS LAST`, a dialect without explicit NULL placement can sort by `CASE WHEN k IS NULL THEN 1 ELSE 0 END, k ASC`. |
| Aggregate `FILTER` | For `SUM(x) FILTER (WHERE p)`, `SUM(CASE WHEN p THEN x END)` preserves the result, including NULL when no row passes. The same substitution adds a NULL element to `array_agg(x)` for each excluded row. Rewriting a model-declared aggregate requires an equivalent rule for that function. |

Query values are rendered as literals through the dialect, never by joining strings. Filters, aggregates, the combination, and the final projection stay at the stages the plan defines.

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
    ├── planning/        # Paths, branches, key relations, combination
    ├── ir/              # Layer 3 semantic plan, relational operations, and Explain
    └── sql/             # Dialect interface and Calcite rendering
        └── trino/       # Trino dialect
```

- The `api` package is the only public package. It defines the compiler's model, query, and result types. Calcite types and compiler-provided dialects stay internal. A public dialect SPI can be added later.
- The caller supplies the model in memory. Compilation performs no file or network I/O.

## Compiler Interfaces

### Public Interfaces

```java
public interface SemanticQueryCompiler {
    Result<String> compile(OssieModel model, SemanticQuery query, String dialect);

    Result<Explanation> explain(OssieModel model, SemanticQuery query, String dialect);

    Result<List<DimensionCandidate>> listDimensions(OssieModel model, List<String> metrics);

    Result<List<DimensionCandidate>> listDimensions(OssieModel model, String metric);

    List<String> listDialects();
}
```

- `OssieModel` carries the declared Ossie version, datasets, fields, metrics, relationships, and metadata used in binding and discovery. A named source identifies a table or view. An inline source carries the SQL query that defines the dataset.
- `SemanticQuery` holds the dimensions (reference or expression, alias, `USING` relationships), metrics (reference, alias), filter, filter `USING` relationships, `INNER JOIN` relationships, sort keys, limit, offset, and requested extensions.
- `Result<T>` holds either a value or diagnostics, never both. A diagnostic has a code, a message, and the related query parts and model members.
- `getMetadata()` exposes `compilerVersion`, which identifies the compiler build, and `ossieVersion`, which is the input model's declared `version` when available. Successful compilation also includes the [output columns](#results) in this metadata. `getValue()` on a successful `Result<String>` returns the SQL string. A future feature with a nonfatal warning can add an optional `warnings` field.
- None of the operations runs SQL or needs an engine connection.

### Dimension Discovery

`listDimensions(model, metrics)` returns fields that can group all the requested metrics together. The single-metric overload delegates to the same operation. The list must be nonempty (`E_INVALID_QUERY`). Repeating a metric has no effect. An unknown metric fails the request with `E_NAME_NOT_FOUND`.

1. Resolve each metric's component homes using the same binding as compilation. A binding error on a requested metric fails discovery. Discovery has no dialect argument, so the supported dialect expressions of each metric must agree on its homes.
2. Intersect the datasets reachable from every distinct home by forward relationships. A home reaches itself. When each home has a unique route to a dataset, no `USING` selector is needed even if the routes have different relationship names.
3. Where a home has alternative routes, compute the choices for `paths`. For one joining home, each choice is a full path. For several, each choice is a `USING` list that selects exactly one route from each joining home. Keep one representative per distinct selectable combination, in model order. Omit the dataset if no shared list works. Finding these choices uses the same [path search budget](#path-search).
4. In Phase 1, omit any candidate field whose Trino expression fails to bind under the [same rules as compilation](#expression-selection). Check the fields on both sides of every join along the unique routes or the routes selected by each `USING` choice. Return the field only if all keys bind for every home, either on the unique routes or with a shared choice. Return only usable choices and keep the selector even when just one choice survives.

Return each field once in model order, with its dataset and field metadata. An empty intersection is a successful empty list. In the [usage scenario](#usage-scenario), `orders.total_revenue` alone can group by `orders.amount` or `customers.region`. Adding `returns.total_returns` keeps `customers.region` and excludes `orders.amount`.

### CLI

The `semantic-query-compiler` command exposes three query operations.

- `compile`: write only the SQL string to standard output.
- `explain`: write the Explain tree to standard output.
- `dimensions --model sales-model.yaml --metric orders.total_revenue --metric returns.total_returns` lists shared dimensions. Supply `--metric` once per metric.

`compile` and `explain` accept the flags in [Query Parts](#query-parts) and [Extensions](#extensions), or a JSON query file. For example, run `semantic-query-compiler compile --model sales-model.yaml --dialect trino --query-file query.json` with the JSON query above. On failure, the command writes diagnostics to standard error and exits with a nonzero code.

The CLI reads the Ossie YAML file directly into `OssieModel` for all three commands. It ships as an executable JAR with its dependencies and a launcher script, and runs with just a JVM.

## Alternatives Considered

### Libraries for Parsing and SQL Generation

| Option | What it offers | Decision |
| --- | --- | --- |
| Apache Calcite | Java [expression parser](https://calcite.apache.org/javadocAggregate/org/apache/calcite/sql/parser/SqlParser.html), [SQL tree](https://calcite.apache.org/javadocAggregate/org/apache/calcite/sql/SqlNode.html), and [dialect rendering](https://calcite.apache.org/javadocAggregate/org/apache/calcite/sql/SqlDialect.html). | Chosen. Parsing and rendering run in the JVM. A dialect renderer does not cover the full grammar of its engine, so parsing and rendering are tested separately for each dialect. |
| [`io.trino:trino-parser`](https://github.com/trinodb/trino/tree/435/core/trino-parser) | Parses and formats Trino expressions using Trino's own syntax tree. | Use it as a reference in [Trino Expression Tests](#trino-expression-tests). The compiler library targets Java 8 and uses Calcite's `SqlNode` for parsing and rendering. [Trino parser 435 targets Java 17](https://github.com/trinodb/trino/blob/435/pom.xml#L140). |
| JSqlParser | Java [parser, tree visitors, and deparser](https://jsqlparser.github.io/JSqlParser/usage.html). | Not chosen. It would work, but its parsing and SQL output still need checking per engine, and it has no dialect rendering comparable to Calcite's. |
| SQLGlot | Python [parser, transpiler, and SQL generator](https://sqlglot.com/sqlglot.html). | Not chosen. Using it from the JVM library would add a Python runtime. |

In a six-expression comparison on Trino 478, the Trino 435 parser and formatter preserved the values and SQL types of all six inputs. Calcite 1.40.0 with the compiler's Trino parser configuration matched four inputs and rejected `AT TIME ZONE` and a standalone `ROW(1, 'a')` during parsing.

### Complete Semantic Layers

[MetricFlow](https://docs.getdbt.com/docs/build/join-logic) plans joins from entities, but it runs in [Python](https://github.com/dbt-labs/metricflow/blob/fe4b8c1ccb72a8ca77494b345777eff20a714119/pyproject.toml) and uses its own model and query formats. [Cube](https://github.com/cube-js/cube/blob/d5a2ad9bc7d99c4dd526e4ef79c7a275074330f1/docs-mintlify/reference/core-data-apis/rest-api/reference.mdx#L129-L172) generates SQL through a service API, which adds a service dependency. Neither reads Ossie models or follows Layer 3, so either would need a translation layer for models and queries. Their join rules and query formats ([MetricFlow](https://docs.getdbt.com/docs/build/metricflow-commands), [Cube](https://docs.cube.dev/reference/core-data-apis/rest-api/query-format)) were useful references for this design.

## Task Breakdown

### Phase 1: Layer 3 Compiler

- [ ] Add the compiler library with the public API, query objects, `Result` with its metadata, and diagnostics.
- [ ] Implement query validation and the error order of [Errors](#errors).
- [ ] Implement [Model Binding](#model-binding), including name resolution, keys and relationship columns as fields, dataset-scoped metrics, expression selection, function binding, and query sources.
- [ ] Implement reachability, bounded path search, `USING`, and `--inner-join`.
- [ ] Implement branch planning, key relations, branch combination, and dimension-only queries.
- [ ] Implement sorting, pagination, and filters over several datasets.
- [ ] Implement the dialect interface, Calcite rendering, and the Trino dialect; add the Spark test dialect.
- [ ] Implement Explain and dimension discovery across the requested metrics.
- [ ] Package the standalone CLI with its Ossie YAML reader, executable JAR, and launcher.
- [ ] Add the golden corpus and differential tests in [Acceptance Tests](#acceptance-tests), generate the rule coverage index in CI, and run the result checks on Trino.
- [ ] Run the TPC-DS plan checks and execution benchmark in [Performance Tests](#performance-tests).
- [ ] Write the user documentation.

### Phase 2: Analytical Extensions

- [ ] Dimension expressions.
- [ ] Window metrics.
- [ ] Aggregates over several datasets.

### Later

- [ ] Compile `OSSIE_SQL_2026` expressions once their semantics are settled, including `AGG(dataset.metric)` references in model-scoped metrics.
- [ ] Per-metric paths and filters.
- [ ] Layer 2 queries: SQL over the model, `HAVING`, and one-to-many paths.
- [ ] More dialects, such as Spark.
- [ ] Use verified relationship cardinality to skip redundant key relations during planning.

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

For shared cases, the model supplies equivalent expressions for each target dialect. Run each compile and Explain case through the Java API and the packaged CLI with the same model, query, dialect, and compiler build. This includes inline query sources. Compare each returned SQL string byte for byte with `expected/<dialect>.sql`. For Explain, compare the logical nodes, model names, and inputs with the tree in `expected/plan.json`. Refresh snapshots explicitly and review their diffs with the compiler change.

Execute the SQL from each successful compilation on a pinned version of each target engine. For the volatile-filter case below, check the counts in every returned row because the set of regions can vary. For all other successful cases, compare the rows with the same independently specified values in `expected/result.csv`. Preserve column order, NULLs, and duplicate rows. Compare row order for sorted and paginated queries. For a failure, compare the diagnostic code with the code in `expected/error.json` for that operation, including which error takes precedence when several apply. Phase 1 runs the production suite on Trino.

| Case | Expected result |
| --- | --- |
| [Layer 3 Appendix B](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#appendix-b-worked-examples-non-normative) examples | Each returns the rows or error that the appendix states. |
| Usage scenario | Revenue by region with the filter returns EAST 300 and WEST 300; revenue and returns return EAST 350/25, WEST 300/NULL, NORTH NULL/10. |
| Duplicate dimension rows | With two EAST rows for C1, EAST revenue stays 350. With one EAST and one WEST row for C1, O1 and O2 count in both regions. Two identical orders without a primary key count twice. |
| Unmatched rows and `INNER` | An order of 100 with an EAST customer and one of 50 without a customer give EAST 100 and NULL 50; with `--inner-join orders_to_customers`, EAST 100; unmatched returns still form a NULL row. |
| NULL groups across branches | An order and a return that both have no customer give one row with a NULL region and both values, not two NULL rows and not lost values. |
| Paths | Order date and ship date to `date_dim` give `E_AMBIGUOUS_PATH`; with `USING (orders_ship_date)`, an order placed in January and shipped in February counts in February. A reverse-only dimension gives `E_NO_PATH`. |
| Path search | With three routes in declaration order and a selector matching only the third, Compile and Explain select that route. With a one-step test budget, a two-hop chain gives `E_PATH_SEARCH_LIMIT` in Compile, Explain, and discovery, with no SQL, Explain tree, or partial dimension list. With enough budget, all three succeed. |
| Several datasets | With the [Trino expression for `revenue_per_customer`](#metrics-from-several-datasets), return one row with 162.5, matching the [expected result for Ossie case a08](https://github.com/apache/ossie/blob/3719487ff2744b207d0cc9bed66f5406f410dc3d/compliance/wide_table/cases/a08_model_metric_components/expected.txt#L21-L23). Unconnected metrics without dimensions return one row. |
| Missing branch and NULL component | With no WEST returns, `COUNT(*)` is 0, `SUM(amount)` is NULL, and `NULLIF(COUNT(*), 1)` is 0. With one EAST return, the last expression is NULL. Two returns in the NULL region give that group a count of 2. |
| Volatile filter across branches | Give each region one order and leave returns empty. Request order and return counts by region with `rand() < 0.5`. Every returned region has one order and zero returns. The Trino SQL snapshot references each grouped branch once during combination. |
| Metrics only, empty input | A query with only `orders.total_revenue` and a filter that matches no rows returns one row with NULL; `orders.order_count` returns 0. |
| Dimension-only queries | A query with only `customers.region` returns EAST, WEST, and NORTH, including regions without orders. Two datasets that cannot anchor all dimensions give `E_NO_ANCHOR`; two candidate anchors give `E_AMBIGUOUS_PATH`. |
| Dimension-only path selection | Order O1 has a January order date and a February ship date, both linked to `date_dim`. Select `orders.order_id` and `date_dim.month USING (orders_ship_date) AS ship_month` with no metrics. Explain shows `orders_ship_date` from the `orders` anchor, and executing the compiled SQL returns `(O1, February)`. Omitting `USING` gives `E_AMBIGUOUS_PATH` in both Compile and Explain. |
| Discovery | Through both the Java API and the CLI, `orders.total_revenue` alone returns the fields of `orders` and `customers`. Adding `returns.total_returns` returns only the fields of `customers`, with no selector needed. Repeating either metric gives the same list. Disconnected metrics give an empty list. An empty request gives `E_INVALID_QUERY`. An unknown metric fails the whole request with `E_NAME_NOT_FOUND`. |
| Discovery expression binding | For `orders.total_revenue` and `returns.total_returns`, return `customers.region` when its field and both customer joins bind on Trino. Omit `customers.tier` if it has only a Spark expression. Explicitly selecting `customers.tier` in a Trino query gives `E_MISSING_EXPRESSION`. |
| Discovery with path choices | With one home and two date relationships, return both paths. If two homes reach a common dataset whose `placed_on` and `shipped_on` relationships lead to `date_dim`, return `["placed_on"]` and `["shipped_on"]`. Each choice must compile with both metrics. If only the source key for `shipped_on` lacks a Trino expression, return only `["placed_on"]`, which still compiles with both metrics. If each home instead has its own two direct relationships to `date_dim`, omit the date fields. |
| Errors | Each Layer 3 and compiler code has a case, and queries with two problems report the first in order. |
| Production dialects | Phase 1 `listDialects()` lists Trino alone. Both `compile` and `explain` return `E_UNSUPPORTED_DIALECT` when asked for Spark. |
| Sorting and pagination | With region values EAST, NORTH, WEST, and NULL, `--limit 2` returns EAST and NORTH. Adding `--offset 2`, or using that offset alone, returns WEST and NULL. Sorting the two regions tied at revenue 300 by revenue descending gives EAST then WEST. A metrics-only query with limit zero or offset one returns no rows. |
| Non-orderable sort key | Give the source column `tags` the Trino type `MAP(VARCHAR, VARCHAR)` and omit its model `datatype`. Grouping by `tags` returns 100 in revenue for each of `{"channel":"web"}` and `{"channel":"store"}`. Adding `--limit 1` orders by `tags`. Adding `--order-by "revenue DESC"` to the original query orders by revenue and then by `tags`. Both requests compile, and Trino reports `TYPE_MISMATCH` for `tags` when it analyzes each statement. |
| Dialect rewrites | With native NULL ordering disabled in a test adapter, ascending NULLs-last order matches the native result. With aggregate `FILTER` disabled, filtered `SUM` still returns the reference value. A filtered `array_agg` with no equivalent rewrite gives `E_SQL_GENERATION` during compilation. |
| Model binding | A join uses `o_custkey` for the field `customer_id`; composite keys compare every column; a member without a Trino expression gives `E_MISSING_EXPRESSION`. |
| Model metric references | Give `revenue_per_customer` only the portable expression `CAST(AGG(orders.total_revenue) AS DOUBLE) / COUNT(DISTINCT customers.customer_id)`. On Trino, Compile and Explain give `E_MISSING_EXPRESSION`. Adding the [Trino expression over fields](#metrics-from-several-datasets) yields 162.5 on the same four-customer data. Replacing that Trino expression with the portable formula gives `E_INVALID_MODEL` in Compile and Explain, identifying `orders.total_revenue` as a metric where `revenue_per_customer` requires a field. |
| Compilation metadata | For `customers.region AS area` and `orders.total_revenue` in the usage scenario, `columns` lists `area` with member `customers.region` and declared type `String`, then `total_revenue` with member `orders.total_revenue` and no declared type. The versions match the compiler build and model document. CLI standard output matches the SQL snapshot. |
| Source names | Given a model declaring `sales.mart.orders`, both the Java API and the CLI generate SQL that references `"sales"."mart"."orders"` on Trino. |
| Ossie document version | Changing only `version` to a newer label with compatible field semantics produces identical SQL. Adding an unknown property `foo` to the first dataset gives `E_INVALID_MODEL` at `$.datasets[0].foo`. |
| Inline query source | The Java API and CLI compile `SELECT * FROM sales.mart.orders` as a derived table. Executing the SQL returns the same rows as the case that references `sales.mart.orders` by name. |
| Net sales | For the [net sales expression](#function-binding), Explain shows an `orders` sum and a `returns` sum. With order amounts of 100 and 50 and a return of 20, the compiled query returns 130. |
| Built-in aggregates | `count_if(orders.amount > 0)` and `approx_percentile(orders.amount, 0.95)`, each added to `SUM(returns.amount)`, produce separate orders and returns components. |
| Model-declared aggregate | The [function binding example](#function-binding) returns 11 for two orders of 1.0 and returns of 3 and 7. Explain shows the two homes and discovery lists their shared dimensions. Using the declared aggregate in a row filter gives `E_AGGREGATE_IN_WHERE`. With the name declared only for another dialect, an otherwise unrecognized Trino call gives `E_INVALID_EXPRESSION` naming `geometric_mean`. |
| Aggregate declaration formats | Compile the model-declared aggregate through the Java API and the CLI with equivalent Ossie 0.2 and 0.3 models. Both formats produce identical Trino SQL. A model document containing both extension fields gives `E_INVALID_MODEL`. |
| Filter over several datasets | With `--extension cross-dataset-filter`, `orders.status = 'COMPLETE' AND customers.segment = 'SMB'` filters each joined row in every branch; without it, `E_CROSS_DATASET_FILTER`. |
| Query expression binding | Compile and Explain accept the filter `TRUE`. In a filter, a scalar subquery gives `E_INVALID_QUERY`, while `amount > 0` and `orders.missing_field > 0` give `E_NAME_NOT_FOUND` at the reference. A filter on `orders.total_revenue > 0` gives `E_AGGREGATE_IN_WHERE`. Each failure identifies the filter and returns no SQL. |
| Dimension expressions (Phase 2) | With `--extension dimension-expressions`, `date_trunc('month', orders.order_date) AS order_month` groups by month and its column metadata contains only the name `order_month`. Without the extension, the query gives `E_NAME_NOT_FOUND`. |
| Dimension expression binding (Phase 2) | With the extension enabled and an alias supplied, a scalar subquery gives `E_INVALID_QUERY`. Expressions using a bare column or `orders.missing_field` give `E_NAME_NOT_FOUND` at the dimension entry in both Compile and Explain. |
| Window metrics (Phase 2) | A running total by date and store gives the same result on every run; a `GROUPS` frame gives `E_UNSUPPORTED_WINDOW`; without the extension, `E_DEFERRED_WINDOWED_METRIC`. |
| Aggregates over several datasets (Phase 2) | With `--extension multi-dataset-aggregates`, request `line_revenue` and `order_lines.total_quantity` together, with no dimensions. One order line of quantity 2 matching prices 10 and 20 gives a single row `(60, 2)`. Omitting the extension or using a model with no unique home for `line_revenue` gives `E_AMBIGUOUS_MEASURE_GRAIN`. |

### Trino Expression Tests

The Phase 1 golden corpus covers an `ARRAY` constructor, a standalone `ROW(1, 'a')` field expression, `TRY_CAST` on invalid input, `AT TIME ZONE` across midnight, a metric with `SUM(...) FILTER (WHERE ...)`, and a query filter such as `any_match(orders.amounts, x -> x > 0)`. Give the fixture a field named `x` to check that the lambda parameter keeps its local meaning during field binding.

For each case, execute a hand-written reference query containing the original expression and the SQL produced by the compiler on the same Trino version with the same data and session settings. Phase 1 requires matching result values, SQL types, and NULLs for all six forms.

### Differential Tests

Phase 1 runs a bounded set of fixed seeds in CI. Generate small models, data, and queries with one or two fact branches, paths of up to two forward steps, simple filters, and `SUM` or `COUNT`. Include duplicate dimension keys, repeated home rows, missing matches, and NULLs.

An independent test evaluator reads the generated inputs directly. For each individual home row, enumerate the distinct dimension tuples it matches after filtering and contribute once to each group. Aggregate each branch separately and combine its groups with those of the other branches, treating NULL dimension values as equal. Compare the expected rows with the result of executing the compiled SQL on Trino. On a mismatch, record the seed, model, data, and query, then add the minimized case to the golden corpus.

### Performance Tests

Use an Ossie model over a subset of TPC-DS for five fixed queries covering one fact, a two-hop path, two facts sharing a dimension, a selective filter on a fact, and dimensions only. Give each query a hand-written SQL equivalent and check that both return the same rows.

In PR CI, run `EXPLAIN (TYPE DISTRIBUTED)` on the compiled SQL with a pinned Trino version, scale factor, table statistics, and session settings. Record the scan limit for each fact table and the expected join conditions for each case. Fail the check if the plan exceeds a scan limit or introduces an unexpected cross join or filter-only join on a large input.

For Phase 1 acceptance, execute both SQL forms on the same stored TPC-DS data with the same resources and session settings. Compare median elapsed time over repeated runs and physical input bytes with per-query limits calibrated against the hand-written SQL. Keep the limits with the cases so changes to SQL generation can be measured again.

On Trino 478 with TPC-DS SF1, reading the two-fact example's branches separately for keys and values produced four scan nodes per fact. The `UNION ALL` and `GROUP BY` plan used in the example reduced this to two. In the single-hop filtered example, deduplicating the join key and grouping field on the dimension side reduced fact scan nodes from two to one. Include the dimension-side rewrite and pushing a deterministic fact filter into the key relation in the benchmark. Check each candidate against the same correctness cases before comparing execution cost.
