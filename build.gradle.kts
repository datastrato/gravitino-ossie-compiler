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

dependencies {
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

sourceSets.main { java.srcDir(prepareTrinoGrammar) }
tasks.javadoc { exclude("**/trino/grammar/**") }

tasks.processResources {
  val compilerVersion = project.version.toString()
  inputs.property("compilerVersion", compilerVersion)
  filesMatching("**/compiler.properties") {
    expand("compilerVersion" to compilerVersion)
  }
}

tasks.jar {
  from("LICENSE") { into("META-INF") }
}

publishing {
  publications {
    create<MavenPublication>("compiler") {
      from(components["java"])
    }
  }
}
