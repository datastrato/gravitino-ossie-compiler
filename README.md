<!--
  Copyright 2026 Datastrato Inc.
-->

# Ossie Semantic Query Compiler

The compiler turns an Apache Ossie Layer 3 query into SQL. Java callers supply an
Ossie model and a query, and receive generated SQL or a diagnostic.

Build and test the Java library with JDK 17 and the Gradle wrapper.

```sh
./gradlew build
```

For installation, query examples and Java embedding, see the [user guide](docs/usage.md).

The library targets Java 8. Its public types are in
`com.datastrato.gravitino.semantic.compiler.api`.
