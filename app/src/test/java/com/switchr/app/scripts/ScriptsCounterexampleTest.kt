package com.switchr.app.scripts

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScriptsCounterexampleTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private data class CommandResult(
        val exitCode: Int,
        val output: String,
    )

    private fun repoRoot(): File {
        val raw = System.getProperty("switchr.repoRoot")
        require(!raw.isNullOrBlank()) { "System property switchr.repoRoot must be set" }
        val dir = File(raw)
        assertTrue("Repository root missing: $raw", dir.isDirectory)
        return dir
    }

    private fun runScript(
        scriptRelativePath: String,
        args: List<String>,
        envOverrides: Map<String, String> = emptyMap(),
    ): CommandResult {
        val scriptFile = File(repoRoot(), scriptRelativePath)
        assertTrue("Script missing: ${scriptFile.absolutePath}", scriptFile.isFile)

        val pb = ProcessBuilder(listOf("bash", scriptFile.absolutePath) + args)
        pb.directory(repoRoot())
        pb.redirectErrorStream(true)
        pb.environment().putAll(envOverrides)
        val process = pb.start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        return CommandResult(exitCode = exitCode, output = output)
    }

    private fun runBashInDir(
        command: List<String>,
        workingDir: File,
        envOverrides: Map<String, String> = emptyMap(),
    ): CommandResult {
        val pb = ProcessBuilder(command)
        pb.directory(workingDir)
        pb.redirectErrorStream(true)
        pb.environment().keys.removeIf { it.startsWith("SWITCHR_") }
        pb.environment().putAll(envOverrides)
        val process = pb.start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        return CommandResult(exitCode = exitCode, output = output)
    }

    private fun createExecutableStub(name: String, body: String): File =
        createExecutableFileIn(tempFolder.root, name, body)

    private fun createExecutableFileIn(dir: File, name: String, body: String): File {
        val script = File(dir, name)
        script.writeText("#!/usr/bin/env bash\nset -euo pipefail\n$body\n")
        val perms = setOf(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE,
        )
        Files.setPosixFilePermissions(script.toPath(), perms)
        return script
    }

    private fun createNonEmptyApk(name: String = "sample.apk"): File {
        val apk = tempFolder.newFile(name)
        apk.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        return apk
    }

    // --- verify.sh --check-apk counterexamples (9 cases) ---

    @Test
    fun checkApkRejectsMissingApk() {
        val stubAapt2 = createExecutableStub("aapt2-clean", "echo 'package: com.switchr.app'")
        val missingApk = File(tempFolder.root, "does-not-exist.apk")

        val res = runScript(
            "scripts/verify.sh",
            listOf("--check-apk", missingApk.absolutePath),
            mapOf("AAPT2_BIN" to stubAapt2.absolutePath),
        )
        assertNotEquals(0, res.exitCode)
    }

    @Test
    fun checkApkRejectsEmptyApk() {
        val stubAapt2 = createExecutableStub("aapt2-clean", "echo 'package: com.switchr.app'")
        val emptyApk = tempFolder.newFile("empty.apk")

        val res = runScript(
            "scripts/verify.sh",
            listOf("--check-apk", emptyApk.absolutePath),
            mapOf("AAPT2_BIN" to stubAapt2.absolutePath),
        )
        assertNotEquals(0, res.exitCode)
    }

    @Test
    fun checkApkRejectsMissingOrNonExecutableAapt2() {
        val apk = createNonEmptyApk()

        val missingRes = runScript(
            "scripts/verify.sh",
            listOf("--check-apk", apk.absolutePath),
            mapOf("AAPT2_BIN" to File(tempFolder.root, "missing-aapt2").absolutePath),
        )
        assertNotEquals(0, missingRes.exitCode)

        val nonExec = tempFolder.newFile("aapt2-non-exec")
        nonExec.writeText("#!/usr/bin/env bash\necho 'package: com.switchr.app'\n")
        Files.setPosixFilePermissions(
            nonExec.toPath(),
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )
        val nonExecRes = runScript(
            "scripts/verify.sh",
            listOf("--check-apk", apk.absolutePath),
            mapOf("AAPT2_BIN" to nonExec.absolutePath),
        )
        assertNotEquals(0, nonExecRes.exitCode)
    }

    @Test
    fun checkApkRejectsAapt2NonZeroExit() {
        val apk = createNonEmptyApk()
        val failingStub = createExecutableStub("aapt2-fail", "echo 'corrupt archive' >&2; exit 1")

        val res = runScript(
            "scripts/verify.sh",
            listOf("--check-apk", apk.absolutePath),
            mapOf("AAPT2_BIN" to failingStub.absolutePath),
        )
        assertNotEquals(0, res.exitCode)
    }

    @Test
    fun checkApkRejectsOutputWithoutPackageLine() {
        val apk = createNonEmptyApk()
        val unexpectedStub = createExecutableStub("aapt2-no-pkg", "echo 'uses-permission: android.permission.CAMERA'")

        val res = runScript(
            "scripts/verify.sh",
            listOf("--check-apk", apk.absolutePath),
            mapOf("AAPT2_BIN" to unexpectedStub.absolutePath),
        )
        assertNotEquals(0, res.exitCode)
    }

    @Test
    fun checkApkRejectsInternetAndAccessNetworkStatePermissions() {
        val apk = createNonEmptyApk()
        val internetStub = createExecutableStub(
            "aapt2-internet",
            """
            cat <<'EOF'
            package: com.switchr.app
            uses-permission: name='android.permission.INTERNET'
            EOF
            """.trimIndent(),
        )
        val internetRes = runScript(
            "scripts/verify.sh",
            listOf("--check-apk", apk.absolutePath),
            mapOf("AAPT2_BIN" to internetStub.absolutePath),
        )
        assertNotEquals(0, internetRes.exitCode)

        val netStateStub = createExecutableStub(
            "aapt2-netstate",
            """
            cat <<'EOF'
            package: com.switchr.app
            uses-permission: name='android.permission.ACCESS_NETWORK_STATE'
            EOF
            """.trimIndent(),
        )
        val netStateRes = runScript(
            "scripts/verify.sh",
            listOf("--check-apk", apk.absolutePath),
            mapOf("AAPT2_BIN" to netStateStub.absolutePath),
        )
        assertNotEquals(0, netStateRes.exitCode)
    }

    @Test
    fun checkApkRejectsUnknownFlagsAndPassesCleanApk() {
        val bogusRes = runScript("scripts/verify.sh", listOf("--bogus"))
        assertNotEquals(0, bogusRes.exitCode)

        val missingArgRes = runScript("scripts/verify.sh", listOf("--check-apk"))
        assertNotEquals(0, missingArgRes.exitCode)

        val apk = createNonEmptyApk()
        val cleanStub = createExecutableStub(
            "aapt2-ok",
            """
            cat <<'EOF'
            package: com.switchr.app
            uses-permission: name='android.permission.BIND_ACCESSIBILITY_SERVICE'
            EOF
            """.trimIndent(),
        )
        val passRes = runScript(
            "scripts/verify.sh",
            listOf("--check-apk", apk.absolutePath),
            mapOf("AAPT2_BIN" to cleanStub.absolutePath),
        )
        assertEquals(0, passRes.exitCode)
    }

    @Test
    fun checkApkRejectsRequestInstallPackagesPermission() {
        val apk = createNonEmptyApk("install-perm.apk")
        val installPermStub = createExecutableStub(
            "aapt2-install-perm",
            """
            cat <<'EOF'
            package: com.switchr.app
            uses-permission: name='android.permission.REQUEST_INSTALL_PACKAGES'
            EOF
            """.trimIndent(),
        )
        val res = runScript(
            "scripts/verify.sh",
            listOf("--check-apk", apk.absolutePath),
            mapOf("AAPT2_BIN" to installPermStub.absolutePath),
        )
        assertNotEquals(0, res.exitCode)
        assertTrue(
            "Expected REQUEST_INSTALL_PACKAGES rejection: ${res.output}",
            res.output.contains("android.permission.REQUEST_INSTALL_PACKAGES"),
        )
    }

    // --- release.sh atomic .sha256 sidecar & rollback tests ---

    private data class IsolatedReleaseHarness(
        val workspaceDir: File,
        val outDir: File,
        val runtimeDir: File,
        val stubBinDir: File,
        val keystoreFile: File,
    )

    private fun prepareIsolatedReleaseHarness(nameSuffix: String): IsolatedReleaseHarness {
        val realRepo = repoRoot()
        val workspaceDir = tempFolder.newFolder("release-ws-$nameSuffix")
        val scriptsDir = File(workspaceDir, "scripts").apply { mkdirs() }
        for (scriptName in listOf("release.sh", "verify.sh", "deploy.sh")) {
            val src = File(realRepo, "scripts/$scriptName")
            val dst = File(scriptsDir, scriptName)
            src.copyTo(dst, overwrite = true)
            Files.setPosixFilePermissions(
                dst.toPath(),
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        }
        File(realRepo, "Dockerfile.build").copyTo(File(workspaceDir, "Dockerfile.build"), overwrite = true)

        val outDir = tempFolder.newFolder("release-out-$nameSuffix")
        val runtimeDir = tempFolder.newFolder("release-xdg-$nameSuffix")
        val stubBinDir = tempFolder.newFolder("release-bin-$nameSuffix")
        val keystoreFile = tempFolder.newFile("release-$nameSuffix.jks").apply {
            writeBytes(byteArrayOf(0x30, 0x82.toByte(), 0x01, 0x02))
        }
        Files.setPosixFilePermissions(
            keystoreFile.toPath(),
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )

        createExecutableFileIn(
            stubBinDir,
            "docker",
            """
            if [[ "${'$'}{1:-}" == "image" || "${'$'}{1:-}" == "volume" ]]; then
                exit 0
            fi
            if [[ "${'$'}{1:-}" == "run" && "${'$'}*" == *"assembleRelease"* ]]; then
                apk_dir="${'$'}FAKE_REPO_ROOT/app/build/outputs/apk/release"
                mkdir -p "${'$'}apk_dir"
                printf 'PK\003\004stub-release-apk-%s\n' "${'$'}{STUB_METADATA_VERSION_NAME:-1.2.3}" > "${'$'}apk_dir/app-release.apk"
                cat > "${'$'}apk_dir/output-metadata.json" <<EOF
            {
              "version": 3,
              "elements": [
                {
                  "versionCode": ${'$'}{STUB_METADATA_VERSION_CODE:-10203},
                  "versionName": "${'$'}{STUB_METADATA_VERSION_NAME:-1.2.3}",
                  "outputFile": "app-release.apk"
                }
              ]
            }
            EOF
            fi
            exit 0
            """.trimIndent(),
        )

        return IsolatedReleaseHarness(
            workspaceDir = workspaceDir,
            outDir = outDir,
            runtimeDir = runtimeDir,
            stubBinDir = stubBinDir,
            keystoreFile = keystoreFile,
        )
    }

    @Test
    fun releaseScriptPublishesAtomicBasenameOnlySha256SidecarAndPassesSha256sumCheck() {
        val harness = prepareIsolatedReleaseHarness("happy")
        val basePath = System.getenv("PATH").orEmpty()
        val env = mapOf(
            "PATH" to "${harness.stubBinDir.absolutePath}:$basePath",
            "XDG_RUNTIME_DIR" to harness.runtimeDir.absolutePath,
            "FAKE_REPO_ROOT" to harness.workspaceDir.absolutePath,
            "STUB_METADATA_VERSION_NAME" to "1.2.3",
            "STUB_METADATA_VERSION_CODE" to "10203",
            "SWITCHR_KEYSTORE_PATH" to harness.keystoreFile.absolutePath,
            "SWITCHR_KEYSTORE_PASSWORD" to "stub-store-secret",
            "SWITCHR_KEY_ALIAS" to "switchr_release",
            "SWITCHR_KEY_PASSWORD" to "stub-key-secret",
        )

        val res = runBashInDir(
            command = listOf(
                "bash",
                File(harness.workspaceDir, "scripts/release.sh").absolutePath,
                "--out-dir",
                harness.outDir.absolutePath,
                "--version-name",
                "1.2.3",
                "--version-code",
                "10203",
            ),
            workingDir = harness.workspaceDir,
            envOverrides = env,
        )
        assertEquals("release.sh must succeed in isolated harness: ${res.output}", 0, res.exitCode)
        assertTrue(res.output.contains("[PASS] Signed release APK published:"))
        assertTrue(res.output.contains("[PASS] Release SHA-256 sidecar published:"))

        val finalApk = File(harness.outDir, "Switchr-v1.2.3-release.apk")
        val finalSha = File(harness.outDir, "Switchr-v1.2.3-release.apk.sha256")
        assertTrue("Final release APK missing", finalApk.isFile && finalApk.length() > 0L)
        assertTrue("Final release .sha256 sidecar missing", finalSha.isFile && finalSha.length() > 0L)

        assertEquals(
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.OTHERS_READ,
            ),
            Files.getPosixFilePermissions(finalSha.toPath()),
        )

        val sidecarContent = finalSha.readText()
        assertTrue(
            "Sidecar must follow GNU coreutils basename-only format, got: '$sidecarContent'",
            Regex("""^[0-9a-f]{64}  Switchr-v1\.2\.3-release\.apk\n$""").matches(sidecarContent),
        )
        assertFalse("Sidecar must not contain directory slashes or host paths", sidecarContent.contains('/'))
        assertTrue(
            "No .tmp.* files may remain in outDir",
            harness.outDir.listFiles()?.none { it.name.contains(".tmp.") } == true,
        )

        val verifyChecksum = runBashInDir(
            command = listOf("sha256sum", "-c", finalSha.name),
            workingDir = harness.outDir,
        )
        assertEquals("sha256sum -c must verify sidecar: ${verifyChecksum.output}", 0, verifyChecksum.exitCode)
    }

    @Test
    fun releaseScriptRollsBackApkAndStaleSidecarOnMetadataMismatchOrDigestFailure() {
        val basePath = System.getenv("PATH").orEmpty()

        // Counterexample A: metadata versionName mismatch fails before publishing APK or sidecar
        val mismatchHarness = prepareIsolatedReleaseHarness("mismatch")
        val mismatchRes = runBashInDir(
            command = listOf(
                "bash",
                File(mismatchHarness.workspaceDir, "scripts/release.sh").absolutePath,
                "--out-dir",
                mismatchHarness.outDir.absolutePath,
                "--version-name",
                "1.2.3",
                "--version-code",
                "10203",
            ),
            workingDir = mismatchHarness.workspaceDir,
            envOverrides = mapOf(
                "PATH" to "${mismatchHarness.stubBinDir.absolutePath}:$basePath",
                "XDG_RUNTIME_DIR" to mismatchHarness.runtimeDir.absolutePath,
                "FAKE_REPO_ROOT" to mismatchHarness.workspaceDir.absolutePath,
                "STUB_METADATA_VERSION_NAME" to "9.9.9",
                "STUB_METADATA_VERSION_CODE" to "10203",
                "SWITCHR_KEYSTORE_PATH" to mismatchHarness.keystoreFile.absolutePath,
                "SWITCHR_KEYSTORE_PASSWORD" to "stub-store-secret",
                "SWITCHR_KEY_ALIAS" to "switchr_release",
                "SWITCHR_KEY_PASSWORD" to "stub-key-secret",
            ),
        )
        assertNotEquals("Metadata mismatch must fail closed", 0, mismatchRes.exitCode)
        assertTrue(
            "outDir must remain clean after metadata mismatch",
            mismatchHarness.outDir.listFiles()?.isEmpty() == true,
        )

        // Counterexample B: sha256sum failure in Step G rolls back newly moved APK and stale .sha256
        val realSha256sum = basePath
            .split(File.pathSeparator)
            .map { File(it, "sha256sum") }
            .firstOrNull { it.isFile && it.canExecute() }
            ?.absolutePath
            ?: "/usr/bin/sha256sum"

        for (mode in listOf("fail", "malformed")) {
            val digestHarness = prepareIsolatedReleaseHarness("digest-$mode")
            val staleSidecar = File(digestHarness.outDir, "Switchr-v1.2.3-release.apk.sha256").apply {
                writeText("0".repeat(64) + "  Switchr-v1.2.3-release.apk\n")
            }
            assertTrue(staleSidecar.isFile)

            createExecutableFileIn(
                digestHarness.stubBinDir,
                "sha256sum",
                """
                if [[ "${'$'}*" == *"Switchr-v1.2.3-release.apk"* ]]; then
                    if [[ "${'$'}{STUB_SHA256_MODE:-fail}" == "malformed" ]]; then
                        echo "NOT_A_VALID_SHA256  Switchr-v1.2.3-release.apk"
                        exit 0
                    fi
                    echo "simulated sha256sum failure" >&2
                    exit 1
                fi
                exec "$realSha256sum" "${'$'}@"
                """.trimIndent(),
            )

            val digestRes = runBashInDir(
                command = listOf(
                    "bash",
                    File(digestHarness.workspaceDir, "scripts/release.sh").absolutePath,
                    "--out-dir",
                    digestHarness.outDir.absolutePath,
                    "--version-name",
                    "1.2.3",
                    "--version-code",
                    "10203",
                ),
                workingDir = digestHarness.workspaceDir,
                envOverrides = mapOf(
                    "PATH" to "${digestHarness.stubBinDir.absolutePath}:$basePath",
                    "XDG_RUNTIME_DIR" to digestHarness.runtimeDir.absolutePath,
                    "FAKE_REPO_ROOT" to digestHarness.workspaceDir.absolutePath,
                    "STUB_METADATA_VERSION_NAME" to "1.2.3",
                    "STUB_METADATA_VERSION_CODE" to "10203",
                    "STUB_SHA256_MODE" to mode,
                    "SWITCHR_KEYSTORE_PATH" to digestHarness.keystoreFile.absolutePath,
                    "SWITCHR_KEYSTORE_PASSWORD" to "stub-store-secret",
                    "SWITCHR_KEY_ALIAS" to "switchr_release",
                    "SWITCHR_KEY_PASSWORD" to "stub-key-secret",
                ),
            )
            assertNotEquals("Digest $mode in Step G must fail closed", 0, digestRes.exitCode)
            assertTrue(
                "Rollback must remove pending APK, stale .sha256, and temps (mode=$mode)",
                digestHarness.outDir.listFiles()?.isEmpty() == true,
            )
        }
    }

    // --- .github/workflows/release.yml security & SemVer validation tests ---

    private fun extractYamlRunBlocks(yaml: String): List<String> {
        val lines = yaml.lines()
        val blocks = mutableListOf<String>()
        val runHeaderRegex = Regex("""^(\s*)(?:-\s*)?run:\s*(.*)$""")
        var idx = 0
        while (idx < lines.size) {
            val match = runHeaderRegex.matchEntire(lines[idx])
            if (match == null) {
                idx++
                continue
            }
            val keyIndent = lines[idx].indexOf("run:")
            val rhs = match.groupValues[2].trim()
            if (rhs.startsWith("|") || rhs.startsWith(">")) {
                val body = mutableListOf<String>()
                idx++
                while (idx < lines.size) {
                    val line = lines[idx]
                    if (line.isBlank()) {
                        body += line
                        idx++
                        continue
                    }
                    val indent = line.indexOfFirst { !it.isWhitespace() }
                    if (indent <= keyIndent) {
                        break
                    }
                    body += line
                    idx++
                }
                blocks += body.joinToString("\n")
            } else {
                blocks += rhs
                idx++
            }
        }
        return blocks
    }

    private fun extractStepRunScript(yaml: String, stepId: String): String {
        val lines = yaml.lines()
        val idRegex = Regex("""^\s*(?:-\s*)?id:\s*${Regex.escape(stepId)}\s*$""")
        val idIndex = lines.indexOfFirst { idRegex.matches(it) }
        assertTrue("Missing step with id '$stepId' in release.yml", idIndex >= 0)

        val stepIndent = lines[idIndex].indexOfFirst { !it.isWhitespace() }
        var runStartIndex = -1
        for (i in (idIndex + 1) until lines.size) {
            val line = lines[i]
            if (line.isNotBlank()) {
                val trimmed = line.trimStart()
                val indent = line.length - trimmed.length
                if (trimmed.startsWith("- ") && indent < stepIndent) {
                    break
                }
            }
            if (Regex("""^\s*run:\s*\|.*$""").matches(line)) {
                runStartIndex = i
                break
            }
        }
        assertTrue("Missing multiline run block for step '$stepId'", runStartIndex >= 0)

        val runKeyIndent = lines[runStartIndex].indexOf("run:")
        val rawBody = mutableListOf<String>()
        for (i in (runStartIndex + 1) until lines.size) {
            val line = lines[i]
            if (line.isBlank()) {
                rawBody += ""
                continue
            }
            val indent = line.indexOfFirst { !it.isWhitespace() }
            if (indent <= runKeyIndent) {
                break
            }
            rawBody += line
        }
        val minIndent = rawBody
            .filter { it.isNotBlank() }
            .minOf { line -> line.indexOfFirst { !it.isWhitespace() } }
        return rawBody.joinToString("\n") { line ->
            if (line.length >= minIndent) line.substring(minIndent) else ""
        }
    }

    private fun assertReleaseWorkflowValid(yaml: String) {
        assertTrue(
            "release.yml must trigger on push SemVer tags 'v*.*.*'",
            Regex("""tags:\s*\n\s*-\s*['"]?v\*\.\*\.\*['"]?""").containsMatchIn(yaml),
        )
        assertTrue(
            "release.yml must support workflow_dispatch",
            Regex("""^\s*workflow_dispatch:""", RegexOption.MULTILINE).containsMatchIn(yaml),
        )
        assertTrue(
            "release.yml must scope permissions to contents: write",
            Regex("""permissions:\s*\n\s*contents:\s*write\b""").containsMatchIn(yaml),
        )
        assertFalse(
            "release.yml must never grant write-all permissions",
            yaml.contains("write-all"),
        )
        assertTrue(
            "release.yml concurrency must set cancel-in-progress: false",
            yaml.contains("cancel-in-progress: false"),
        )

        val runBlocks = extractYamlRunBlocks(yaml)
        assertTrue("Expected at least 4 run blocks in release.yml", runBlocks.size >= 4)
        for ((idx, block) in runBlocks.withIndex()) {
            assertFalse(
                "Script injection forbidden: \${{ ... }} found inside run block #$idx",
                block.contains("\${{"),
            )
        }

        val usesActions = Regex("""^\s*(?:-\s*)?uses:\s*(\S+)""", RegexOption.MULTILINE)
            .findAll(yaml)
            .map { it.groupValues[1] }
            .toList()
        assertTrue("release.yml must use actions/checkout@v4", usesActions.isNotEmpty())
        assertTrue(
            "Only actions/checkout@v4 is permitted in release.yml, found: $usesActions",
            usesActions.all { it == "actions/checkout@v4" },
        )

        val cleanupStepRegex = Regex(
            """-\s*name:\s*Remove temporary release keystore[\s\S]*?(?=\n\s*-\s*name:|\z)""",
        )
        val cleanupStep = cleanupStepRegex.find(yaml)?.value
            ?: throw AssertionError("Missing keystore cleanup step in release.yml")
        assertTrue(
            "Keystore cleanup step must run with if: always()",
            Regex("""^\s*if:\s*always\(\s*\)\s*$""", RegexOption.MULTILINE).containsMatchIn(cleanupStep),
        )
        assertTrue(
            "Keystore cleanup step must delete KEYSTORE_FILE",
            cleanupStep.contains("""rm -f "${'$'}KEYSTORE_FILE""""),
        )

        assertTrue(yaml.contains("umask 077"))
        assertTrue(yaml.contains("""chmod 0600 "${'$'}KEYSTORE_FILE""""))
        assertTrue(yaml.contains("unset SWITCHR_KEYSTORE_BASE64"))
        assertTrue(
            yaml.contains(
                """bash scripts/release.sh --version-name "${'$'}VERSION_NAME" --version-code "${'$'}VERSION_CODE"""",
            ),
        )
        assertTrue(
            yaml.contains(
                """(cd dist && sha256sum -c "Switchr-v${'$'}{VERSION_NAME}-release.apk.sha256")""",
            ),
        )

        val publishStepRegex = Regex(
            """-\s*name:\s*Publish GitHub Release[\s\S]*?(?=\n\s*-\s*name:|\z)""",
        )
        val publishStep = publishStepRegex.find(yaml)?.value
            ?: throw AssertionError("Missing Publish GitHub Release step in release.yml")
        assertTrue("Publish step must invoke gh release create", publishStep.contains("gh release create"))
        assertTrue("Publish step must enforce --verify-tag", publishStep.contains("--verify-tag"))
        assertTrue("Publish step must attach APK asset", publishStep.contains("\"\$APK_FILE\""))
        assertTrue("Publish step must attach .sha256 sidecar asset", publishStep.contains("\"\$SHA_FILE\""))
        assertTrue("Publish step must generate release notes", publishStep.contains("--generate-notes"))
    }

    private fun assertReleaseWorkflowRejected(yaml: String, caseName: String) {
        try {
            assertReleaseWorkflowValid(yaml)
            fail("Expected release.yml validator to reject counterexample: $caseName")
        } catch (_: AssertionError) {
            // Expected rejection
        }
    }

    @Test
    fun githubReleaseWorkflowEnforcesSecurityInvariantsAndRejectsCounterexamples() {
        val workflowFile = File(repoRoot(), ".github/workflows/release.yml")
        assertTrue(".github/workflows/release.yml missing", workflowFile.isFile)
        val validYaml = workflowFile.readText()

        assertReleaseWorkflowValid(validYaml)

        val mutations = listOf(
            "script injection \${{ }} inside run block" to validYaml.replace(
                "bash scripts/release.sh --version-name \"\$VERSION_NAME\" --version-code \"\$VERSION_CODE\"",
                "echo \${{ github.ref_name }} && bash scripts/release.sh --version-name \"\$VERSION_NAME\" --version-code \"\$VERSION_CODE\"",
            ),
            "missing if: always() on keystore cleanup" to validYaml.replace(
                "      - name: Remove temporary release keystore\n        if: always()",
                "      - name: Remove temporary release keystore",
            ),
            "excessive write-all permissions" to validYaml.replace(
                "permissions:\n  contents: write",
                "permissions: write-all",
            ),
            "third-party unpinned release action" to validYaml.replace(
                "      - name: Publish GitHub Release",
                "      - name: Third party release\n        uses: softprops/action-gh-release@v2\n      - name: Publish GitHub Release",
            ),
            "missing --verify-tag in gh release create" to validYaml.replace(
                "            --verify-tag \\\n",
                "",
            ),
            "missing .sha256 asset in gh release create" to validYaml.replace(
                "            \"\$SHA_FILE\" \\\n",
                "",
            ),
        )
        for ((name, mutated) in mutations) {
            assertNotEquals("Mutation must modify release.yml: $name", validYaml, mutated)
            assertReleaseWorkflowRejected(mutated, name)
        }

        val metaScript = extractStepRunScript(validYaml, "meta")
        val metaScriptFile = createExecutableStub("meta-step-runner.sh", metaScript)

        fun runMetaStep(env: Map<String, String>): Pair<CommandResult, Map<String, String>> {
            val outputFile = tempFolder.newFile("gh-output-${System.nanoTime()}.txt")
            val fullEnv = mapOf(
                "GITHUB_OUTPUT" to outputFile.absolutePath,
                "EVENT_NAME" to "",
                "REF_NAME" to "",
                "REF_TYPE" to "",
                "INPUT_REF_TAG" to "",
                "INPUT_VERSION_NAME" to "",
                "INPUT_VERSION_CODE" to "",
            ) + env
            val res = runBashInDir(
                command = listOf("bash", metaScriptFile.absolutePath),
                workingDir = tempFolder.root,
                envOverrides = fullEnv,
            )
            val parsedOutputs = outputFile.readLines()
                .filter { it.contains('=') }
                .associate { line ->
                    val idx = line.indexOf('=')
                    line.substring(0, idx) to line.substring(idx + 1)
                }
            return res to parsedOutputs
        }

        // Happy paths
        val (push101Res, push101Out) = runMetaStep(
            mapOf("EVENT_NAME" to "push", "REF_TYPE" to "tag", "REF_NAME" to "v1.0.1"),
        )
        assertEquals("push v1.0.1 must succeed: ${push101Res.output}", 0, push101Res.exitCode)
        assertEquals("refs/tags/v1.0.1", push101Out["tag_ref"])
        assertEquals("v1.0.1", push101Out["tag_name"])
        assertEquals("1.0.1", push101Out["version_name"])
        assertEquals("10001", push101Out["version_code"])

        val (push2159Res, push2159Out) = runMetaStep(
            mapOf("EVENT_NAME" to "push", "REF_TYPE" to "tag", "REF_NAME" to "v2.15.9"),
        )
        assertEquals("push v2.15.9 must succeed: ${push2159Res.output}", 0, push2159Res.exitCode)
        assertEquals("2.15.9", push2159Out["version_name"])
        assertEquals("21509", push2159Out["version_code"])

        val (dispatchRes, dispatchOut) = runMetaStep(
            mapOf(
                "EVENT_NAME" to "workflow_dispatch",
                "REF_TYPE" to "branch",
                "REF_NAME" to "main",
                "INPUT_REF_TAG" to "v1.0.1",
            ),
        )
        assertEquals("workflow_dispatch ref_tag=v1.0.1 must succeed: ${dispatchRes.output}", 0, dispatchRes.exitCode)
        assertEquals("refs/tags/v1.0.1", dispatchOut["tag_ref"])
        assertEquals("1.0.1", dispatchOut["version_name"])
        assertEquals("10001", dispatchOut["version_code"])

        val (dispatch100Res, dispatch100Out) = runMetaStep(
            mapOf(
                "EVENT_NAME" to "workflow_dispatch",
                "REF_TYPE" to "branch",
                "REF_NAME" to "main",
                "INPUT_REF_TAG" to "v1.0.0",
                "INPUT_VERSION_CODE" to "1",
            ),
        )
        assertEquals("workflow_dispatch v1.0.0 with version_code=1 must succeed: ${dispatch100Res.output}", 0, dispatch100Res.exitCode)
        assertEquals("1.0.0", dispatch100Out["version_name"])
        assertEquals("1", dispatch100Out["version_code"])

        // Counterexamples
        val injectionSentinel = File(tempFolder.root, "meta-injection-sentinel")
        val badMetaCases = listOf(
            "pre-release tag" to mapOf("EVENT_NAME" to "push", "REF_TYPE" to "tag", "REF_NAME" to "v1.0.1-rc1"),
            "build metadata tag" to mapOf("EVENT_NAME" to "push", "REF_TYPE" to "tag", "REF_NAME" to "v1.0.1+build1"),
            "MINOR > 99" to mapOf("EVENT_NAME" to "push", "REF_TYPE" to "tag", "REF_NAME" to "v1.100.0"),
            "PATCH > 99" to mapOf("EVENT_NAME" to "push", "REF_TYPE" to "tag", "REF_NAME" to "v1.0.100"),
            "MINOR overflow attempt" to mapOf(
                "EVENT_NAME" to "push",
                "REF_TYPE" to "tag",
                "REF_NAME" to "v1.99999999999999999999.0",
            ),
            "leading zeros" to mapOf("EVENT_NAME" to "push", "REF_TYPE" to "tag", "REF_NAME" to "v01.0.1"),
            "versionCode < 2 (v0.0.1)" to mapOf("EVENT_NAME" to "push", "REF_TYPE" to "tag", "REF_NAME" to "v0.0.1"),
            "versionCode < 2 (v0.0.0)" to mapOf("EVENT_NAME" to "push", "REF_TYPE" to "tag", "REF_NAME" to "v0.0.0"),
            "non-1.0.0 with version_code=1" to mapOf(
                "EVENT_NAME" to "workflow_dispatch",
                "REF_TYPE" to "branch",
                "REF_NAME" to "main",
                "INPUT_REF_TAG" to "v1.0.1",
                "INPUT_VERSION_CODE" to "1",
            ),
            "ref_tag vs version_name mismatch" to mapOf(
                "EVENT_NAME" to "workflow_dispatch",
                "REF_TYPE" to "branch",
                "REF_NAME" to "main",
                "INPUT_REF_TAG" to "v1.2.0",
                "INPUT_VERSION_NAME" to "1.2.1",
            ),
            "command injection in tag" to mapOf(
                "EVENT_NAME" to "push",
                "REF_TYPE" to "tag",
                "REF_NAME" to "v1.0.1\$(touch ${injectionSentinel.absolutePath})",
            ),
        )
        for ((caseName, env) in badMetaCases) {
            val (badRes, badOut) = runMetaStep(env)
            assertNotEquals("Expected meta step to reject '$caseName'", 0, badRes.exitCode)
            assertTrue("Rejected meta step must emit no outputs for '$caseName'", badOut.isEmpty())
        }
        assertFalse("Injection sentinel must never be created", injectionSentinel.exists())
    }

    // --- deploy.sh counterexamples & happy path (8 cases) ---

    @Test
    fun deployRejectsMissingApkWithAndWithoutDryRunWithoutCallingAdb() {
        val logFile = File(tempFolder.root, "adb-missing-apk.log")
        val adbStub = createExecutableStub(
            "adb-log-1",
            """echo "${'$'}*" >> "${logFile.absolutePath}"""",
        )
        val missingApk = File(tempFolder.root, "missing.apk")

        val normalRes = runScript(
            "scripts/deploy.sh",
            listOf("--apk", missingApk.absolutePath),
            mapOf("ADB_BIN" to adbStub.absolutePath),
        )
        assertNotEquals(0, normalRes.exitCode)

        val dryRes = runScript(
            "scripts/deploy.sh",
            listOf("--dry-run", "--apk", missingApk.absolutePath),
            mapOf("ADB_BIN" to adbStub.absolutePath),
        )
        assertNotEquals(0, dryRes.exitCode)
        assertTrue("ADB must not be invoked when APK is missing", !logFile.exists() || logFile.readText().isEmpty())
    }

    @Test
    fun deployRejectsInvalidFlagsMissingValuesAndBadPortsWithoutCallingAdb() {
        val apk = createNonEmptyApk()
        val logFile = File(tempFolder.root, "adb-bad-args.log")
        val adbStub = createExecutableStub(
            "adb-log-2",
            """echo "${'$'}*" >> "${logFile.absolutePath}"""",
        )
        val env = mapOf("ADB_BIN" to adbStub.absolutePath)

        val badInvocations = listOf(
            listOf("--invalid", "--apk", apk.absolutePath),
            listOf("--serial", "--dry-run", "--apk", apk.absolutePath),
            listOf("--connect", "192.168.1.50:0", "--apk", apk.absolutePath),
            listOf("--connect", "192.168.1.50:70000", "--apk", apk.absolutePath),
            listOf("--connect", "192.168.1.50", "--apk", apk.absolutePath),
        )

        for (args in badInvocations) {
            val res = runScript("scripts/deploy.sh", args, env)
            assertNotEquals("Expected failure for args=$args", 0, res.exitCode)
        }
        assertTrue("ADB must not be invoked on invalid args", !logFile.exists() || logFile.readText().isEmpty())
    }

    @Test
    fun deployAbortsWhenConnectPrintsFailedEvenWithZeroExit() {
        val apk = createNonEmptyApk()
        val logFile = File(tempFolder.root, "adb-connect-fail.log")
        val adbStub = createExecutableStub(
            "adb-connect-fail",
            """
            echo "${'$'}*" >> "${logFile.absolutePath}"
            if [[ "${'$'}{1:-}" == "connect" ]]; then
                echo "failed to connect to 192.168.1.50:5555"
                exit 0
            fi
            exit 0
            """.trimIndent(),
        )

        val res = runScript(
            "scripts/deploy.sh",
            listOf("--connect", "192.168.1.50:5555", "--apk", apk.absolutePath),
            mapOf("ADB_BIN" to adbStub.absolutePath),
        )
        assertNotEquals(0, res.exitCode)
        val calls = logFile.readLines()
        assertEquals(listOf("connect 192.168.1.50:5555"), calls)
    }

    @Test
    fun deployAbortsWhenDeviceStateIsOfflineOrUnauthorized() {
        val apk = createNonEmptyApk()
        for (badState in listOf("offline", "unauthorized")) {
            val logFile = File(tempFolder.root, "adb-state-$badState.log")
            val adbStub = createExecutableStub(
                "adb-state-$badState",
                """
                echo "${'$'}*" >> "${logFile.absolutePath}"
                if [[ " ${'$'}* " == *" get-state "* ]]; then
                    echo "$badState"
                    exit 0
                fi
                exit 0
                """.trimIndent(),
            )
            val res = runScript(
                "scripts/deploy.sh",
                listOf("--serial", "PIXEL9", "--apk", apk.absolutePath),
                mapOf("ADB_BIN" to adbStub.absolutePath),
            )
            assertNotEquals(0, res.exitCode)
            val calls = logFile.readLines()
            assertEquals(listOf("-s PIXEL9 get-state"), calls)
        }
    }

    @Test
    fun deployAbortsBeforeLaunchWhenInstallLacksSuccess() {
        val apk = createNonEmptyApk()
        val logFile = File(tempFolder.root, "adb-install-fail.log")
        val adbStub = createExecutableStub(
            "adb-install-fail",
            """
            echo "${'$'}*" >> "${logFile.absolutePath}"
            if [[ " ${'$'}* " == *" get-state "* ]]; then
                echo "device"
            elif [[ " ${'$'}* " == *" install "* ]]; then
                echo "Failure [INSTALL_FAILED_USER_RESTRICTED]"
            fi
            exit 0
            """.trimIndent(),
        )

        val res = runScript(
            "scripts/deploy.sh",
            listOf("--serial", "PIXEL9", "--apk", apk.absolutePath),
            mapOf("ADB_BIN" to adbStub.absolutePath),
        )
        assertNotEquals(0, res.exitCode)
        val calls = logFile.readLines()
        assertEquals(2, calls.size)
        assertTrue(calls.none { it.contains("am start") })
    }

    @Test
    fun deployAbortsWhenActivityLaunchPrintsError() {
        val apk = createNonEmptyApk()
        val adbStub = createExecutableStub(
            "adb-launch-error",
            """
            if [[ " ${'$'}* " == *" get-state "* ]]; then
                echo "device"
            elif [[ " ${'$'}* " == *" install "* ]]; then
                echo "Success"
            elif [[ " ${'$'}* " == *" am start "* ]]; then
                echo "Error: Activity class {com.switchr.app/com.switchr.app.ui.MainActivity} does not exist."
            fi
            exit 0
            """.trimIndent(),
        )

        val res = runScript(
            "scripts/deploy.sh",
            listOf("--serial", "PIXEL9", "--apk", apk.absolutePath),
            mapOf("ADB_BIN" to adbStub.absolutePath),
        )
        assertNotEquals(0, res.exitCode)
    }

    @Test
    fun deployDryRunSucceedsWithoutInvokingAdb() {
        val apk = createNonEmptyApk()
        val logFile = File(tempFolder.root, "adb-dry-run.log")
        val adbStub = createExecutableStub(
            "adb-dry-run",
            """echo "${'$'}*" >> "${logFile.absolutePath}"""",
        )

        val res = runScript(
            "scripts/deploy.sh",
            listOf("--dry-run", "--connect", "192.168.1.50:5555", "--apk", apk.absolutePath),
            mapOf("ADB_BIN" to adbStub.absolutePath),
        )
        assertEquals(0, res.exitCode)
        assertTrue(res.output.contains("[DRY-RUN]"))
        assertTrue("ADB must not be invoked during --dry-run", !logFile.exists() || logFile.readText().isEmpty())
    }

    @Test
    fun deployHappyPathExecutesOrderedAdbPipeline() {
        val apk = createNonEmptyApk()
        val logFile = File(tempFolder.root, "adb-happy.log")
        val adbStub = createExecutableStub(
            "adb-happy",
            """
            echo "${'$'}*" >> "${logFile.absolutePath}"
            if [[ "${'$'}{1:-}" == "connect" ]]; then
                echo "connected to 192.168.1.50:5555"
            elif [[ " ${'$'}* " == *" get-state "* ]]; then
                echo "device"
            elif [[ " ${'$'}* " == *" install "* ]]; then
                echo "Performing Streamed Install"
                echo "Success"
            elif [[ " ${'$'}* " == *" am start "* ]]; then
                echo "Starting: Intent { cmp=com.switchr.app/.ui.MainActivity }"
            fi
            exit 0
            """.trimIndent(),
        )

        val res = runScript(
            "scripts/deploy.sh",
            listOf("--connect", "192.168.1.50:5555", "--apk", apk.absolutePath),
            mapOf("ADB_BIN" to adbStub.absolutePath),
        )
        assertEquals(0, res.exitCode)
        val calls = logFile.readLines()
        assertEquals(
            listOf(
                "connect 192.168.1.50:5555",
                "-s 192.168.1.50:5555 get-state",
                "-s 192.168.1.50:5555 install -r ${apk.absolutePath}",
                "-s 192.168.1.50:5555 shell am start -n com.switchr.app/.ui.MainActivity",
            ),
            calls,
        )
    }
}
