<!-- Copyright 2026 Datastrato Inc. -->
# StarRocks grammar

Unmodified official `StarRocks.g4` and `StarRocksLex.g4` from StarRocks **4.1.4**,
commit `4a9848edf03f5c936dac664b2d52527f48e72eb0`:
https://github.com/StarRocks/starrocks/tree/4.1.4/fe/fe-grammar/src/main/antlr/com/starrocks/grammar

The upstream Apache-2.0 headers are retained. `prepareStarRocksGrammar` generates parser
sources in our private package using ANTLR 4.13.2. The generator is a build-only dependency;
the runtime reuses the ANTLR runtime already needed by the compiler. See the repository
NOTICE for attribution. LineSQL is not used to generate, parse or classify expressions.

This change only vendors and generates the frontend; it does not register a target dialect.
`TestStarRocksGrammar` checks query/expression parsing, malformed input, quoted identifiers
and the lexer's default operator mode. These checks validate syntax, not engine analysis.
Run `./gradlew :test --tests '*TestStarRocksGrammar'` or `./gradlew build`.
