/*
 * Copyright (c) 2024. Adventech <info@adventech.io>
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NON-INFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

import java.security.MessageDigest
import java.util.HexFormat
import org.gradle.api.GradleException
import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.foundry.root)
    alias(libs.plugins.foundry.base)
    alias(libs.plugins.spotless) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.gradle.cache.fix) apply false
    alias(libs.plugins.gradle.retry) apply false
    alias(libs.plugins.sortDependencies) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose.compiler)
    alias(libs.plugins.kotlin.parcelize) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.baselineprofile) apply false
    alias(libs.plugins.roborazzi) apply false
}

val robolectricChecksumFile = layout.projectDirectory.file("gradle/robolectric-jars.sha256")
val robolectricJarDirectory = gradle.gradleUserHomeDir.resolve("foundry/robolectric-jars")
val configuredRobolectricSdks = providers.gradleProperty("foundry.android.robolectric.testSdks")

val verifyRobolectricJars by tasks.registering {
    group = "verification"
    description = "Verifies the exact Robolectric runtime jars used by unit tests."
    dependsOn("updateRobolectricJars")
    inputs.file(robolectricChecksumFile)
    inputs.property("configuredRobolectricSdks", configuredRobolectricSdks)
    outputs.upToDateWhen { false }

    doLast {
        val entries = robolectricChecksumFile.asFile.readLines().mapIndexedNotNull { index, line ->
            val value = line.substringBefore('#').trim()
            if (value.isEmpty()) {
                null
            } else {
                val columns = value.split(Regex("\\s+"))
                if (columns.size != 3) {
                    throw GradleException(
                        "Invalid Robolectric checksum entry at line ${index + 1}: expected '<sdk> <sha256> <jar>'.",
                    )
                }

                val sdk = columns[0].toIntOrNull()
                    ?: throw GradleException("Invalid Robolectric SDK '${columns[0]}' at line ${index + 1}.")
                val checksum = columns[1].lowercase()
                if (!checksum.matches(Regex("[0-9a-f]{64}"))) {
                    throw GradleException("Invalid SHA-256 for Robolectric SDK $sdk at line ${index + 1}.")
                }

                Triple(sdk, checksum, columns[2])
            }
        }

        val manifestSdks = entries.map { it.first }
        if (manifestSdks.toSet().size != manifestSdks.size) {
            throw GradleException("Duplicate SDK entries in ${robolectricChecksumFile.asFile}.")
        }
        val manifestJars = entries.map { it.third }
        if (manifestJars.toSet().size != manifestJars.size) {
            throw GradleException("Duplicate jar entries in ${robolectricChecksumFile.asFile}.")
        }

        val configuredSdks = configuredRobolectricSdks.get().split(',').map { value ->
            value.trim().toIntOrNull()
                ?: throw GradleException("Invalid foundry.android.robolectric.testSdks value '$value'.")
        }
        if (configuredSdks != manifestSdks) {
            throw GradleException(
                "Robolectric SDK checksum coverage mismatch: configured=$configuredSdks, manifest=$manifestSdks.",
            )
        }

        entries.forEach { (sdk, expectedChecksum, fileName) ->
            val jar = robolectricJarDirectory.resolve(fileName)
            if (!jar.isFile) {
                throw GradleException("Missing verified Robolectric SDK $sdk jar: $jar")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            jar.inputStream().buffered().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    digest.update(buffer, 0, count)
                }
            }
            val actualChecksum = HexFormat.of().formatHex(digest.digest())
            if (actualChecksum != expectedChecksum) {
                throw GradleException(
                    "Robolectric SDK $sdk checksum mismatch for $jar: " +
                        "expected=$expectedChecksum, actual=$actualChecksum.",
                )
            }
        }

        logger.lifecycle("Verified ${entries.size} Robolectric runtime jars in $robolectricJarDirectory")
    }
}

subprojects {
    tasks.withType<Test>().configureEach {
        dependsOn(verifyRobolectricJars)
        systemProperty("robolectric.dependency.dir", robolectricJarDirectory.absolutePath)
    }
}
