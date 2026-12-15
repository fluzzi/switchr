package com.switchr.app.manifest

import java.io.File
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertFalse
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
        assertFalse(".gitignore must NOT reference .agents", gitignoreLines.any { it.contains(".agents") })
        assertFalse(".gitignore must NOT reference AGENTS.md", gitignoreLines.any { it.contains("AGENTS.md") })

        val filesToScanForHardcodedRoot = listOf(
            File(root, "GEMINI.md"),
            File(root, "Dockerfile.build"),
            File(root, "scripts/verify.sh"),
            File(root, "scripts/deploy.sh"),
            File(root, "app/build.gradle.kts"),
        )
        val forbiddenPrefix = "/home/" + "fluzzi32/git/switchr"
        for (file in filesToScanForHardcodedRoot) {
            assertTrue("Missing governance/build file: ${file.name}", file.isFile)
            assertFalse(
                "Hardcoded machine path found in ${file.name}",
                file.readText().contains(forbiddenPrefix),
            )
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
            validManifest.replace(Regex("""<queries>[\s\S]*?</queries>"""), ""),
            "missing <queries>",
        )
        assertManifestRejected(
            validManifest.replace("android.permission.PACKAGE_USAGE_STATS", "android.permission.CAMERA"),
            "missing PACKAGE_USAGE_STATS",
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
