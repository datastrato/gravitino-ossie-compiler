/*
 * Copyright 2026 Datastrato Inc.
 */

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import java.util.zip.ZipFile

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

// Words of a license or notice, so that line breaks, indentation and the bracket style of the
// Apache appendix placeholders do not count as differences.
fun licenseWords(text: String): String =
  text.replace('{', '[').replace('}', ']').split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")

// The Apache License 2.0 terms without the optional appendix on how to apply it.
fun apacheTerms(words: String): String =
  words.replace(Regex("APPENDIX: How to apply the Apache License to your work\\..*?limitations under the License\\."), "").trim()

// Checks the license files of the binary distribution against what it bundles:
// - LICENSE.bin holds the Apache License 2.0 terms that cover the Apache-licensed artifacts.
// - LICENSE.bin lists exactly the bundled third-party artifacts.
// - A bundled LICENSE that is not the plain Apache License 2.0 ships verbatim in licenses/, so
//   terms such as those of derivative works are not dropped.
// - Each bundled NOTICE appears in NOTICE.bin.
// - The finished jar and distribution carry LICENSE.bin, NOTICE.bin and licenses/.
val checkBinaryLicense by tasks.registering {
  description = "Checks the CLI's LICENSE, NOTICE and licenses/ against the artifacts it bundles."
  group = "verification"
  val runtime = configurations.runtimeClasspath
  val grammar = rootProject.configurations.named("trinoGrammarSources")
  val installDist = tasks.named<Sync>("installDist")
  dependsOn(executableJar, installDist)
  inputs.file(binaryLicense)
  inputs.file(binaryNotice)
  inputs.dir(binaryLicenses)
  inputs.files(runtime)
  doLast {
    val problems = mutableListOf<String>()
    val apache = apacheTerms(licenseWords(rootProject.file("LICENSE").readText()))
    val shippedLicenses = binaryLicenses.asFile.listFiles()!!.sortedBy { it.name }
    val shippedLicenseWords = shippedLicenses.map { licenseWords(it.readText()) }
    val noticeWords = licenseWords(binaryNotice.asFile.readText())
    if (!licenseWords(binaryLicense.asFile.readText()).contains(apache)) {
      problems += "cli/LICENSE.bin does not contain the Apache License 2.0 terms of the root LICENSE"
    }

    val bundled = sortedSetOf<String>()
    for (artifact in runtime.get().incoming.artifacts.artifacts) {
      val id = artifact.id.componentIdentifier as? ModuleComponentIdentifier ?: continue
      val coordinate = "${id.group}:${id.module}:${id.version}"
      bundled += coordinate
      ZipFile(artifact.file).use { jar ->
        for (entry in jar.entries().asSequence()) {
          val name = entry.name
          val isLicense = name == "META-INF/LICENSE" || name == "META-INF/LICENSE.txt"
          val isNotice = name == "META-INF/NOTICE" || name == "META-INF/NOTICE.txt"
          if (!isLicense && !isNotice) continue
          val words = licenseWords(jar.getInputStream(entry).readBytes().toString(Charsets.UTF_8))
          if (isLicense && apacheTerms(words) != apache && shippedLicenseWords.none { it.contains(words) }) {
            problems += "$coordinate: $name is not the plain Apache License 2.0; ship it verbatim in cli/licenses/"
          }
          if (isNotice && !noticeWords.contains(words)) {
            problems += "$coordinate: $name is missing from cli/NOTICE.bin"
          }
        }
      }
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
    (bundled - listed).forEach { problems += "$it: bundled but not listed in cli/LICENSE.bin" }
    (listed - bundled).forEach { problems += "$it: listed in cli/LICENSE.bin but no longer bundled" }

    // The finished artifacts must carry the same files.
    val expected = linkedMapOf("LICENSE" to binaryLicense.asFile, "NOTICE" to binaryNotice.asFile)
    shippedLicenses.forEach { expected["licenses/${it.name}"] = it }
    ZipFile(executableJar.get().archiveFile.get().asFile).use { jar ->
      for ((path, source) in expected) {
        val entry = jar.getEntry("META-INF/$path")
        if (entry == null || !jar.getInputStream(entry).readBytes().contentEquals(source.readBytes())) {
          problems += "CLI jar: META-INF/$path does not match cli/${source.relativeTo(projectDir)}"
        }
      }
    }
    val distribution = installDist.get().destinationDir
    for ((path, source) in expected) {
      val file = distribution.resolve(path)
      if (!file.isFile || !file.readBytes().contentEquals(source.readBytes())) {
        problems += "CLI distribution: $path does not match cli/${source.relativeTo(projectDir)}"
      }
    }

    if (problems.isNotEmpty()) {
      throw GradleException(
        "The CLI's third-party license files are out of date:\n  " +
          problems.joinToString("\n  ") +
          "\nList each bundled artifact under its license in cli/LICENSE.bin, put license texts " +
          "other than the plain Apache License 2.0 in cli/licenses/, and add each NOTICE to " +
          "cli/NOTICE.bin.")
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
