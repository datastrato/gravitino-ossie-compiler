<!-- Copyright 2026 Datastrato Inc. -->
# Dialect capabilities used during planning and binding

Targets can opt out of correlated derived tables with `LATERAL_SUBQUERY`. The planner then
uses existing fact-row deduplication rather than correlated dimension lookups. The default
keeps the existing Trino strategy and the original Branch constructor remains compatible.

An adapter can opt into eager empty-input evaluation only for formulas that cannot raise an
error on an otherwise unused branch. Those empty aggregates use uncorrelated one-row
relations. Unknown or potentially failing formulas retain guarded LATERAL evaluation.

`samplesWholeFields()` samples complex volatile fields once per physical source row, retaining
their internal IF/CASE guards. Argument-free built-ins are sampled separately so arithmetic stays
under the caller's guards. Caller guards around complex whole-field samples are rejected with
`E_SQL_GENERATION` when safe deferred evaluation is unavailable. Query filters also reject these
whole-field samples because source projections can run before a joined filter excludes a row.
These SQL-only checks run after semantic planning, leaving Explain and dimension discovery
available and preserving semantic error precedence. The default retains existing
call-level sampling. The expression-parser callback lets a native adapter normalize literals before
model-reference protection, without changing the default parser behavior.

`anyTrue()` builds the branch presence marker that tells whether any row of a group satisfies a
predicate. The default writes `MAX(boolean)`, which PostgreSQL lacks, so PostgreSQL overrides it
with `bool_or`. Both yield NULL for an empty group, which the renderer reads as an absent branch.

`hasCompleteFunctionCatalog()` states that `isBuiltInScalar()` and `isBuiltInAggregate()` enumerate
the whole catalog of the target engine. The binder then stops widening those answers with Calcite's
standard operator table, so a metric or query expression naming a function the engine lacks is
rejected while compiling instead of failing at execution. PostgreSQL enables it because both lists
come from `pg_proc`. Window detection keeps consulting the standard table, so a window-only name
still reports its window diagnostic. The default is false, which leaves a dialect whose lists are
only a subset unchanged.

These are internal capabilities, not new query fields or a newly registered engine.
`TestDialectCapabilities` exercises the alternate strategies using a test-only Trino-backed
adapter, including the unchanged default, unsafe empty formulas and literal/reference
boundaries. Run `./gradlew :test --tests '*TestDialectCapabilities'` or `./gradlew build`.
