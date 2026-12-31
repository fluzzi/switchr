package com.switchr.app.manifest

import java.io.File
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource

class ManifestSecurityTest {

    private fun repoRoot(): File {
        val raw = System.getProperty("switchr.repoRoot")
        require(!raw.isNullOrBlank()) { "System property switchr.repoRoot must be set" }
        val dir = File(raw)
        assertTrue("Repository root does not exist: $raw", dir.isDirectory)
        return dir
    }

    private fun mergedManifestFile(): File {
        val raw = System.getProperty("switchr.mergedManifestDir")
        require(!raw.isNullOrBlank()) { "System property switchr.mergedManifestDir must be set" }
        val dir = File(raw)
        assertTrue(
            "Merged manifest directory does not exist (processDebugManifest must run first): $raw",
            dir.isDirectory,
        )
        val manifest = dir.walkTopDown()
            .firstOrNull { it.isFile && it.name == "AndroidManifest.xml" }
        if (manifest == null || manifest.length() == 0L) {
            fail("Merged AndroidManifest.xml missing or empty under $raw")
        }
        return manifest!!
    }

    @Test
    fun sourceAndMergedManifestsSatisfyPrivacyAndComponentInvariants() {
        val root = repoRoot()
        val sourceManifest = File(root, "app/src/main/AndroidManifest.xml")
        assertTrue("Source AndroidManifest.xml missing", sourceManifest.isFile)
        assertManifestValid(sourceManifest.readText(), label = "source AndroidManifest.xml")

        val mergedManifest = mergedManifestFile()
        assertManifestValid(mergedManifest.readText(), label = "merged AndroidManifest.xml")
    }

    @Test
    fun xmlConfigsSatisfyBackupAndAccessibilityBoundaries() {
        val root = repoRoot()
        val backupRules = File(root, "app/src/main/res/xml/data_extraction_rules.xml")
        assertTrue("data_extraction_rules.xml missing", backupRules.isFile)
        assertDataExtractionRulesValid(backupRules.readText())

        val a11yXml = File(root, "app/src/main/res/xml/switchr_accessibility_service.xml")
        assertTrue("switchr_accessibility_service.xml missing", a11yXml.isFile)
        assertAccessibilityConfigValid(a11yXml.readText())
    }

    @Test
    fun mainSourcesEnforceUiSeparationAndNoNodeContentInspection() {
        val root = repoRoot()
        val mainJavaDir = File(root, "app/src/main/java")
        assertTrue("app/src/main/java missing", mainJavaDir.isDirectory)

        val ktFiles = mainJavaDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("Expected Kotlin source files under app/src/main/java", ktFiles.isNotEmpty())

        for (file in ktFiles) {
            val content = file.readText()
            val relative = file.relativeTo(mainJavaDir).invariantSeparatorsPath
            val violation = findForbiddenMainSourceViolation(relative, content)
            assertTrue(violation ?: "", violation == null)
        }
    }

    @Test
    fun sourceValidatorRejectsNodeInspectionAndUiLeakCounterexamples() {
        val counterexamples = listOf(
            "com/switchr/app/service/Leak.kt" to "val r = windowInfo.root",
            "com/switchr/app/service/Leak.kt" to "val r = windowInfo.getRoot()",
            "com/switchr/app/service/Leak.kt" to "val s = event.source",
            "com/switchr/app/service/Leak.kt" to "val s = event.getSource()",
            "com/switchr/app/service/Leak.kt" to "val r = rootInActiveWindow",
            "com/switchr/app/service/Leak.kt" to "val r = getRootInActiveWindow()",
            "com/switchr/app/service/Leak.kt" to "root.findAccessibilityNodeInfosByText(\"secret\")",
            "com/switchr/app/trigger/BadOverlay.kt" to "val v = ComposeView(context)",
        )
        for ((relativePath, snippet) in counterexamples) {
            val violation = findForbiddenMainSourceViolation(relativePath, snippet)
            assertTrue(
                "Expected source validator to reject counterexample '$snippet' in $relativePath",
                violation != null,
            )
        }

        assertTrue(
            "ComposeView inside ui/ should be permitted",
            findForbiddenMainSourceViolation(
                "com/switchr/app/ui/Host.kt",
                "val v = ComposeView(context)",
            ) == null,
        )
    }

    private fun findForbiddenMainSourceViolation(relativePath: String, content: String): String? {
        if (!relativePath.startsWith("com/switchr/app/ui/") &&
            Regex("""\bComposeView\b""").containsMatchIn(content)
        ) {
            return "ComposeView is strictly forbidden outside ui/: $relativePath"
        }
        val forbiddenNodeApis = listOf(
            Regex("""\brootInActiveWindow\b"""),
            Regex("""\bgetRootInActiveWindow\b"""),
            Regex("""\.\bsource\b"""),
            Regex("""\bgetSource\s*\("""),
            Regex("""\.\broot\b"""),
            Regex("""\bgetRoot\s*\("""),
            Regex("""\bfindAccessibilityNodeInfos"""),
        )
        for (pattern in forbiddenNodeApis) {
            if (pattern.containsMatchIn(content)) {
                return "Forbidden AccessibilityNode inspection pattern '${pattern.pattern}' found in $relativePath"
            }
        }
        return null
    }

    @Test
    fun governanceAndPortabilityRulesAreRespected() {
        val root = repoRoot()
        val gemini = File(root, "GEMINI.md")
        assertTrue("GEMINI.md missing", gemini.isFile && gemini.length() > 0L)

        val gitignore = File(root, ".gitignore")
        assertTrue(".gitignore missing", gitignore.isFile)
        val gitignoreLines = gitignore.readLines().map { it.trim() }
        assertTrue(".gitignore must ignore .gradle/", gitignoreLines.contains(".gradle/"))
        assertTrue(".gitignore must ignore build/", gitignoreLines.contains("build/"))
        assertTrue(".gitignore must ignore *.apk", gitignoreLines.contains("*.apk"))
        assertTrue(".gitignore must ignore dist/", gitignoreLines.contains("dist/"))
        assertFalse(".gitignore must NOT reference .agents", gitignoreLines.any { it.contains(".agents") })
        assertFalse(".gitignore must NOT reference AGENTS.md", gitignoreLines.any { it.contains("AGENTS.md") })

        val filesToScanForHardcodedRoot = listOf(
            File(root, "GEMINI.md"),
            File(root, "README.md"),
            File(root, "Dockerfile.build"),
            File(root, "scripts/verify.sh"),
            File(root, "scripts/deploy.sh"),
            File(root, "scripts/release.sh"),
            File(root, "app/proguard-rules.pro"),
            File(root, "app/build.gradle.kts"),
            File(root, ".github/workflows/release.yml"),
        )
        val forbiddenPrefix = "/home/" + "fluzzi32/git/switchr"
        for (file in filesToScanForHardcodedRoot) {
            assertTrue("Missing governance/build file: ${file.name}", file.isFile)
            assertFalse(
                "Hardcoded machine path found in ${file.name}",
                file.readText().contains(forbiddenPrefix),
            )
        }
        assertTrue(
            "scripts/release.sh must be executable",
            File(root, "scripts/release.sh").canExecute(),
        )
    }

    @Test
    fun releaseBuildGradleContractIsEnforcedAndRejectsCounterexamples() {
        val root = repoRoot()
        val gradleFile = File(root, "app/build.gradle.kts")
        assertTrue("app/build.gradle.kts missing", gradleFile.isFile)
        val validGradle = gradleFile.readText()

        assertReleaseBuildGradleContract(validGradle)

        val counterexamples = listOf(
            "isMinifyEnabled = false" to validGradle.replace("isMinifyEnabled = true", "isMinifyEnabled = false"),
            "isShrinkResources = false" to validGradle.replace("isShrinkResources = true", "isShrinkResources = false"),
            "isDebuggable = true" to validGradle.replace("isDebuggable = false", "isDebuggable = true"),
            "debug signingConfig fallback in release" to validGradle.replace(
                "signingConfig = signingConfigs.getByName(\"release\")",
                "signingConfig = signingConfigs.getByName(\"debug\")",
            ),
            "hardcoded password literal" to validGradle.replace(
                "storePassword = releaseKeystorePassword",
                "storePassword = \"hardcodedSecret\"",
            ),
            "hardcoded .jks file literal" to validGradle.replace(
                "storeFile = rootProject.file(releaseKeystorePath)",
                "storeFile = rootProject.file(\"release.jks\")",
            ),
        )
        for ((name, snippet) in counterexamples) {
            assertNotEquals("Counterexample must actually mutate build.gradle.kts: $name", validGradle, snippet)
            try {
                assertReleaseBuildGradleContract(snippet)
                fail("Expected release build.gradle.kts contract to reject: $name")
            } catch (_: AssertionError) {
                // Expected rejection
            }
        }
    }

    @Test
    fun proguardRulesKeepRequiredBoundariesWithoutDisablingShrinking() {
        val root = repoRoot()
        val proguardFile = File(root, "app/proguard-rules.pro")
        assertTrue("app/proguard-rules.pro missing", proguardFile.isFile)
        val validRules = proguardFile.readText()

        assertProguardRulesValid(validRules)

        val counterexamples = listOf(
            "missing rikka.shizuku.** keep" to validRules.replace("-keep class rikka.shizuku.** { *; }", ""),
            "missing enum keepclassmembers rule" to validRules.replace("enum com.switchr.app.**", "enum com.other.**"),
            "missing CloseAppResult keepnames" to validRules.replace(
                "-keepnames interface com.switchr.app.privileged.CloseAppResult",
                "",
            ),
            "added -dontshrink" to "$validRules\n-dontshrink\n",
            "added -dontoptimize" to "$validRules\n-dontoptimize\n",
            "added -dontobfuscate" to "$validRules\n-dontobfuscate\n",
            "added wildcard keep com.switchr.app.**" to "$validRules\n-keep class com.switchr.app.** { *; }\n",
        )
        for ((name, snippet) in counterexamples) {
            assertNotEquals("Counterexample must mutate proguard-rules.pro: $name", validRules, snippet)
            try {
                assertProguardRulesValid(snippet)
                fail("Expected ProGuard validator to reject: $name")
            } catch (_: AssertionError) {
                // Expected rejection
            }
        }
    }

    @Test
    fun releaseAndVerifyScriptsEnforceFailClosedGatesAndZeroSecretLeaks() {
        val root = repoRoot()

        val syntaxCheck = runBashCommand(
            command = listOf("bash", "-n", "scripts/verify.sh", "scripts/deploy.sh", "scripts/release.sh"),
            workingDir = root,
        )
        assertEquals("bash -n must pass for all scripts: ${syntaxCheck.output}", 0, syntaxCheck.exitCode)

        val releaseScriptText = File(root, "scripts/release.sh").readText()
        assertTrue("scripts/release.sh must use set -euo pipefail", releaseScriptText.contains("set -euo pipefail"))
        assertTrue("scripts/release.sh must enforce set +x", releaseScriptText.contains("set +x"))
        assertTrue(
            "scripts/release.sh must strip SWITCHR_KEYSTORE_* with env -u",
            releaseScriptText.contains(
                "env -u SWITCHR_KEYSTORE_PATH -u SWITCHR_KEYSTORE_PASSWORD -u SWITCHR_KEY_ALIAS -u SWITCHR_KEY_PASSWORD",
            ),
        )
        assertFalse("scripts/release.sh must never use eval", Regex("""\beval\s+""").containsMatchIn(releaseScriptText))
        assertFalse("scripts/release.sh must never use source", Regex("""\bsource\s+""").containsMatchIn(releaseScriptText))
        assertEquals(
            "scripts/release.sh must maintain balanced single quotes (no stray apostrophes)",
            0,
            releaseScriptText.count { it == '\'' } % 2,
        )
        assertEquals(
            "scripts/release.sh must contain zero literal backticks",
            0,
            releaseScriptText.count { it == '`' },
        )

        val verifyScriptText = File(root, "scripts/verify.sh").readText()
        assertEquals(
            "scripts/verify.sh must maintain balanced single quotes",
            0,
            verifyScriptText.count { it == '\'' } % 2,
        )

        val tempDir = Files.createTempDirectory("switchr-release-gate-test").toFile()
        try {
            val dummyApk = File(tempDir, "app-release.apk").apply {
                writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
            }

            fun writeExecStub(name: String, body: String): File {
                val file = File(tempDir, name)
                file.writeText("#!/usr/bin/env bash\nset -euo pipefail\n$body\n")
                Files.setPosixFilePermissions(
                    file.toPath(),
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE,
                    ),
                )
                return file
            }

            fun makeAapt2Stub(
                name: String,
                permsOut: String = "package: com.switchr.app\nuses-permission: name='android.permission.VIBRATE'",
                badgingOut: String = "package: name='com.switchr.app' versionCode='1' versionName='1.0.0'",
                xmltreeOut: String = "E: application (line=61)\n  A: http://schemas.android.com/apk/res/android:debuggable(0x0101000f)=(type 0x12)0x0",
            ): File = writeExecStub(
                name,
                """
                cmd="${'$'}{1:-} ${'$'}{2:-}"
                case "${'$'}cmd" in
                    "dump permissions")
                        cat <<'EOF'
$permsOut
EOF
                        ;;
                    "dump badging")
                        cat <<'EOF'
$badgingOut
EOF
                        ;;
                    "dump xmltree")
                        cat <<'EOF'
$xmltreeOut
EOF
                        ;;
                    *)
                        echo "Unexpected aapt2 args: ${'$'}*" >&2
                        exit 2
                        ;;
                esac
                """.trimIndent(),
            )

            fun makeApksignerStub(
                name: String,
                exitCode: Int = 0,
                output: String,
            ): File = writeExecStub(
                name,
                """
                cat <<'EOF'
$output
EOF
                exit $exitCode
                """.trimIndent(),
            )

            val cleanAapt2 = makeAapt2Stub("aapt2-clean")

            // Happy path A: minSdk 31 realistic apksigner output (v2: false, v3: true)
            val v3Signer = makeApksignerStub(
                "apksigner-v3",
                exitCode = 0,
                output = """
                    Verifies
                    Verified using v1 scheme (JAR signing): false
                    Verified using v2 scheme (APK Signature Scheme v2): false
                    Verified using v3 scheme (APK Signature Scheme v3): true
                    Number of signers: 1
                    Signer #1 certificate DN: CN=Switchr Production, O=Switchr
                """.trimIndent(),
            )
            val happyV3 = runBashCommand(
                command = listOf("bash", "scripts/verify.sh", "--check-release-apk", dummyApk.absolutePath),
                workingDir = root,
                envOverrides = mapOf(
                    "AAPT2_BIN" to cleanAapt2.absolutePath,
                    "APKSIGNER_BIN" to v3Signer.absolutePath,
                ),
            )
            assertEquals("v3-verified release APK must pass: ${happyV3.output}", 0, happyV3.exitCode)

            // Happy path B: v2: true, v3: false
            val v2Signer = makeApksignerStub(
                "apksigner-v2",
                exitCode = 0,
                output = """
                    Verifies
                    Verified using v1 scheme (JAR signing): false
                    Verified using v2 scheme (APK Signature Scheme v2): true
                    Verified using v3 scheme (APK Signature Scheme v3): false
                    Number of signers: 1
                    Signer #1 certificate DN: CN=Switchr Production, O=Switchr
                """.trimIndent(),
            )
            val happyV2 = runBashCommand(
                command = listOf("bash", "scripts/verify.sh", "--check-release-apk", dummyApk.absolutePath),
                workingDir = root,
                envOverrides = mapOf(
                    "AAPT2_BIN" to cleanAapt2.absolutePath,
                    "APKSIGNER_BIN" to v2Signer.absolutePath,
                ),
            )
            assertEquals("v2-verified release APK must pass: ${happyV2.output}", 0, happyV2.exitCode)

            // Counterexample 1: QUERY_ALL_PACKAGES, REQUEST_INSTALL_PACKAGES, or missing package: rejected by both --check-apk and --check-release-apk
            val queryAllAapt2 = makeAapt2Stub(
                "aapt2-query-all",
                permsOut = "package: com.switchr.app\nuses-permission: name='android.permission.QUERY_ALL_PACKAGES'",
            )
            val requestInstallPackagesAapt2 = makeAapt2Stub(
                "aapt2-request-install-packages",
                permsOut = "package: com.switchr.app\nuses-permission: name='android.permission.REQUEST_INSTALL_PACKAGES'",
            )
            val noPackageAapt2 = makeAapt2Stub(
                "aapt2-no-pkg",
                permsOut = "uses-permission: name='android.permission.VIBRATE'",
            )
            for (badAapt2 in listOf(queryAllAapt2, requestInstallPackagesAapt2, noPackageAapt2)) {
                val resDebug = runBashCommand(
                    command = listOf("bash", "scripts/verify.sh", "--check-apk", dummyApk.absolutePath),
                    workingDir = root,
                    envOverrides = mapOf("AAPT2_BIN" to badAapt2.absolutePath),
                )
                assertNotEquals("--check-apk must reject ${badAapt2.name}", 0, resDebug.exitCode)

                val resRel = runBashCommand(
                    command = listOf("bash", "scripts/verify.sh", "--check-release-apk", dummyApk.absolutePath),
                    workingDir = root,
                    envOverrides = mapOf(
                        "AAPT2_BIN" to badAapt2.absolutePath,
                        "APKSIGNER_BIN" to v3Signer.absolutePath,
                    ),
                )
                assertNotEquals("--check-release-apk must reject ${badAapt2.name}", 0, resRel.exitCode)
            }

            // Counterexample 2: debuggable active in badging or xmltree (0x1, 0xffffffff, true)
            val debuggableAapt2Stubs = listOf(
                makeAapt2Stub(
                    "aapt2-dbg-badging",
                    badgingOut = "package: name='com.switchr.app'\napplication-debuggable",
                ),
                makeAapt2Stub(
                    "aapt2-dbg-xmltree-0x1",
                    xmltreeOut = "E: application\n  A: android:debuggable(0x0101000f)=(type 0x12)0x1",
                ),
                makeAapt2Stub(
                    "aapt2-dbg-xmltree-0xffffffff",
                    xmltreeOut = "E: application\n  A: http://schemas.android.com/apk/res/android:debuggable(0x0101000f)=(type 0x12)0xffffffff",
                ),
                makeAapt2Stub(
                    "aapt2-dbg-xmltree-true",
                    xmltreeOut = "E: application\n  A: android:debuggable=true",
                ),
            )
            for (dbgStub in debuggableAapt2Stubs) {
                val res = runBashCommand(
                    command = listOf("bash", "scripts/verify.sh", "--check-release-apk", dummyApk.absolutePath),
                    workingDir = root,
                    envOverrides = mapOf(
                        "AAPT2_BIN" to dbgStub.absolutePath,
                        "APKSIGNER_BIN" to v3Signer.absolutePath,
                    ),
                )
                assertNotEquals("Release audit must reject debuggable (${dbgStub.name})", 0, res.exitCode)
            }

            // Counterexample 3: unsigned / apksigner non-zero exit
            val failingSigner = makeApksignerStub("apksigner-fail", exitCode = 1, output = "DOES NOT VERIFY")
            val unsignedRes = runBashCommand(
                command = listOf("bash", "scripts/verify.sh", "--check-release-apk", dummyApk.absolutePath),
                workingDir = root,
                envOverrides = mapOf(
                    "AAPT2_BIN" to cleanAapt2.absolutePath,
                    "APKSIGNER_BIN" to failingSigner.absolutePath,
                ),
            )
            assertNotEquals("Release audit must reject unsigned APK", 0, unsignedRes.exitCode)

            // Counterexample 4: v1-only APK or missing Signer #1 certificate DN
            val v1OnlySigner = makeApksignerStub(
                "apksigner-v1-only",
                exitCode = 0,
                output = """
                    Verifies
                    Verified using v1 scheme (JAR signing): true
                    Verified using v2 scheme (APK Signature Scheme v2): false
                    Verified using v3 scheme (APK Signature Scheme v3): false
                    Signer #1 certificate DN: CN=Switchr Production
                """.trimIndent(),
            )
            val missingDnSigner = makeApksignerStub(
                "apksigner-no-dn",
                exitCode = 0,
                output = """
                    Verifies
                    Verified using v2 scheme (APK Signature Scheme v2): false
                    Verified using v3 scheme (APK Signature Scheme v3): true
                """.trimIndent(),
            )
            for (weakSigner in listOf(v1OnlySigner, missingDnSigner)) {
                val res = runBashCommand(
                    command = listOf("bash", "scripts/verify.sh", "--check-release-apk", dummyApk.absolutePath),
                    workingDir = root,
                    envOverrides = mapOf(
                        "AAPT2_BIN" to cleanAapt2.absolutePath,
                        "APKSIGNER_BIN" to weakSigner.absolutePath,
                    ),
                )
                assertNotEquals("Release audit must reject ${weakSigner.name}", 0, res.exitCode)
            }

            // Counterexample 5: APK signed with CN=Android Debug
            val debugCertSigner = makeApksignerStub(
                "apksigner-android-debug",
                exitCode = 0,
                output = """
                    Verifies
                    Verified using v2 scheme (APK Signature Scheme v2): false
                    Verified using v3 scheme (APK Signature Scheme v3): true
                    Signer #1 certificate DN: CN=Android Debug, O=Android, C=US
                """.trimIndent(),
            )
            val debugCertRes = runBashCommand(
                command = listOf("bash", "scripts/verify.sh", "--check-release-apk", dummyApk.absolutePath),
                workingDir = root,
                envOverrides = mapOf(
                    "AAPT2_BIN" to cleanAapt2.absolutePath,
                    "APKSIGNER_BIN" to debugCertSigner.absolutePath,
                ),
            )
            assertNotEquals("Release audit must reject CN=Android Debug certificate", 0, debugCertRes.exitCode)

            // Counterexample 6: --env-file allowlist & command-substitution injection guard
            val sentinelFile = File(tempDir, "sentinel-should-not-exist")
            val evilKeyEnvFile = File(tempDir, "evil-key.env").apply {
                writeText("EVIL_CMD=$(touch ${sentinelFile.absolutePath})\n")
            }
            val evilKeyRes = runBashCommand(
                command = listOf("bash", "scripts/release.sh", "--env-file", evilKeyEnvFile.absolutePath),
                workingDir = root,
            )
            assertNotEquals("Evil key in --env-file must fail", 0, evilKeyRes.exitCode)
            assertTrue(
                "Expected line-numbered env-file rejection: ${evilKeyRes.output}",
                evilKeyRes.output.contains("[FAIL] Invalid entry in env-file at line 1"),
            )
            assertFalse("Error output must not echo raw env-file line", evilKeyRes.output.contains("EVIL_CMD"))
            assertFalse("Sentinel must NOT be created via env-file", sentinelFile.exists())

            val evilAliasEnvFile = File(tempDir, "evil-alias.env").apply {
                writeText("SWITCHR_KEY_ALIAS=$(touch ${sentinelFile.absolutePath})\n")
            }
            val evilAliasRes = runBashCommand(
                command = listOf("bash", "scripts/release.sh", "--env-file", evilAliasEnvFile.absolutePath),
                workingDir = root,
            )
            assertNotEquals("Shell expansion in SWITCHR_KEY_ALIAS must fail", 0, evilAliasRes.exitCode)
            assertTrue(
                "Expected line-numbered env-file rejection for alias: ${evilAliasRes.output}",
                evilAliasRes.output.contains("[FAIL] Invalid entry in env-file at line 1"),
            )
            assertFalse("Error output must not echo injected command", evilAliasRes.output.contains("touch"))
            assertFalse("Sentinel must NOT be created via alias injection", sentinelFile.exists())

            // Counterexample 7: zero secret leaks & CLI > --env-file precedence regardless of argument order
            val secretPass = "UltraSecretCanaryValue987!"
            val secretKeyPass = "AnotherSecretCanary654!"
            val missingKeystore = File(tempDir, "missing-release.jks").absolutePath
            val canaryEnvFile = File(tempDir, "canary.env").apply {
                writeText(
                    """
                    SWITCHR_VERSION_NAME=1.2.0
                    SWITCHR_KEYSTORE_PATH=$missingKeystore
                    SWITCHR_KEYSTORE_PASSWORD=$secretPass
                    SWITCHR_KEY_ALIAS=switchr_release
                    SWITCHR_KEY_PASSWORD=$secretKeyPass
                    """.trimIndent() + "\n",
                )
            }
            val precedenceRes = runBashCommand(
                command = listOf(
                    "bash",
                    "scripts/release.sh",
                    "--version-name",
                    "bad/slash",
                    "--env-file",
                    canaryEnvFile.absolutePath,
                ),
                workingDir = root,
            )
            assertNotEquals("Invalid CLI versionName must override --env-file and fail", 0, precedenceRes.exitCode)
            assertTrue("Expected Invalid versionName error: ${precedenceRes.output}", precedenceRes.output.contains("Invalid versionName"))
            assertFalse("Output must never leak keystore password", precedenceRes.output.contains(secretPass))
            assertFalse("Output must never leak key password", precedenceRes.output.contains(secretKeyPass))

            val envFileOverridesHostEnvFile = File(tempDir, "envfile-overrides-host.env").apply {
                writeText("SWITCHR_VERSION_NAME=bad/envfile\n")
            }
            val envFilePrecedenceRes = runBashCommand(
                command = listOf("bash", "scripts/release.sh", "--env-file", envFileOverridesHostEnvFile.absolutePath),
                workingDir = root,
                envOverrides = mapOf(
                    "SWITCHR_VERSION_NAME" to "9.9.9",
                    "SWITCHR_KEYSTORE_PASSWORD" to secretPass,
                ),
            )
            assertNotEquals("--env-file must override SWITCHR_VERSION_NAME from host env", 0, envFilePrecedenceRes.exitCode)
            assertTrue("Expected Invalid versionName error: ${envFilePrecedenceRes.output}", envFilePrecedenceRes.output.contains("Invalid versionName"))
            assertFalse("Output must never leak host keystore password", envFilePrecedenceRes.output.contains(secretPass))

            val badCodeRes = runBashCommand(
                command = listOf("bash", "scripts/release.sh", "--version-code", "0", "--env-file", canaryEnvFile.absolutePath),
                workingDir = root,
            )
            assertNotEquals("--version-code 0 must fail", 0, badCodeRes.exitCode)
            assertTrue("Expected Invalid versionCode error: ${badCodeRes.output}", badCodeRes.output.contains("Invalid versionCode"))
            assertFalse("Output must never leak keystore password", badCodeRes.output.contains(secretPass))

            val helpRes = runBashCommand(
                command = listOf("bash", "scripts/release.sh", "--help"),
                workingDir = root,
            )
            assertEquals("scripts/release.sh --help must exit 0", 0, helpRes.exitCode)

            val unknownFlagRes = runBashCommand(
                command = listOf("bash", "scripts/release.sh", "--bogus-flag"),
                workingDir = root,
            )
            assertNotEquals("scripts/release.sh --bogus-flag must fail", 0, unknownFlagRes.exitCode)

            val missingKsRes = runBashCommand(
                command = listOf("bash", "scripts/release.sh", "--env-file", canaryEnvFile.absolutePath),
                workingDir = root,
            )
            assertNotEquals("Missing keystore must fail closed", 0, missingKsRes.exitCode)
            assertFalse("Missing keystore failure must never leak keystore password", missingKsRes.output.contains(secretPass))
            assertFalse("Missing keystore failure must never leak key password", missingKsRes.output.contains(secretKeyPass))
            assertFalse("Missing keystore failure must not echo raw keystore path", missingKsRes.output.contains(missingKeystore))

            val unreadableKs = File(tempDir, "unreadable.jks").apply {
                writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04))
            }
            Files.setPosixFilePermissions(unreadableKs.toPath(), emptySet())
            val unreadableEnvFile = File(tempDir, "unreadable.env").apply {
                writeText(
                    """
                    SWITCHR_KEYSTORE_PATH=${unreadableKs.absolutePath}
                    SWITCHR_KEYSTORE_PASSWORD=$secretPass
                    SWITCHR_KEY_ALIAS=switchr_release
                    SWITCHR_KEY_PASSWORD=$secretKeyPass
                    """.trimIndent() + "\n",
                )
            }
            val unreadableRes = runBashCommand(
                command = listOf("bash", "scripts/release.sh", "--env-file", unreadableEnvFile.absolutePath),
                workingDir = root,
            )
            assertNotEquals("Unreadable 000 keystore must fail closed pre-Docker", 0, unreadableRes.exitCode)
            assertFalse("Unreadable keystore failure must never leak keystore password", unreadableRes.output.contains(secretPass))
            assertFalse("Unreadable keystore failure must never leak key password", unreadableRes.output.contains(secretKeyPass))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun validatorRejectsAllSecurityAndConfigCounterexamples() {
        val validManifest = File(repoRoot(), "app/src/main/AndroidManifest.xml").readText()
        val validA11y = File(repoRoot(), "app/src/main/res/xml/switchr_accessibility_service.xml").readText()

        assertManifestRejected(
            validManifest.replace(
                "<queries>",
                "<uses-permission android:name=\"android.permission.INTERNET\" />\n<queries>",
            ),
            "INTERNET permission",
        )
        assertManifestRejected(
            validManifest.replace(
                "<queries>",
                "<uses-permission android:name=\"android.permission.ACCESS_NETWORK_STATE\" />\n<queries>",
            ),
            "ACCESS_NETWORK_STATE permission",
        )
        assertManifestRejected(
            validManifest.replace(
                "<queries>",
                "<uses-permission android:name=\"android.permission.QUERY_ALL_PACKAGES\" />\n<queries>",
            ),
            "QUERY_ALL_PACKAGES permission",
        )
        assertManifestRejected(
            validManifest.replace(
                "<queries>",
                "<uses-permission android:name=\"android.permission.REQUEST_INSTALL_PACKAGES\" />\n<queries>",
            ),
            "REQUEST_INSTALL_PACKAGES uses-permission",
        )
        assertManifestRejected(
            validManifest.replace(
                "<queries>",
                "<uses-permission-sdk-23 android:name=\"android.permission.REQUEST_INSTALL_PACKAGES\" />\n<queries>",
            ),
            "REQUEST_INSTALL_PACKAGES uses-permission-sdk-23",
        )
        assertManifestRejected(
            validManifest.replace(
                "<queries>",
                "<permission android:name=\"android.permission.REQUEST_INSTALL_PACKAGES\" />\n<queries>",
            ),
            "REQUEST_INSTALL_PACKAGES permission",
        )
        assertManifestRejected(
            validManifest.replace(Regex("""<queries>[\s\S]*?</queries>"""), ""),
            "missing <queries>",
        )
        assertManifestRejected(
            validManifest.replace("android.permission.PACKAGE_USAGE_STATS", "android.permission.CAMERA"),
            "missing PACKAGE_USAGE_STATS",
        )
        assertManifestRejected(
            validManifest.replace("android.permission.WRITE_SECURE_SETTINGS", "android.permission.CAMERA"),
            "missing WRITE_SECURE_SETTINGS",
        )
        assertManifestRejected(
            validManifest.replace("android.permission.VIBRATE", "android.permission.CAMERA"),
            "missing VIBRATE permission",
        )
        assertManifestRejected(
            validManifest.replace("android.intent.category.HOME", "android.intent.category.BROWSABLE"),
            "missing CATEGORY_HOME in <queries>",
        )
        assertManifestRejected(
            validManifest.replace("""android:dataExtractionRules="@xml/data_extraction_rules"""", ""),
            "missing dataExtractionRules",
        )
        assertManifestRejected(
            validManifest.replace("""android:allowBackup="false"""", """android:allowBackup="true""""),
            "allowBackup=true",
        )
        assertManifestRejected(
            validManifest.replace(
                """android:name=".service.SwitchrAccessibilityService"
            android:exported="true"""",
                """android:name=".service.SwitchrAccessibilityService"
            android:exported="false"""",
            ),
            "service exported=false",
        )
        assertManifestRejected(
            validManifest.replace(
                """android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE"""",
                "",
            ),
            "missing BIND_ACCESSIBILITY_SERVICE",
        )
        assertManifestRejected(
            validManifest.replace(
                """android:name=".service.SwitchrNotificationListenerService"
            android:exported="true"""",
                """android:name=".service.SwitchrNotificationListenerService"
            android:exported="false"""",
            ),
            "notification listener exported=false",
        )
        assertManifestRejected(
            validManifest.replace(
                """android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"""",
                "",
            ),
            "missing BIND_NOTIFICATION_LISTENER_SERVICE",
        )
        assertManifestRejected(
            validManifest.replace(
                "android.service.notification.NotificationListenerService",
                "com.evil.FakeNotificationListener",
            ),
            "missing NotificationListenerService intent-filter",
        )
        assertManifestRejected(
            validManifest.replace("moe.shizuku.privileged.api", "com.evil.shizuku"),
            "missing Shizuku manager package query",
        )
        assertManifestRejected(
            validManifest.replace("rikka.shizuku.ShizukuProvider", "com.evil.FakeProvider"),
            "missing ShizukuProvider",
        )
        assertManifestRejected(
            validManifest.replace(
                """android:multiprocess="false"""",
                """android:multiprocess="true"""",
            ),
            "ShizukuProvider multiprocess=true",
        )
        assertManifestRejected(
            validManifest.replace(
                """android:permission="android.permission.INTERACT_ACROSS_USERS_FULL"""",
                "",
            ),
            "ShizukuProvider missing INTERACT_ACROSS_USERS_FULL",
        )

        for (token in REQUIRED_ICON_PACK_QUERY_TOKENS) {
            assertManifestRejected(
                validManifest.replace(
                    """<action android:name="$token" />""",
                    """<action android:name="$token.MISSING" />""",
                ),
                "missing direct icon pack action query $token",
            )
            assertManifestRejected(
                validManifest.replace(
                    """<category android:name="$token" />""",
                    """<category android:name="$token.MISSING" />""",
                ),
                "missing MAIN+category icon pack query $token",
            )
        }

        assertAccessibilityConfigRejected(
            validA11y.replace("typeWindowStateChanged|typeWindowsChanged", "typeAllMask"),
            "typeAllMask",
        )
        assertAccessibilityConfigRejected(
            validA11y.replace("flagDefault|flagRetrieveInteractiveWindows", "flagDefault"),
            "missing flagRetrieveInteractiveWindows",
        )
        assertAccessibilityConfigRejected(
            validA11y.replace("com.switchr.app.ui.MainActivity", "com.other.EvilActivity"),
            "wrong settingsActivity",
        )
    }

    private fun assertManifestRejected(xml: String, caseName: String) {
        try {
            assertManifestValid(xml, label = "counterexample($caseName)")
            fail("Expected manifest validator to reject: $caseName")
        } catch (_: AssertionError) {
            // Expected rejection
        }
    }

    private fun assertAccessibilityConfigRejected(xml: String, caseName: String) {
        try {
            assertAccessibilityConfigValid(xml)
            fail("Expected accessibility config validator to reject: $caseName")
        } catch (_: AssertionError) {
            // Expected rejection
        }
    }

    private fun parseXml(xml: String): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        return factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
    }

    private fun androidAttr(element: Element, attrName: String): String {
        val ns = element.getAttributeNS("http://schemas.android.com/apk/res/android", attrName)
        if (ns.isNotEmpty()) return ns
        return element.getAttribute("android:$attrName")
    }

    private fun elementsByTag(doc: Document, tagName: String): List<Element> {
        val list = doc.getElementsByTagName(tagName)
        return (0 until list.length).map { list.item(it) as Element }
    }

    private fun childElements(parent: Element, tagName: String): List<Element> {
        val list = parent.getElementsByTagName(tagName)
        return (0 until list.length).map { list.item(it) as Element }
    }

    private fun assertManifestValid(xml: String, label: String) {
        val doc = parseXml(xml)

        val forbiddenPerms = setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.QUERY_ALL_PACKAGES",
            "android.permission.REQUEST_INSTALL_PACKAGES",
        )
        for (tag in listOf("uses-permission", "uses-permission-sdk-23", "permission")) {
            for (el in elementsByTag(doc, tag)) {
                val permName = androidAttr(el, "name")
                assertFalse(
                    "$label declares forbidden permission: $permName",
                    permName in forbiddenPerms,
                )
            }
        }

        val declaredUsageStats = elementsByTag(doc, "uses-permission").any { el ->
            androidAttr(el, "name") == "android.permission.PACKAGE_USAGE_STATS"
        }
        assertTrue(
            "$label must declare android.permission.PACKAGE_USAGE_STATS for non-destructive MRU bootstrap",
            declaredUsageStats,
        )

        val declaredWriteSecureSettings = elementsByTag(doc, "uses-permission").any { el ->
            androidAttr(el, "name") == "android.permission.WRITE_SECURE_SETTINGS"
        }
        assertTrue(
            "$label must declare android.permission.WRITE_SECURE_SETTINGS for permanent 4D Back gesture control without root",
            declaredWriteSecureSettings,
        )

        val declaredVibrate = elementsByTag(doc, "uses-permission").any { el ->
            androidAttr(el, "name") == "android.permission.VIBRATE"
        }
        assertTrue(
            "$label must declare android.permission.VIBRATE for Pixel 9 LRA haptic feedback",
            declaredVibrate,
        )

        val apps = elementsByTag(doc, "application")
        assertTrue("$label must declare <application>", apps.size == 1)
        val app = apps.single()
        assertTrue(
            "$label must set android:allowBackup=\"false\"",
            androidAttr(app, "allowBackup") == "false",
        )
        assertTrue(
            "$label must set android:dataExtractionRules=\"@xml/data_extraction_rules\"",
            androidAttr(app, "dataExtractionRules") == "@xml/data_extraction_rules",
        )

        val queries = elementsByTag(doc, "queries")
        assertTrue("$label must declare <queries>", queries.isNotEmpty())
        val hasLauncherQuery = queries.any { q ->
            childElements(q, "intent").any { intent ->
                val hasMain = childElements(intent, "action").any {
                    androidAttr(it, "name") == "android.intent.action.MAIN"
                }
                val hasLauncher = childElements(intent, "category").any {
                    androidAttr(it, "name") == "android.intent.category.LAUNCHER"
                }
                hasMain && hasLauncher
            }
        }
        assertTrue("$label <queries> must allow MAIN/LAUNCHER visibility", hasLauncherQuery)

        val hasHomeQuery = queries.any { q ->
            childElements(q, "intent").any { intent ->
                val hasMain = childElements(intent, "action").any {
                    androidAttr(it, "name") == "android.intent.action.MAIN"
                }
                val hasHome = childElements(intent, "category").any {
                    androidAttr(it, "name") == "android.intent.category.HOME"
                }
                hasMain && hasHome
            }
        }
        assertTrue("$label <queries> must allow MAIN/HOME visibility for launcher exclusion", hasHomeQuery)

        for (token in REQUIRED_ICON_PACK_QUERY_TOKENS) {
            val hasDirectActionQuery = queries.any { q ->
                childElements(q, "intent").any { intent ->
                    val actions = childElements(intent, "action")
                    val categories = childElements(intent, "category")
                    actions.any { androidAttr(it, "name") == token } && categories.isEmpty()
                }
            }
            assertTrue(
                "$label <queries> must declare direct action query for Icon Pack token $token",
                hasDirectActionQuery,
            )

            val hasMainCategoryQuery = queries.any { q ->
                childElements(q, "intent").any { intent ->
                    val hasMain = childElements(intent, "action").any {
                        androidAttr(it, "name") == "android.intent.action.MAIN"
                    }
                    val hasTokenCategory = childElements(intent, "category").any {
                        androidAttr(it, "name") == token
                    }
                    hasMain && hasTokenCategory
                }
            }
            assertTrue(
                "$label <queries> must declare MAIN + category query for headless Icon Pack token $token",
                hasMainCategoryQuery,
            )
        }

        val hasShizukuQuery = queries.any { q ->
            childElements(q, "package").any { pkg ->
                androidAttr(pkg, "name") == "moe.shizuku.privileged.api"
            }
        }
        assertTrue("$label <queries> must allow moe.shizuku.privileged.api visibility", hasShizukuQuery)

        val a11yService = elementsByTag(doc, "service").firstOrNull { el ->
            val name = androidAttr(el, "name")
            name == ".service.SwitchrAccessibilityService" ||
                name == "com.switchr.app.service.SwitchrAccessibilityService"
        } ?: throw AssertionError("$label missing SwitchrAccessibilityService declaration")

        assertTrue(
            "$label SwitchrAccessibilityService must have exported=\"true\"",
            androidAttr(a11yService, "exported") == "true",
        )
        assertTrue(
            "$label SwitchrAccessibilityService must require BIND_ACCESSIBILITY_SERVICE",
            androidAttr(a11yService, "permission") == "android.permission.BIND_ACCESSIBILITY_SERVICE",
        )
        val hasA11yIntent = childElements(a11yService, "intent-filter").any { filter ->
            childElements(filter, "action").any {
                androidAttr(it, "name") == "android.accessibilityservice.AccessibilityService"
            }
        }
        assertTrue("$label SwitchrAccessibilityService missing AccessibilityService intent-filter", hasA11yIntent)
        val hasA11yMeta = childElements(a11yService, "meta-data").any { meta ->
            androidAttr(meta, "name") == "android.accessibilityservice" &&
                androidAttr(meta, "resource") == "@xml/switchr_accessibility_service"
        }
        assertTrue("$label SwitchrAccessibilityService missing @xml/switchr_accessibility_service meta-data", hasA11yMeta)

        val notificationListenerService = elementsByTag(doc, "service").firstOrNull { el ->
            val name = androidAttr(el, "name")
            name == ".service.SwitchrNotificationListenerService" ||
                name == "com.switchr.app.service.SwitchrNotificationListenerService"
        } ?: throw AssertionError("$label missing SwitchrNotificationListenerService declaration")

        assertTrue(
            "$label SwitchrNotificationListenerService must have exported=\"true\"",
            androidAttr(notificationListenerService, "exported") == "true",
        )
        assertTrue(
            "$label SwitchrNotificationListenerService must require BIND_NOTIFICATION_LISTENER_SERVICE",
            androidAttr(notificationListenerService, "permission") == "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
        )
        val hasNotificationListenerIntent = childElements(notificationListenerService, "intent-filter").any { filter ->
            childElements(filter, "action").any {
                androidAttr(it, "name") == "android.service.notification.NotificationListenerService"
            }
        }
        assertTrue(
            "$label SwitchrNotificationListenerService missing NotificationListenerService intent-filter",
            hasNotificationListenerIntent,
        )

        val shizukuProvider = elementsByTag(doc, "provider").firstOrNull { el ->
            androidAttr(el, "name") == "rikka.shizuku.ShizukuProvider"
        } ?: throw AssertionError("$label missing rikka.shizuku.ShizukuProvider declaration")
        assertTrue(
            "$label ShizukuProvider must have exported=\"true\"",
            androidAttr(shizukuProvider, "exported") == "true",
        )
        assertTrue(
            "$label ShizukuProvider must have enabled=\"true\"",
            androidAttr(shizukuProvider, "enabled") != "false",
        )
        assertTrue(
            "$label ShizukuProvider must have multiprocess=\"false\"",
            androidAttr(shizukuProvider, "multiprocess") == "false",
        )
        assertTrue(
            "$label ShizukuProvider must require INTERACT_ACROSS_USERS_FULL",
            androidAttr(shizukuProvider, "permission") == "android.permission.INTERACT_ACROSS_USERS_FULL",
        )
        val providerAuthorities = androidAttr(shizukuProvider, "authorities")
        assertTrue(
            "$label ShizukuProvider authorities unexpected: '$providerAuthorities'",
            providerAuthorities == "com.switchr.app.shizuku" || providerAuthorities == "\${applicationId}.shizuku",
        )
    }

    private fun assertDataExtractionRulesValid(xml: String) {
        val doc = parseXml(xml)
        for (section in listOf("cloud-backup", "device-transfer")) {
            val nodes = elementsByTag(doc, section)
            assertTrue("Missing <$section> in data_extraction_rules.xml", nodes.size == 1)
            val excludes = childElements(nodes.single(), "exclude")
            val domains = excludes.map { it.getAttribute("domain") to it.getAttribute("path") }.toSet()
            assertTrue(
                "<$section> must exclude root='.'",
                ("root" to ".") in domains,
            )
        }
    }

    private fun assertAccessibilityConfigValid(xml: String) {
        val doc = parseXml(xml)
        val root = doc.documentElement
        assertTrue(
            "Expected <accessibility-service> root element",
            root.tagName == "accessibility-service",
        )
        assertTrue(
            "accessibilityEventTypes must be strictly typeWindowStateChanged|typeWindowsChanged",
            androidAttr(root, "accessibilityEventTypes") == "typeWindowStateChanged|typeWindowsChanged",
        )
        assertTrue(
            "canRetrieveWindowContent must be true for getWindows() geometry",
            androidAttr(root, "canRetrieveWindowContent") == "true",
        )
        val flags = androidAttr(root, "accessibilityFlags").split("|").map { it.trim() }.toSet()
        assertTrue(
            "accessibilityFlags must include flagRetrieveInteractiveWindows",
            "flagRetrieveInteractiveWindows" in flags,
        )
        assertTrue(
            "settingsActivity must point to com.switchr.app.ui.MainActivity",
            androidAttr(root, "settingsActivity") == "com.switchr.app.ui.MainActivity",
        )
    }

    private data class ScriptResult(
        val exitCode: Int,
        val output: String,
    )

    private fun runBashCommand(
        command: List<String>,
        workingDir: File,
        envOverrides: Map<String, String> = emptyMap(),
    ): ScriptResult {
        val pb = ProcessBuilder(command)
        pb.directory(workingDir)
        pb.redirectErrorStream(true)
        pb.environment().keys.removeIf { it.startsWith("SWITCHR_") }
        pb.environment().putAll(envOverrides)
        val process = pb.start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        return ScriptResult(exitCode = exitCode, output = output)
    }

    private fun extractBraceBlock(source: String, blockName: String): String {
        val headerMatch = Regex("""\b${Regex.escape(blockName)}\s*\{""").find(source)
            ?: throw AssertionError("Missing '$blockName { ... }' block")
        var depth = 0
        var idx = headerMatch.range.last
        var inString = false
        var escaped = false
        while (idx < source.length) {
            val ch = source[idx]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return source.substring(headerMatch.range.first, idx + 1)
                        }
                    }
                }
            }
            idx++
        }
        throw AssertionError("Unclosed '$blockName { ... }' block")
    }

    private fun assertReleaseBuildGradleContract(content: String) {
        assertTrue(
            "app/build.gradle.kts must resolve versionCode default 1",
            Regex("""val\s+resolvedVersionCode\s*:\s*Int[\s\S]*?\b1\b""").containsMatchIn(content),
        )
        assertTrue(
            "app/build.gradle.kts must resolve versionName default \"1.0.0\"",
            Regex("""val\s+resolvedVersionName\s*:\s*String[\s\S]*?"1\.0\.0"""").containsMatchIn(content),
        )
        assertTrue(
            "app/build.gradle.kts must support switchrVersionCode Gradle property",
            content.contains("""providers.gradleProperty("switchrVersionCode")"""),
        )
        assertTrue(
            "app/build.gradle.kts must support switchrVersionName Gradle property",
            content.contains("""providers.gradleProperty("switchrVersionName")"""),
        )
        assertTrue(
            "app/build.gradle.kts must assign versionCode = resolvedVersionCode",
            Regex("""\bversionCode\s*=\s*resolvedVersionCode\b""").containsMatchIn(content),
        )
        assertTrue(
            "app/build.gradle.kts must assign versionName = resolvedVersionName",
            Regex("""\bversionName\s*=\s*resolvedVersionName\b""").containsMatchIn(content),
        )

        for (envName in listOf(
            "SWITCHR_KEYSTORE_PATH",
            "SWITCHR_KEYSTORE_PASSWORD",
            "SWITCHR_KEY_ALIAS",
            "SWITCHR_KEY_PASSWORD",
        )) {
            assertTrue(
                "app/build.gradle.kts must read $envName from System.getenv",
                content.contains("""System.getenv("$envName")"""),
            )
        }
        assertTrue(
            "app/build.gradle.kts must resolve keystore via rootProject.file(releaseKeystorePath)",
            content.contains("rootProject.file(releaseKeystorePath)"),
        )
        assertTrue(
            "app/build.gradle.kts must disable V1 signing",
            Regex("""\benableV1Signing\s*=\s*false\b""").containsMatchIn(content),
        )
        assertTrue(
            "app/build.gradle.kts must enable V2 signing",
            Regex("""\benableV2Signing\s*=\s*true\b""").containsMatchIn(content),
        )
        assertTrue(
            "app/build.gradle.kts must enable V3 signing",
            Regex("""\benableV3Signing\s*=\s*true\b""").containsMatchIn(content),
        )

        val buildTypesBlock = extractBraceBlock(content, "buildTypes")
        val releaseBlock = extractBraceBlock(buildTypesBlock, "release")
        assertTrue(
            "buildTypes.release must set isMinifyEnabled = true",
            Regex("""\bisMinifyEnabled\s*=\s*true\b""").containsMatchIn(releaseBlock),
        )
        assertTrue(
            "buildTypes.release must set isShrinkResources = true",
            Regex("""\bisShrinkResources\s*=\s*true\b""").containsMatchIn(releaseBlock),
        )
        assertTrue(
            "buildTypes.release must set isDebuggable = false",
            Regex("""\bisDebuggable\s*=\s*false\b""").containsMatchIn(releaseBlock),
        )
        assertFalse(
            "buildTypes.release must never fall back to debug signingConfig",
            Regex("""signingConfigs\s*\.\s*getByName\s*\(\s*["']debug["']\s*\)""").containsMatchIn(content),
        )
        assertFalse(
            "app/build.gradle.kts must not hardcode .jks or .keystore file literals",
            Regex("""["'][^"']*\.(jks|keystore)["']""", RegexOption.IGNORE_CASE).containsMatchIn(content),
        )
        assertFalse(
            "app/build.gradle.kts must not hardcode password literals",
            Regex("""\b(storePassword|keyPassword)\s*=\s*["'][^"']*["']""").containsMatchIn(content),
        )

        assertTrue(
            "app/build.gradle.kts must enforce fail-closed gradle.taskGraph.whenReady guard",
            content.contains("gradle.taskGraph.whenReady"),
        )
        assertTrue(
            "taskGraph guard must respect !gradle.startParameter.isDryRun",
            content.contains("!gradle.startParameter.isDryRun"),
        )
        assertTrue(
            "taskGraph guard must scope to task.project == project && task.name in releasePackagingTaskNames",
            content.contains("task.project == project && task.name in releasePackagingTaskNames"),
        )
        for (taskName in listOf(
            "assembleRelease",
            "packageRelease",
            "bundleRelease",
            "packageReleaseBundle",
            "signReleaseBundle",
            "validateSigningRelease",
            "packageReleaseUniversalApk",
            "installRelease",
        )) {
            assertTrue(
                "releasePackagingTaskNames must include '$taskName'",
                content.contains("\"$taskName\""),
            )
        }
        assertFalse(
            "taskGraph guard must not match bundleRelease.*/packageRelease.* regexes",
            content.contains("bundleRelease.*") || content.contains("packageRelease.*"),
        )
        assertTrue(
            "Test task inputs must include README.md",
            content.contains("""rootProject.file("README.md")"""),
        )
        assertTrue(
            "Test task inputs must include .github/workflows/release.yml",
            content.contains("""rootProject.file(".github/workflows/release.yml")"""),
        )
        assertTrue(
            "Test task inputs must include scripts/release.sh",
            content.contains("""rootProject.file("scripts/release.sh")"""),
        )
        assertTrue(
            "Test task inputs must include proguard-rules.pro",
            content.contains("""project.file("proguard-rules.pro")"""),
        )
    }

    private fun assertProguardRulesValid(content: String) {
        val activeLines = content.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        val activeText = activeLines.joinToString("\n")
        val collapsed = activeLines.joinToString(" ").replace(Regex("""\s+"""), " ")

        assertFalse(
            "proguard-rules.pro must not disable shrinking (-dontshrink)",
            Regex("""(?:^|\s)-dontshrink(?:\s|$)""").containsMatchIn(activeText),
        )
        assertFalse(
            "proguard-rules.pro must not disable optimization (-dontoptimize)",
            Regex("""(?:^|\s)-dontoptimize(?:\s|$)""").containsMatchIn(activeText),
        )
        assertFalse(
            "proguard-rules.pro must not disable obfuscation (-dontobfuscate)",
            Regex("""(?:^|\s)-dontobfuscate(?:\s|$)""").containsMatchIn(activeText),
        )
        assertFalse(
            "proguard-rules.pro must not use wildcard -keep class com.switchr.app.** { *; }",
            collapsed.contains("-keep class com.switchr.app.** { *; }") ||
                collapsed.contains("-keep class com.switchr.app.** {*;}"),
        )

        assertTrue(
            "proguard-rules.pro must preserve annotations and stacktrace attributes",
            activeText.contains("-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable"),
        )
        assertTrue(
            "proguard-rules.pro must normalize SourceFile attribute",
            activeText.contains("-renamesourcefileattribute SourceFile"),
        )
        assertTrue(
            "proguard-rules.pro must keep rikka.shizuku.** classes",
            collapsed.contains("-keep class rikka.shizuku.** { *; }"),
        )
        assertTrue(
            "proguard-rules.pro must keep rikka.shizuku.** interfaces",
            collapsed.contains("-keep interface rikka.shizuku.** { *; }"),
        )
        assertTrue(
            "proguard-rules.pro must keep moe.shizuku.** classes",
            collapsed.contains("-keep class moe.shizuku.** { *; }"),
        )
        assertTrue(
            "proguard-rules.pro must keep moe.shizuku.** interfaces",
            collapsed.contains("-keep interface moe.shizuku.** { *; }"),
        )
        assertTrue(
            "proguard-rules.pro must keep MainActivity entry point",
            collapsed.contains("-keep class com.switchr.app.ui.MainActivity { public <init>(); }"),
        )
        assertTrue(
            "proguard-rules.pro must keep SwitchrAccessibilityService entry point",
            collapsed.contains("-keep class com.switchr.app.service.SwitchrAccessibilityService { public <init>(); }"),
        )
        assertTrue(
            "proguard-rules.pro must keep SwitchrNotificationListenerService entry point",
            collapsed.contains("-keep class com.switchr.app.service.SwitchrNotificationListenerService { public <init>(); }"),
        )
        assertTrue(
            "proguard-rules.pro must keep enum constants and lookup methods under com.switchr.app.**",
            collapsed.contains("-keepclassmembers enum com.switchr.app.** { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }"),
        )
        assertTrue(
            "proguard-rules.pro must keepnames for privileged exceptions",
            activeText.contains("-keepnames class com.switchr.app.privileged.*Exception"),
        )
        assertTrue(
            "proguard-rules.pro must keepnames for CloseAppResult",
            activeText.contains("-keepnames interface com.switchr.app.privileged.CloseAppResult") &&
                activeText.contains("-keepnames class * implements com.switchr.app.privileged.CloseAppResult"),
        )
        assertTrue(
            "proguard-rules.pro must keepnames for SystemActionResult",
            activeText.contains("-keepnames interface com.switchr.app.mru.SystemActionResult") &&
                activeText.contains("-keepnames class * implements com.switchr.app.mru.SystemActionResult"),
        )
    }

    private companion object {
        val REQUIRED_ICON_PACK_QUERY_TOKENS = listOf(
            "org.adw.launcher.THEMES",
            "com.novalauncher.THEME",
            "com.anddoes.launcher.THEME",
            "com.teslacoilsw.launcher.THEME",
            "com.fede.launcher.THEME_ICONPACK",
        )
    }
}
