/*
 * Copyright 2026 Datastrato Inc.
 */

plugins {
  `java-library`
  `maven-publish`
}

allprojects {
  group = "com.datastrato.gravitino"

  plugins.withType<JavaPlugin> {
    extensions.configure<JavaPluginExtension> {
      toolchain.languageVersion.set(JavaLanguageVersion.of(17))
    }
    tasks.named<JavaCompile>("compileJava") { options.release.set(8) }
    tasks.withType<Test>().configureEach { useJUnitPlatform() }
  }
}

java {
  withSourcesJar()
}

val trinoGrammarSources by configurations.creating {
  isCanBeConsumed = false
  isTransitive = false
}

val starRocksGrammarTool by configurations.creating {
  isCanBeConsumed = false
}

dependencies {
  starRocksGrammarTool(libs.antlr.tool)
  compileOnly(libs.jsr305)
  api(libs.jackson.annotations)
  api(libs.jackson.databind)
  implementation(libs.jackson.yaml)
  implementation(libs.calcite.core)
  implementation(libs.antlr.runtime)
  implementation(libs.guava)
  trinoGrammarSources(variantOf(libs.trino.grammar) { classifier("sources") })

  testImplementation(libs.junit.jupiter.api)
  testImplementation(libs.trino.parser)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

// The engine's grammar jar requires Java 11. Compile its generated SQL parser for Java 8
// in our own package so an embedding application's Trino version cannot replace it.
val prepareTrinoGrammar by tasks.registering(Sync::class) {
  val grammarPackage = "com.datastrato.gravitino.semantic.compiler.internal.sql.trino.grammar"
  from(trinoGrammarSources.elements.map { zipTree(it.single().asFile) }) {
    include("io/trino/grammar/sql/SqlBase*.java")
    eachFile { path = grammarPackage.replace('.', '/') + "/" + name }
    includeEmptyDirs = false
    filteringCharset = "UTF-8"
    filter { line: String ->
      line.replace("package io.trino.grammar.sql;", "package $grammarPackage;")
    }
  }
  into(layout.buildDirectory.dir("generated/sources/trinoGrammar"))
}

// The pinned official grammar is testable independently of the engine and LineSQL.
val starRocksGrammarOutput = layout.buildDirectory.dir("generated/sources/starRocksGrammar")
val prepareStarRocksGrammar by tasks.registering(JavaExec::class) {
  val grammarDirectory = layout.projectDirectory.dir("src/main/antlr/starrocks")
  inputs.dir(grammarDirectory)
  outputs.dir(starRocksGrammarOutput)
  classpath = starRocksGrammarTool
  mainClass.set("org.antlr.v4.Tool")
  args("-visitor", "-no-listener", "-package",
      "com.datastrato.gravitino.semantic.compiler.internal.sql.starrocks.grammar",
      "-o", starRocksGrammarOutput.get().asFile.absolutePath,
      grammarDirectory.file("StarRocks.g4").asFile.absolutePath)
}
sourceSets.main { java.srcDir(prepareStarRocksGrammar) }
sourceSets.main { java.srcDir(prepareTrinoGrammar) }
tasks.javadoc {
  exclude("**/trino/grammar/**")
  exclude { it.file.toPath().startsWith(starRocksGrammarOutput.get().asFile.toPath()) }
}

tasks.processResources {
  val compilerVersion = project.version.toString()
  inputs.property("compilerVersion", compilerVersion)
  filesMatching("**/compiler.properties") {
    expand("compilerVersion" to compilerVersion)
  }
}

tasks.jar {
  from(listOf("LICENSE", "NOTICE")) { into("META-INF") }
}

publishing {
  publications {
    create<MavenPublication>("compiler") {
      from(components["java"])
    }
  }
}

fun Test.configureGoldens() {
  inputs.dir("src/test/resources/golden")
  systemProperty(
    "semantic.compiler.golden.root",
    project.file("src/test/resources/golden").absolutePath
  )
  systemProperty(
    "semantic.compiler.golden.actual",
    layout.buildDirectory.dir("golden-actual").get().asFile.absolutePath
  )
  systemProperty(
    "semantic.compiler.golden.cases",
    providers.gradleProperty("goldenCases").getOrElse("all")
  )
  systemProperty(
    "semantic.compiler.golden.dialects",
    providers.gradleProperty("goldenDialects").getOrElse("all")
  )
}

tasks.test {
  configureGoldens()
  outputs.file(layout.buildDirectory.file("golden-actual/rule-coverage.tsv"))
}

tasks.register<Test>("updateGoldens") {
  group = "verification"
  description =
    "Regenerate selected compiler golden outputs for review (requires -PgoldenCases)"
  testClassesDirs = sourceSets.test.get().output.classesDirs
  classpath = sourceSets.test.get().runtimeClasspath
  javaLauncher.set(tasks.test.get().javaLauncher)
  useJUnitPlatform()
  filter { includeTestsMatching("*TestCompilerGoldens") }
  configureGoldens()
  systemProperty("semantic.compiler.golden.update", "true")
  outputs.upToDateWhen { false }
  outputs.doNotCacheIf("Updates reviewed source fixtures") { true }
  doFirst {
    require(providers.gradleProperty("goldenCases").isPresent) {
      "Specify -PgoldenCases=<case-id>[,<case-id>...] or explicitly -PgoldenCases=all"
    }
  }
}
