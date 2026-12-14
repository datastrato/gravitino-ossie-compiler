<!-- Copyright 2026 Datastrato Inc. -->
# Dialect capabilities used during planning and binding

Targets can opt out of correlated derived tables with `LATERAL_SUBQUERY`. The planner then
uses existing fact-row deduplication rather than correlated dimension lookups. The default
keeps the existing Trino strategy and the original Branch constructor remains compatible.

An adapter can opt into eager empty-input evaluation only for formulas that cannot raise an
error on an otherwise unused branch. Those empty aggregates use uncorrelated one-row
relations. Unknown or potentially failing formulas retain guarded LATERAL evaluation.

`samplesWholeFields()` retains IF/CASE guards around volatile computations and samples the
complete field once per physical source row. The default retains existing call-level
sampling. The expression-parser callback lets a native adapter normalize literals before
model-reference protection, without changing the default parser behavior.

These are internal capabilities, not new query fields or a newly registered engine.
`TestDialectCapabilities` exercises the alternate strategies using a test-only Trino-backed
adapter, including the unchanged default, unsafe empty formulas and literal/reference
boundaries. Run `./gradlew test --tests '*TestDialectCapabilities'` or `./gradlew build`.
