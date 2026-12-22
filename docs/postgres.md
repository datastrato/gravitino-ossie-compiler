<!--
  Copyright 2026 Datastrato Inc.
-->

# PostgreSQL

The target release is **PostgreSQL 16**. The adapter reads Layer 1 models and accepts Layer 3
requests, then emits one SQL statement. The caller executes it. It does not add a Layer 2 query
entry point.

Generated SQL relies on `any_value`, which PostgreSQL 16 introduced. A PostgreSQL 15 session
cannot execute the compiler's output.

## Build and use

```sh
./gradlew :cli:installDist
compiler=cli/build/install/semantic-query-compiler/bin/semantic-query-compiler
model=src/test/resources/golden/fixtures/retail/model.yaml

"$compiler" dialects
"$compiler" compile --model "$model" --dialect postgres \
  --dimensions customers.region \
  --metrics orders.total_revenue --metrics returns.total_returns
```

`dialects` lists `POSTGRES` alongside `STARROCKS` and `TRINO`. The name ignores case, and a model
declares expressions with `dialect: POSTGRES`.

## Expression subset

Model expressions are written in PostgreSQL syntax and parsed with Calcite's PostgreSQL quoting
rules. The compiler recognizes the function names in `pg_catalog` on PostgreSQL 16, exported from
`pg_proc`:

- `src/main/resources/.../sql/postgres/aggregate-functions-16.txt` — `prokind = 'a'`.
- `src/main/resources/.../sql/postgres/scalar-functions-16.txt` — `prokind = 'f'`.

A name that PostgreSQL spells as syntax rather than a catalog function is recognized as a scalar
even though it never appears in `pg_proc`: `CAST`, `COALESCE`, `CURRENT_DATE`, `CURRENT_TIME`,
`CURRENT_TIMESTAMP`, `CURRENT_USER`, `EXTRACT`, `GREATEST`, `LEAST`, `LOCALTIME`,
`LOCALTIMESTAMP`, `NULLIF`, `SESSION_USER` and `TRIM`.

`RANK`, `DENSE_RANK`, `CUME_DIST` and `PERCENT_RANK` carry `prokind = 'a'` but require `WITHIN
GROUP` or `OVER`, so they are not listed as aggregates. A window-only name still reports
`E_UNSUPPORTED_WINDOW` rather than an unknown function, because window detection keeps consulting
Calcite's standard table.

The adapter declares `hasCompleteFunctionCatalog()`, so the binder treats these two lists as the
whole catalog and never widens them with Calcite's standard operator table. A metric or query
expression naming an aggregate PostgreSQL lacks is therefore rejected while compiling instead of
failing at execution. This covers `APPROX_COUNT_DISTINCT`, `ARG_MAX`, `ARG_MIN`, `COLLECT`,
`FUSION`, `SINGLE_VALUE`, `SOME`, `JSON_OBJECTAGG`, `JSON_ARRAYAGG` and `LISTAGG`; write the
PostgreSQL spelling instead, such as `STRING_AGG` for `LISTAGG` and `BOOL_OR` for `SOME`.

An unknown name in a metric or a query expression is rejected with `E_INVALID_EXPRESSION`. A field
expression may still call a deployment function the compiler does not know: it is sampled once per
source row and emitted as written, so a spelling PostgreSQL lacks fails at execution. This matches
the other targets.

### Identifiers

PostgreSQL folds an unquoted identifier to lower case and preserves a quoted one. The parser folds
before rendering, so an unquoted `MyCol` in a model expression resolves to the column `mycol`, and
`"MyCol"` resolves to the column created with that exact spelling. Every emitted identifier is
double-quoted, with an embedded double quote doubled.

### Types

Calcite renders `DOUBLE PRECISION` as `CAST(x AS DOUBLE)`, which PostgreSQL rejects with
`type "double" does not exist`. The adapter writes the PostgreSQL spelling instead. Other cast
targets keep the name the model wrote.

`GREATEST` and `LEAST` are syntax in PostgreSQL rather than `pg_proc` functions, so the adapter
writes them unquoted. A quoted `"greatest"` resolves to no function.

### Rejected syntax

Syntax that Calcite cannot parse as an expression is rejected with `E_INVALID_EXPRESSION` rather
than rewritten, so a query never changes meaning silently. This covers `x::numeric`, the
operators `~`, `~*`, `@>`, `&&`, `->`, `->>`, `AT TIME ZONE`, `INTERVAL '1 month'` and
`EXTRACT(TIMEZONE_HOUR FROM x)`. Write the equivalent function form in the model instead.

## SQL behavior

The adapter declares native support for every construct the shared planner emits:

| Construct | PostgreSQL spelling |
| --- | --- |
| Correlated dimension lookup | `LEFT JOIN LATERAL (SELECT DISTINCT ...)` |
| Aggregate filter | `SUM(x) FILTER (WHERE ...)` |
| Null placement on a sort key | `NULLS FIRST` / `NULLS LAST` |
| Pagination | `OFFSET n ROWS FETCH NEXT m ROWS ONLY` |
| Branch presence marker | `bool_or(...)` |

PostgreSQL has no `max(boolean)`, so the branch presence marker uses `bool_or`. Both report
whether any row in the group satisfies the predicate and yield NULL for an empty group.

PostgreSQL places NULLs last for `ASC` and first for `DESC`, which matches the compiler's default,
so an unqualified sort key keeps the default placement.

### Volatile fields

PostgreSQL has no `TRY`, so a volatile call cannot be deferred behind a NULL marker. The adapter
samples a whole complex volatile field once per source row and keeps its internal `IF`/`CASE`
guards. Argument-free built-ins such as `RANDOM()` are sampled separately.

Because the sample cannot report a deferred failure, a caller guard around a complex whole-field
sample is rejected with `E_SQL_GENERATION`, for example a dimension expression that reads the
sample inside a `CASE`. Explain and dimension discovery stay available, and semantic errors keep
their precedence, because these checks run after planning.

### Empty aggregates

An aggregate that needs its empty-input value keeps a guarded `CROSS JOIN LATERAL` correlated
evaluation. `SUM`, `MIN`, `MAX`, `AVG` and `COUNT` take the NULL or zero from the other branches
instead and need no extra relation.

## Local validation

The generated SQL was executed on PostgreSQL 16.16 and compared with the Layer 3 example data in
`src/test/resources/golden/fixtures/retail/data/setup.sql`:

| region | total_revenue | total_returns |
| --- | ---: | ---: |
| EAST | 350 | 25 |
| WEST | 300 | NULL |
| NORTH | NULL | 10 |

The same session also verified aggregate `FILTER`, `COUNT(DISTINCT ...)`, `NULLIF(COUNT(*), 1)`,
query filters, `INNER JOIN`, ordering with explicit NULL placement, pagination, the
`ROW_DEDUPLICATION` path taken by a function-valued dimension expression, volatile field sampling,
lower-case folding against an unquoted column, a quoted mixed-case column, and a multi-branch
query whose second branch is empty. It also executed `GREATEST`, `LEAST`, `CAST(x AS DOUBLE
PRECISION)`, `EXTRACT` with `ISODOW`, `DOW` and `DOY`, `DATE_PART`, `DATE_TRUNC`, `TO_CHAR`,
`STRING_AGG`, `BOOL_OR`, `TRIM`, `SUBSTRING` and `POSITION` against real columns.

## Limitations

- Only expressions written for `POSTGRES` are compiled, not the portable `OSSIE_SQL_2026`.
- PostgreSQL 15 and earlier cannot run the output, because `any_value` is missing.
- A caller guard around a complex volatile field is rejected rather than deferred.
- The limits shared with the other targets still apply: no Layer 2 queries, no window metrics, and
  no aggregate whose arguments read several datasets.
