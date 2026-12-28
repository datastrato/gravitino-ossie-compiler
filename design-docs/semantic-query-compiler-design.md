<!--
  Copyright 2026 Datastrato Inc.
-->

# Design: Semantic Query Compiler

*Status: Phase 1 is implemented. This document records how the compiler plans queries and why. For the CLI, query format, Java API and error codes, see the [reference](../docs/reference.md).*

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

The generated SQL has this shape, simplified for reading:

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

The generated SQL has this shape, simplified for reading:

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

A query names dimensions, metrics, and an optional filter, as defined in [Layer 3 §3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#3-the-query). The caller never names a join. On success, the compiler returns one SQL statement with query values rendered as literals and a description of its output columns. On failure, it returns diagnostics and no SQL. The [reference](../docs/reference.md) lists the query fields, options, and error codes.

Successful compilations of the same model and query with the same dialect and compiler build produce identical SQL at any sufficient [path-search limit](#path-search).

### Execution Permissions

For a filter or a [dimension expression](../docs/reference.md#extensions) supplied by a user or agent, the compiler checks expression syntax, model references, and the [function kinds required for planning](#function-binding). For example, `LOWER(customers.region) = 'east'` is a valid filter. Using `SUM(orders.amount) > 0` as a filter gives `E_AGGREGATE_IN_WHERE`.

The calling application decides whether to submit the SQL and chooses the execution identity. If it restricts which functions a user or agent may submit, it enforces that allowlist before execution. Function classification in the compiler serves query planning only. The engine enforces its configured data and function permissions and resource limits. For the region filter, it checks whether the execution identity can read the underlying customer data. [Trino access control](https://github.com/trinodb/trino/blob/478/docs/src/main/sphinx/security/file-system-access-control.md) · [Trino resource groups](https://github.com/trinodb/trino/blob/478/docs/src/main/sphinx/admin/resource-groups.md)

### Output Names

**Design choice: report a collision, do not invent names.** The compiler reports a name collision instead of inventing a name such as `orders__total_amount`. Invented names change when the caller adds or removes a column, which breaks code that reads the result by name. An alias is stable, and [Layer 3 §3.3](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#33-aliases-and-output-names) requires the error.

### Errors

The compiler uses the error codes of [Layer 3 §8](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#8-errors). When a query has several problems, it reports the first one in that list. The list checks the request first (codes 1–9), then the metric definitions (10–12), then paths (13–17). For example, a query whose model-scoped metric uses a field outside any aggregate, and whose dimension cannot be reached, reports `E_UNAGGREGATED_FINER_GRAIN_REFERENCE`, not `E_NO_PATH`.

The compiler adds its own codes for model loading, dialects, member expressions, path search, and SQL generation. Expression checks on the members a query uses run after Layer 3 checks 1–9 and before checks 10–12, in this order: `E_INVALID_MODEL`, `E_MISSING_EXPRESSION`, `E_DUPLICATE_EXPRESSION`, `E_INVALID_EXPRESSION`. If independent query entries fail with the same code, the dimensions come first in array order, then the metrics, then the filter. `E_SQL_GENERATION` is checked last and only by Compile, so a successful Explain does not guarantee that compilation succeeds.

### Extensions

Extensions answer queries that Layer 3 rejects or does not define. [Layer 3 §9](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#9-conformance) allows this only when the query asks for it explicitly. There are two kinds:

- **New arguments** exist only in this compiler, so using one is already an explicit request. Phase 1 adds sorting, pagination, path selection, and matched rows only.
- **New behaviors** reuse Layer 3 syntax, such as a filter over two datasets. The query must also name them in `extensions`; otherwise the compiler raises the Layer 3 error. Phase 1 offers `cross-dataset-filter` and `dimension-expressions`.

Layer 3 leaves row order undefined ([§3.6](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#36-result)) and defers sorting and limits to extensions ([Appendix A.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#a1-layer-3-options)). It requires `E_AMBIGUOUS_PATH` when two paths reach the same dataset and offers no way to pick one ([§4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#4-paths)). The lowering always uses `LEFT JOIN`, so callers who want matched rows only need an opt-in.

**Design choice: new behaviors require `--extension`.** A new behavior needs `--extension` because its syntax looks like an ordinary Layer 3 query. Without the flag, the same query could return a number here and an error on another Layer 3 engine, and the caller would not know that it relied on an extension.

### Compatibility

A query without extensions always has its Layer 3 meaning. A later release adds options only as new optional arguments. Existing queries keep their meaning, and an unknown argument gives `E_INVALID_QUERY` instead of being ignored. For example, letting each metric choose its own date path would be a new option on `--metrics`; queries without it would not change.

Starting with the first non-prerelease version (including `0.x`), changes to the [query JSON](../docs/reference.md#query-json) shared by `SemanticQuery.fromJson` and `--query-file` must be additive within each compiler major version. New fields must be optional, and existing fields keep their names, defaults, and meaning so that previously valid queries remain valid after an upgrade. Older releases return `E_INVALID_QUERY` for fields they do not recognize.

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

A metric decomposes into components. In core Layer 3, components with the same home dataset form one branch. A future [aggregate over several datasets](#aggregates-over-several-datasets) could require separate branches on the same home.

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
- **One path:** if several paths lead from a home to the same dataset, the compiler reports `E_AMBIGUOUS_PATH` with two example paths, even when one is shorter. The caller can inspect the choices through [discovery](#dimension-discovery) and [select a path](../docs/reference.md#choosing-a-path) with `USING (<relationship>, ...)`.
- **No reverse steps:** a dataset may require a step from a one side to a many side. In that case the compiler gives `E_NO_PATH`. The message names the relationship that would be followed in reverse and suggests a metric on its many side or another dimension. If no relationships connect the datasets in any direction, the message says so instead.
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

If the next step would exceed the limit, the compiler discards the partial result and returns `E_PATH_SEARCH_LIMIT`. Its message names the two datasets whose relationship paths the compiler could not finish checking. The caller can retry the same request with a higher limit. When a completed check establishes that no metric home can reach a requested dimension, the [reachability rules](#metrics-from-several-datasets) give `E_NO_PATH`. Finding the reason for that error visits each dataset at most once and is not charged, so it cannot turn `E_NO_PATH` into `E_PATH_SEARCH_LIMIT`.

The Phase 1 default is 10,000 steps per operation for both Java and the CLI. Each release documents its default and verifies it with the [golden cases](#testing). A caller may supply a nonnegative integer limit for a [Java compiler instance](../docs/reference.md#path-search-limit) or a single [CLI invocation](../docs/reference.md#command-line-tool).

A simple path through a model with N datasets has at most N − 1 steps. Phase 1 aggregation produces one branch per distinct component home. The search budget counts only relationship steps. Hosts decide how long to wait for a result and how much generated SQL to accept.

### Counting Each Row Once

A model declares that each order matches at most one customer, but the data may not follow that rule. If the `customers` table has two rows for C1, both in EAST, a plain `LEFT JOIN` followed by `SUM` counts orders O1 and O2 twice. Layer 3 requires that each home row counts once in each group it matches after the filter, whether or not the data follows the declared cardinality ([§4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md?plain=1#L208), [§6 S2](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md?plain=1#L339)).

Phase 1 can build a **dimension-side lookup** for each first-hop relationship. The first hop must compare corresponding home and dimension key columns with `=`, and every subsequent hop in the lookup must be a `LEFT JOIN`. Follow the selected paths below each first hop and keep distinct tuples of its dimension key and all grouping fields from those paths. Keeping the fields together preserves the combinations that occur in the data. Join each lookup to the home rows using the original first-hop join type and key comparisons. Independent lookups can share one fact scan.

The [usage example](#usage-scenario) looks up distinct `(customer_id, region)` pairs. For the two-hop path `store_sales → customer → customer_address` grouped by state, join customers to addresses inside the lookup, keep distinct `(c_customer_sk, ca_state)` pairs, then left join those pairs to sales. If the address step is an `INNER JOIN`, a sale without a customer must drop out. Moving that step inside the lookup would let the outer left join keep the sale.

Apply a deterministic filter after the joins when the home row and the grouping fields retained by the lookups supply all its inputs. If the filter reads an additional field such as `customers.segment` while grouping by `customers.region`, compute its Boolean result inside the lookup when the entire predicate is deterministic and reads only that lookup. Keep distinct tuples of the join key, grouping fields and Boolean result. Carry a match marker that is true for every lookup row.

After the join, a matched row passes only when its stored result is true. For an unmatched left join, the marker is NULL. Evaluate the predicate with the lookup fields set to NULL, so `segment IS NULL` passes and `segment IS NOT NULL` fails. If a customer matched but all its rows failed the filter, the order contributes to no group.

When the lookups cannot preserve the result, the branch **numbers the original rows** of its home dataset. This happens when the branch has an inner join below the first hop, a first-hop condition other than simple column equalities, or grouping or filtering that the lookups cannot preserve. Examples include a filter that needs an omitted dimension field together with a home field, and a predicate that is volatile or whose determinism is unknown after expanding the model fields.

1. Read the required home columns once and number each row with `ROW_NUMBER() OVER ()`. When the filter reads only home fields and is known to be deterministic, apply it in this scan.
2. Join along the branch's paths and apply any remaining filter to the joined rows. A volatile predicate such as `rand() < 0.5` is evaluated once, at this point.
3. Keep one row for each row number and distinct dimension tuple. All matches of a row carry the same measure inputs, so `ANY_VALUE` reads them without grouping on their values, even when their type cannot be grouped.
4. Aggregate by the dimensions.

For `orders.total_revenue` by `customers.region`, use the four orders from [Layer 3 Appendix B.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#b1-shared-dimensions). In EAST, O1 and O2 for C1 contribute 100 and 200, and O3 for C2 contributes 50. In WEST, O4 for C3 contributes 300. For this example, add a second `(C1, EAST)` row to `customers`. A plain `LEFT JOIN` counts O1 and O2 twice, giving EAST `2 × (100 + 200) + 50 = 650`.

```sql
SELECT region, SUM(amount) AS total_revenue
FROM (
    SELECT fact_row, region, ANY_VALUE(amount) AS amount
    FROM (SELECT o_custkey, amount, ROW_NUMBER() OVER () AS fact_row FROM orders) o
    LEFT JOIN customers c ON o.o_custkey = c.customer_id
    GROUP BY fact_row, region
) d
GROUP BY region
```

O1 matches two `(C1, EAST)` rows but keeps one row for its number and EAST. Each order contributes once, giving EAST `100 + 200 + 50 = 350` and WEST 300. Two identical orders receive different numbers, so both still count. An order whose customer key is NULL matches no customer and contributes to the NULL region.

**Fact row identity.** Selecting each order once by its primary key would need a key on every dataset with metrics. It would also merge two identical rows when the key does not hold. A row number needs neither. An earlier design rejoined the home rows to a distinct relation of join keys with `IS NOT DISTINCT FROM`. When NULL keys could survive, Trino 478 planned that rejoin as a cross join followed by a filter. Numbering the rows reads the fact once and keeps the model's equi-joins. Its cost is a window without partitioning over the whole fact input, which Trino evaluates on a single node. The planner therefore prefers dimension-side lookups whenever they preserve the result.

On Trino 478 with TPC-DS SF1, deduplicating each dimension's join key and grouping field for two independent lookups yields one fact scan and two left equi-joins. Earlier plans for the two-fact example scanned each fact four times when reading branches separately for keys and values. Combining the grouped branches with `UNION ALL` and `GROUP BY` reduced that count to two before dimension-side deduplication.

**Relationship cardinality.** Phase 1 preserves the per-group counts even when the data violates a declared relationship. Skipping deduplication on the strength of trusted cardinality remains [later work](#later). [Layer 3 Appendix A.1](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#a1-layer-3-options) places that opt-in in a future Layer 2 extension.

### Metrics from Several Datasets

A query can mix metrics from datasets that have no relationship to each other but reach the same dimension dataset, such as `orders` and `returns` both reaching `customers` ([Layer 3 §5.2–§5.5](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#52-metric-components)).

**Components.** A dataset-scoped metric is one component on its dataset. In a model-scoped metric, each aggregate call is a component whose home is the one dataset its arguments read. The compiler rejects a model-scoped metric with:

- a field outside every aggregate, such as `SUM(orders.amount) * customers.rate`. A bare field has one value per row, but a metric must mean the same thing at any grouping, so only aggregates may carry it (`E_UNAGGREGATED_FINER_GRAIN_REFERENCE`);
- an aggregate that reads no dataset, such as `COUNT(*)`, an aggregate whose `FILTER` reads another dataset, or an aggregate whose arguments read several datasets pending the [future extension](#aggregates-over-several-datasets) (`E_AMBIGUOUS_MEASURE_GRAIN`);
- a window function, pending [window metrics](#window-metrics) (`E_DEFERRED_WINDOWED_METRIC`).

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

A query without metrics takes its rows from the anchor, the dimension dataset from which every other dimension dataset is reachable ([§5.6](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#56-dimension-only-queries)). No anchor gives `E_NO_ANCHOR`, and more than one gives `E_AMBIGUOUS_PATH`. The filter dataset must be reachable from the anchor (`E_UNSUPPORTED_FILTER_PATH`). For each dimension outside the anchor, the compiler joins along its [selected path](../docs/reference.md#choosing-a-path). It returns the distinct dimension values. A query with only `customers.region` returns EAST, WEST, and NORTH, including regions without orders.

### Filters

Every branch applies the filter to its joined rows before aggregating them ([Layer 3 §3.4](https://github.com/apache/ossie/blob/8437d59e07c7fa56fcabc4a16d46864fd88d7313/core-spec/wide_table_semantics.md#34-filter)). A row is removed when the filter is FALSE or NULL. For a row without a match, the joined dataset's fields are NULL. For an order without a customer, `customers.region <> 'WEST'` removes the order; `customers.region IS DISTINCT FROM 'WEST'` keeps it.

The filter dataset must be reachable from every metric. A filter on `orders` with a metric on `returns` gives `E_UNSUPPORTED_FILTER_PATH`, because `returns` cannot reach `orders`. A filter without field references, such as `FALSE`, applies to every branch.

With `--extension cross-dataset-filter`, the filter may read several datasets. Each of them must be reachable from every metric, and the filter is evaluated on the joined row.

**Design choice: reject a filter that some metrics cannot reach.** Applying the filter only to the metrics that reach it would put filtered and unfiltered numbers side by side in one row without saying so.

### Extension Semantics

[Extensions](#extensions) above describe how to ask for each one; this section describes what each changes in the lowering.

**Sorting and pagination.** Sorting, offset, and limit apply to the final rows, after branches are combined. The compiler writes the requested sort keys and their NULL placement into the SQL. It adds the remaining dimensions as tie-breakers when a limit or offset is present.

**Choosing a path.** Different homes can each have a unique route to the same dimension. In the usage scenario, orders and returns reach customers through their respective relationships and both work without a selector. When a choice is needed, the dimension takes one [shared `USING` list](../docs/reference.md#choosing-a-path). Per-metric selectors are a [later extension](#later).

**Matched rows only.** See [Following Relationships](#following-relationships).

**Filter over several datasets.** See [Filters](#filters).

**Dimension expressions.** A dimension expression reads its dataset through the same path as a field of that dataset. A dimension-side lookup carries only plain fields, so a branch grouped by an expression [numbers its rows](#counting-each-row-once).

### Dimension Discovery

`listDimensions(model, metrics, dialect)` returns fields that can group all the requested metrics together in the target dialect. It accepts the same [supported dialects](#supported-dialects) as Compile and Explain. An unsupported dialect gives `E_UNSUPPORTED_DIALECT`. For one metric, pass a singleton list such as `Collections.singletonList("orders.total_revenue")`. An empty list gives `E_INVALID_QUERY`. Repeating a metric has no effect. An unknown metric fails the request with `E_NAME_NOT_FOUND`.

1. Determine each requested metric's component homes from its [target-dialect expression](#expression-selection), using the same binding as compilation. A binding error on a requested metric fails discovery.
2. Intersect the datasets reachable from every distinct home by forward relationships. A home reaches itself. When each home has a unique route to a dataset, no `USING` selector is needed even if the routes have different relationship names.
3. Where a home has alternative routes, compute the choices for `paths`. For one joining home, each choice is a full path. For several, each choice is a `USING` list that selects exactly one route from each joining home. Keep one representative per distinct selectable combination, in model order. Omit the dataset if no shared list works. Finding these choices uses the same [path search budget](#path-search).
4. Omit a candidate field if its expression fails to bind in the target dialect. In that same dialect, check the fields on both sides of every join along the unique routes or the routes selected by each `USING` choice. Return the field only if all keys bind for every home, either on the unique routes or with a shared choice. Return only usable choices and keep the selector even when just one choice survives.

Return each field once in model order, with its dataset and field metadata. An empty intersection is a successful empty list. In the [usage scenario](#usage-scenario), `orders.total_revenue` alone can group by `orders.amount` or `customers.region`. Adding `returns.total_returns` keeps `customers.region` and excludes `orders.amount`.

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

In a caller's filter or a [dimension expression](../docs/reference.md#extensions), a subquery anywhere in the parsed expression gives `E_INVALID_QUERY`. Before expanding model fields, the binder resolves each free column reference as a declared `dataset.field`. A bare column, a source-qualified name such as `sales.mart.orders.amount`, or an unknown field gives `E_NAME_NOT_FOUND` with the reference and its query location. A recognized metric in a filter gives `E_AGGREGATE_IN_WHERE`. Function names, type names, and locally bound lambda parameters have their SQL meaning. For example, `x` in `any_match(orders.amounts, x -> x > 0)` is a lambda parameter. A constant filter such as `TRUE` needs no field lookup.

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

With either declaration, `geometric_mean(orders.amount) + SUM(returns.amount)` has one component on `orders` and one on `returns`. Compilation, Explain, and dimension discovery use the same declarations. Filter validation uses the same classification to report `E_AGGREGATE_IN_WHERE` and `E_WINDOW_IN_WHERE`. If splitting a metric, validating a filter, or checking a dimension expression requires the kind of an unrecognized call, `E_INVALID_EXPRESSION` identifies the function and its location. Other native calls whose kind does not affect planning pass through to the engine.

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

Each metric branch records the planner's deduplication choice. Explain shows the keys and grouping fields for each dimension-side lookup, or a row deduplication step with the home join fields when the branch [numbers its rows](#counting-each-row-once). A plain aggregation on one dataset needs no such step. SQL generation uses the same choice recorded in the branch.

The Java API and CLI expose the Semantic IR as an Explain tree that uses model names.

- `METRIC.expression` shows the metric formula selected for the target dialect, with its model field references intact.
- `FILTER.predicate` shows the applied condition, including its model field references and literal values.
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

Explain stops before SQL generation. A successful Explain means the query and model are valid for the dialect. Compilation can still fail with `E_SQL_GENERATION`. The [performance tests](#testing) use Trino's own `EXPLAIN` to check physical joins and scan counts.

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
enum SqlFeature { EXPLICIT_NULL_ORDERING, AGGREGATE_FILTER }

interface Dialect {
  String name();
  SqlNode parseExpression(String text, String location);
  boolean supportsNative(SqlFeature feature);
  String render(SqlNode sql);
}
```

The shared SQL generator uses the native form when the adapter supports it, including equivalent spellings. Adapters can reuse Calcite's `SqlDialect` for capability checks and NULL ordering. When a native form is unavailable, the generator applies a tested rewrite that preserves the result or reports `E_SQL_GENERATION` with the dialect and the operation. The expression parsing overload accepts the binder's model-reference rewrite as a callback. An adapter can normalize native literals before this callback; StarRocks uses it to keep escaped string contents out of name resolution while retaining the shared Calcite tree.

| Operation | SQL generation |
| --- | --- |
| Explicit NULL ordering | For `k ASC NULLS LAST`, a dialect without explicit NULL placement can sort by `CASE WHEN k IS NULL THEN 1 ELSE 0 END, k ASC`. |
| Aggregate `FILTER` | For `SUM(x) FILTER (WHERE p)`, `SUM(CASE WHEN p THEN x END)` preserves the result, including NULL when no row passes. The same substitution adds a NULL element to `array_agg(x)` for each excluded row. Rewriting a model-declared aggregate requires an equivalent rule for that function. |

Model relationship joins compare each pair of key fields with `=`, so a NULL home key never matches a NULL dimension key. The generated SQL needs no null-safe comparison: branches combine with `GROUP BY`, which treats NULL values as equal.

Query values are rendered as literals through the dialect, never by joining strings. Filters, aggregates, the combination, and the final projection stay at the stages the plan defines.

#### Correlated derived tables

`Dialect.SqlFeature.LATERAL_SUBQUERY` describes whether the engine can render correlated
derived tables. The planner passes this capability to each branch. When unavailable, branches
skip dimension-side lookups and use the existing fact-row deduplication strategy. The choice is
visible in Explain and does not depend on an engine name in the shared planner. Trino retains
its dimension lookup optimization. StarRocks declares this capability unavailable; its adapter
evaluates deterministic builtin aggregate formulas over an uncorrelated empty input when
a missing branch needs its empty-set result. Expressions that cannot safely be evaluated
eagerly retain the guarded strategy and require a supported target form.

The adapter validates input and generated SQL with the pinned official StarRocks 4.1.4
grammar. Native constructs retain structured operands for shared binding and planning.
`Dialect.samplesWholeFields()` lets source projection sample an entire volatile field once
per physical source row, preserving conditional guards and lambda scope. The StarRocks
guide describes native aggregate FILTER rewrites and the execution checks.

#### Trino expression compatibility

The Trino adapter enables explicit row constructors in Calcite and renders each row node as `ROW(...)`. It represents postfix `AT TIME ZONE` as a distinct operator in the SQL tree so the zone applies to the same operand after rendering, including inside a lambda or a nested row.

The parser bundled with `trinodb/trino:478` produced the same syntax tree for the original expression and the adapter output in the six targeted cases. On the same engine, all six compiled queries matched their hand-written references in result values, SQL types, and NULLs. See [Testing](#testing).

### Supported Dialects

A release supports a dialect after it passes the [golden suite](#testing) for all core query behavior in that release, each extension it advertises, and its native expression cases. The production compiler lists and accepts only those dialects. The compiler ships Trino and a StarRocks adapter. The [StarRocks guide](../docs/starrocks.md) records its tested subset, execution checks and remaining restrictions. The Spark adapter exercises the interface in tests. A Phase 1 production request specifying Spark returns `E_UNSUPPORTED_DIALECT`.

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
    └── sql/             # Dialect interface and SQL rendering
        ├── calcite/     # Calcite expression and SQL tree helpers
        └── trino/       # Trino dialect
```

- The `api` package is the only public package. It defines the compiler's model, query, and result types. Calcite types and compiler-provided dialects stay internal. A public dialect SPI can be added later.
- The caller supplies the model in memory. Compilation performs no file or network I/O.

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

## Testing

The acceptance suite checks behavior against independently specified results rather than against the compiler's own output.

- **Golden cases.** Each case under `src/test/resources/golden/cases/<case-id>/` holds a query, a model or shared fixture, and the expected Explain tree, SQL snapshot, rows, or diagnostic. `case.yaml` lists the rules each case covers. Imported [upstream Layer 3 cases](https://github.com/apache/ossie/tree/3719487ff2744b207d0cc9bed66f5406f410dc3d/compliance/wide_table/cases) record their upstream ID and commit. `golden/rules.yaml` lists every supported rule and documented error code, and the test suite writes an index of the cases covering each one.
- **Java and CLI parity.** Each case runs through the Java API and the packaged CLI, and their SQL must match byte for byte.
- **Execution on Trino.** The SQL from each successful case runs on a pinned Trino image. Rows are compared with `expected/result.csv`, including NULLs and duplicates.
- **Trino expression tests.** Every Trino expression in the golden models and queries is parsed by the parser bundled with the target image, both as written and as rendered by the adapter, and the two syntax trees must match. Six native cases also compare results and types with hand-written SQL.
- **Differential tests.** Fixed seeds generate small models, data, and queries with duplicate dimension keys, repeated home rows, missing matches, and NULLs. An independent evaluator computes the expected rows from the inputs.
- **Performance tests.** TPC-DS SF1 queries check the distributed Trino plan for scan counts and unexpected cross joins, and compare elapsed time and input bytes with hand-written SQL.

## Future Work

The following extensions are designed but not implemented. Each would require its name in the query's `extensions`.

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

### Later

- Compile `OSSIE_SQL_2026` expressions once their semantics are settled, including `AGG(dataset.metric)` references in model-scoped metrics.
- Per-metric paths and filters.
- Layer 2 queries: SQL over the model, `HAVING`, and one-to-many paths.
- More dialects, such as Spark.
- Add an optional planning hook to `SemanticQueryCompiler`. A host supplies only facts, such as verified relationship cardinalities and metadata about candidate pre-aggregations or materialized views. The planner skips row deduplication or substitutes a source only when the rewrite preserves the query result. Adding the hook preserves the `compile` and `explain` signatures and, for callers using the default configuration, the SQL and Explain plans they receive.
