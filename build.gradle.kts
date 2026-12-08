/*
 * Copyright 2026 Datastrato Inc.
 */

plugins {
  `java-library`
  `maven-publish`
}

group = "com.datastrato.gravitino"

java {
  toolchain.languageVersion.set(JavaLanguageVersion.of(17))
  withSourcesJar()
}

tasks.compileJava {
  options.release.set(8)
}

tasks.test {
  useJUnitPlatform()
}

dependencies {
  compileOnly(libs.jsr305)
  api(libs.jackson.annotations)
  api(libs.jackson.databind)
  implementation(libs.jackson.yaml)
  implementation(libs.calcite.core)
  implementation(libs.trino.grammar)
  implementation(libs.guava)

  testImplementation(libs.junit.jupiter.api)
  testImplementation(libs.trino.parser)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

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
