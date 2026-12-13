package com.switchr.app.scripts

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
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

    private fun createExecutableStub(name: String, body: String): File {
        val script = tempFolder.newFile(name)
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
