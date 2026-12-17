<!-- Copyright 2026 Datastrato Inc. -->
# Aggregate FILTER fallback

Dialects without aggregate FILTER syntax can use the shared conditional-argument rewrite
for SUM, COUNT, AVG, MIN and MAX. It preserves DISTINCT and turns COUNT(*) into a count of
CASE-selected 1 values. These aggregates ignore the NULL used for excluded input rows.
Other aggregate kinds require a proven native or dialect-specific equivalent; ARRAY_AGG
cannot use this fallback because a NULL element is observable.

`supportsAggregateFilter` permits a dialect to retain native FILTER for selected aggregates
when its global FILTER capability is disabled. Filtered common aggregates keep their own
empty-input identity when fact branches are combined: COUNT yields zero; SUM, AVG, MIN and
MAX yield NULL. No extra correlated empty-input evaluation is required for those calls.

Run `./gradlew :test --tests '*TestDialectRewrites' --tests '*TestCompilerOperations'` for the
fallback and multi-fact regressions, or `./gradlew build` for the complete existing suite.
