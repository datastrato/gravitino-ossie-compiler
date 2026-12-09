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

// License files for the binary distribution, which bundles third-party jars.
val binaryLicense = layout.projectDirectory.file("LICENSE.bin")
val binaryNotice = layout.projectDirectory.file("NOTICE.bin")
val binaryLicenses = layout.projectDirectory.dir("licenses")

tasks.jar {
  archiveBaseName.set(artifactName)
  archiveClassifier.set("thin")
}

val executableJar = tasks.named<ShadowJar>("shadowJar") {
  archiveBaseName.set(artifactName)
  archiveClassifier.set("")
  manifest.attributes["Main-Class"] = "com.datastrato.gravitino.cli.SemanticCompilerMain"
  mergeServiceFiles()
  // Dependencies' own LICENSE and NOTICE files would overwrite one another at the same path, so the
  // jar carries the combined LICENSE.bin and NOTICE.bin instead.
  exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.EC")
  exclude("META-INF/LICENSE", "META-INF/LICENSE.txt", "META-INF/NOTICE", "META-INF/NOTICE.txt")
  into("META-INF") {
    from(binaryLicense) { rename { "LICENSE" } }
    from(binaryNotice) { rename { "NOTICE" } }
    from(binaryLicenses) { into("licenses") }
  }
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
      from(binaryLicense) { rename { "LICENSE" } }
      from(binaryNotice) { rename { "NOTICE" } }
      from(binaryLicenses) { into("licenses") }
    }
  }
}

// Fails when a bundled artifact is missing from LICENSE.bin or LICENSE.bin lists one that is no
// longer bundled, so the license list stays in step with dependency changes.
val checkBinaryLicense by tasks.registering {
  description = "Checks that LICENSE.bin lists exactly the third-party artifacts the CLI bundles."
  group = "verification"
  val runtime = configurations.runtimeClasspath
  val grammar = rootProject.configurations.named("trinoGrammarSources")
  inputs.file(binaryLicense)
  inputs.files(runtime)
  doLast {
    val bundled = sortedSetOf<String>()
    for (artifact in runtime.get().incoming.artifacts.artifacts) {
      val id = artifact.id.componentIdentifier
      if (id is ModuleComponentIdentifier) bundled += "${id.group}:${id.module}:${id.version}"
    }
    // The Trino SQL grammar is compiled into the compiler library rather than bundled as a jar.
    for (dependency in grammar.get().allDependencies) {
      bundled += "${dependency.group}:${dependency.name}:${dependency.version}"
    }
    val listed = sortedSetOf<String>()
    val coordinate = Regex("""^\s+([\w.-]+:[\w.-]+:[\w.-]+)""")
    binaryLicense.asFile.forEachLine { line ->
      coordinate.find(line)?.let { listed += it.groupValues[1] }
    }
    val missing = bundled - listed
    val stale = listed - bundled
    if (missing.isNotEmpty() || stale.isNotEmpty()) {
      throw GradleException(
        "cli/LICENSE.bin is out of date.\n" +
          "  Bundled but not listed: $missing\n" +
          "  Listed but not bundled: $stale\n" +
          "Add each new artifact under its license (with its license text in cli/licenses/ when " +
          "it is not Apache 2.0) and its NOTICE to cli/NOTICE.bin.")
    }
  }
}

tasks.check { dependsOn(checkBinaryLicense) }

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
