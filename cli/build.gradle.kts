/*
 * Copyright 2026 Datastrato Inc.
 */

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
  java
  distribution
  `maven-publish`
  alias(libs.plugins.shadow)
}

dependencies {
  implementation(project(":"))
  implementation(libs.jackson.annotations)
  implementation(libs.jackson.databind)
  compileOnly(libs.jsr305)
  runtimeOnly(libs.slf4j.simple)

  testImplementation(libs.junit.jupiter.api)
  testRuntimeOnly(libs.junit.jupiter.engine)
}

val artifactName = "gravitino-ossie-compiler-cli"

tasks.jar {
  archiveBaseName.set(artifactName)
  archiveClassifier.set("thin")
}

val executableJar = tasks.named<ShadowJar>("shadowJar") {
  archiveBaseName.set(artifactName)
  archiveClassifier.set("")
  manifest.attributes["Main-Class"] = "com.datastrato.gravitino.cli.SemanticCompilerMain"
  mergeServiceFiles()
  for (file in listOf("LICENSE", "LICENSE.txt", "NOTICE", "NOTICE.txt")) {
    append("META-INF/$file")
  }
  exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.EC")
}

distributions {
  main {
    distributionBaseName.set("semantic-query-compiler")
    contents {
      from(executableJar) { into("lib") }
      from("src/main/scripts") {
        into("bin")
        rename { it.removeSuffix(".template") }
        filter { it.replace("@CLI_JAR_NAME@", executableJar.get().archiveFileName.get()) }
        fileMode = 0b111101101
      }
      from(rootProject.file("LICENSE"))
    }
  }
}

tasks.distTar {
  compression = Compression.GZIP
  archiveExtension.set("tar.gz")
}

publishing {
  publications {
    create<MavenPublication>("cli") {
      artifactId = artifactName
      artifact(executableJar)
    }
  }
}
