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
  // jar carries the combined LICENSE.bin and NOTICE.bin instead. DEPENDENCIES would keep one
  // dependency's list, which names artifacts the jar does not bundle.
  exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.EC")
  exclude("META-INF/LICENSE", "META-INF/LICENSE.txt", "META-INF/NOTICE", "META-INF/NOTICE.txt")
  exclude("META-INF/DEPENDENCIES")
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

// License files that dependencies keep at paths of their own. The jar carries them unchanged.
val knownDependencyLicenseFiles =
  mapOf(
    "com.fasterxml.jackson.core:jackson-core" to
      setOf(
        "META-INF/FastDoubleParser-LICENSE",
        "META-INF/FastDoubleParser-NOTICE",
        "META-INF/thirdparty-LICENSE"))

// Checks the license files of the binary distribution against what it bundles:
// - LICENSE.bin holds the Apache License 2.0 terms that cover the Apache-licensed artifacts.
// - LICENSE.bin lists exactly the bundled third-party artifacts.
// - The licenses/ files that LICENSE.bin names are exactly the files in licenses/, none blank.
// - A bundled LICENSE that is not the plain Apache License 2.0 ships verbatim in licenses/, so
//   terms such as those of derivative works are not dropped.
// - Each bundled NOTICE appears in NOTICE.bin.
// - Any other license or notice file in a dependency is listed in knownDependencyLicenseFiles.
// - The finished jar and distribution carry LICENSE.bin, NOTICE.bin and every licenses/ file, and
//   the jar carries the known dependency license files unchanged.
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
    val shippedNames = shippedLicenses.map { it.name }.toSortedSet()
    val referencedNames =
      Regex("""(?<![\w./])licenses/([\w.-]+)""").findAll(binaryLicense.asFile.readText()).map { it.groupValues[1] }.toSortedSet()
    (referencedNames - shippedNames).forEach { problems += "cli/LICENSE.bin names licenses/$it, which is not in cli/licenses/" }
    (shippedNames - referencedNames).forEach { problems += "cli/licenses/$it is not named in cli/LICENSE.bin" }
    shippedLicenses.filter { it.readText().isBlank() }.forEach { problems += "cli/licenses/${it.name} is blank" }
    val shippedLicenseWords = shippedLicenses.map { licenseWords(it.readText()) }
    val noticeWords = licenseWords(binaryNotice.asFile.readText())
    if (!licenseWords(binaryLicense.asFile.readText()).contains(apache)) {
      problems += "cli/LICENSE.bin does not contain the Apache License 2.0 terms of the root LICENSE"
    }

    val bundled = sortedSetOf<String>()
    val keptDependencyFiles = linkedMapOf<String, ByteArray>()
    val licenseLike = Regex("(?i)license|notice|copying")
    for (artifact in runtime.get().incoming.artifacts.artifacts) {
      val id = artifact.id.componentIdentifier as? ModuleComponentIdentifier ?: continue
      val coordinate = "${id.group}:${id.module}:${id.version}"
      bundled += coordinate
      ZipFile(artifact.file).use { jar ->
        for (entry in jar.entries().asSequence()) {
          val name = entry.name
          val isLicense = name == "META-INF/LICENSE" || name == "META-INF/LICENSE.txt"
          val isNotice = name == "META-INF/NOTICE" || name == "META-INF/NOTICE.txt"
          if (!isLicense && !isNotice) {
            val fileName = name.substringAfterLast('/')
            if (name.endsWith(".class") || fileName.isEmpty() || !licenseLike.containsMatchIn(fileName)) continue
            if (name in knownDependencyLicenseFiles["${id.group}:${id.module}"].orEmpty()) {
              keptDependencyFiles[name] = jar.getInputStream(entry).readBytes()
            } else {
              problems += "$coordinate: $name is a license or notice file the check does not cover"
            }
            continue
          }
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

    // The finished artifacts must carry the same files, including every licenses/ file that
    // LICENSE.bin names. A named file missing from cli/licenses/ is missing from both.
    val expected = linkedMapOf("LICENSE" to binaryLicense.asFile, "NOTICE" to binaryNotice.asFile)
    (referencedNames + shippedNames).forEach { expected["licenses/$it"] = binaryLicenses.asFile.resolve(it) }
    fun matches(actual: ByteArray?, source: File) = actual != null && source.isFile && actual.contentEquals(source.readBytes())
    ZipFile(executableJar.get().archiveFile.get().asFile).use { jar ->
      fun read(path: String) = jar.getEntry(path)?.let { jar.getInputStream(it).readBytes() }
      for ((path, source) in expected) {
        if (!matches(read("META-INF/$path"), source)) {
          problems += "CLI jar: META-INF/$path does not match cli/${source.relativeTo(projectDir)}"
        }
      }
      for ((path, bytes) in keptDependencyFiles) {
        if (read(path)?.contentEquals(bytes) != true) problems += "CLI jar: $path is not the dependency's copy"
      }
    }
    val distribution = installDist.get().destinationDir
    for ((path, source) in expected) {
      val file = distribution.resolve(path)
      if (!matches(if (file.isFile) file.readBytes() else null, source)) {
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
