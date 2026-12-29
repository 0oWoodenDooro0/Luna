import java.io.File

fun findKotlinSourceRoots(
    projectRoot: File,
    parentDirName: String,
): List<File> =
    projectRoot
        .walkTopDown()
        .onEnter { dir ->
            val name = dir.name
            !name.startsWith(".") && name != "build"
        }.filter { dir ->
            dir.isDirectory &&
                dir.name == "kotlin" &&
                dir.parentFile?.name == parentDirName
        }.toList()

fun findClosingBraceIndex(str: String): Int {
    var depth = 0
    var inside = false
    for (i in str.indices) {
        when (str[i]) {
            '{' -> {
                depth++
                inside = true
            }

            '}' -> {
                depth--
                if (inside && depth == 0) return i
            }
        }
    }
    return -1
}

fun skipWsAndComments(
    text: String,
    startIdx: Int,
    startLine: Int,
): Pair<Int, Int> {
    var idx = startIdx
    var line = startLine
    val n = text.length
    while (idx < n) {
        val c = text[idx]
        when {
            c == '\n' -> {
                line++
                idx++
            }
            c == ' ' || c == '\t' || c == '\r' -> idx++
            text.startsWith("//", idx) -> {
                while (idx < n && text[idx] != '\n') idx++
            }
            text.startsWith("/*", idx) -> {
                var depth = 1
                idx += 2
                while (idx < n && depth > 0) {
                    when {
                        text.startsWith("/*", idx) -> {
                            depth++
                            idx += 2
                        }
                        text.startsWith("*/", idx) -> {
                            depth--
                            idx += 2
                        }
                        else -> {
                            if (text[idx] == '\n') line++
                            idx++
                        }
                    }
                }
            }
            else -> break
        }
    }
    return idx to line
}

fun skipStringOrChar(
    text: String,
    startIdx: Int,
    startLine: Int,
): Pair<Int, Int> {
    var idx = startIdx
    var line = startLine
    val n = text.length
    if (text.startsWith("\"\"\"", idx)) {
        idx += 3
        while (idx < n) {
            if (text.startsWith("\"\"\"", idx)) {
                idx += 3
                break
            }
            if (text[idx] == '\n') line++
            idx++
        }
        return idx to line
    }
    val quote = text[idx]
    idx++
    while (idx < n) {
        val c = text[idx]
        if (c == '\\') {
            idx += 2
            continue
        }
        if (c == '\n') line++
        if (c == quote) {
            idx++
            break
        }
        idx++
    }
    return idx to line
}

fun findBareBooleanAssertions(text: String): List<Int> {
    val n = text.length
    var i = 0
    var line = 1
    val violationLines = mutableListOf<Int>()

    while (i < n) {
        val c = text[i]
        when {
            c == '\n' -> {
                line++
                i++
            }
            text.startsWith("//", i) -> {
                while (i < n && text[i] != '\n') i++
            }
            text.startsWith("/*", i) -> {
                val (nextIdx, nextLine) = skipWsAndComments(text, i, line)
                i = nextIdx
                line = nextLine
            }
            c == '"' || c == '\'' -> {
                val (nextIdx, nextLine) = skipStringOrChar(text, i, line)
                i = nextIdx
                line = nextLine
            }
            text.startsWith("assertTrue", i) || text.startsWith("assertFalse", i) -> {
                val kw = if (text.startsWith("assertTrue", i)) "assertTrue" else "assertFalse"
                val prevOk = i == 0 || (!text[i - 1].isLetterOrDigit() && text[i - 1] != '_')
                val afterKw = i + kw.length
                val nextOk = afterKw < n && (!text[afterKw].isLetterOrDigit() && text[afterKw] != '_')
                if (prevOk && nextOk) {
                    val callLine = line
                    val (openParenIdx, openLine) = skipWsAndComments(text, afterKw, line)
                    if (openParenIdx < n && text[openParenIdx] == '(') {
                        var j = openParenIdx + 1
                        var jLine = openLine
                        var parenDepth = 1
                        var bracketDepth = 0
                        var braceDepth = 0
                        var argCount = 0
                        var hasToken = false

                        while (j < n && parenDepth > 0) {
                            val ch = text[j]
                            when {
                                ch == '\n' -> {
                                    jLine++
                                    j++
                                }
                                ch == ' ' || ch == '\t' || ch == '\r' -> j++
                                text.startsWith("//", j) || text.startsWith("/*", j) -> {
                                    val (nj, nl) = skipWsAndComments(text, j, jLine)
                                    j = nj
                                    jLine = nl
                                }
                                ch == '"' || ch == '\'' -> {
                                    hasToken = true
                                    val (nj, nl) = skipStringOrChar(text, j, jLine)
                                    j = nj
                                    jLine = nl
                                }
                                ch == '(' -> {
                                    hasToken = true
                                    parenDepth++
                                    j++
                                }
                                ch == ')' -> {
                                    parenDepth--
                                    if (parenDepth == 0) {
                                        if (hasToken) argCount++
                                        j++
                                        break
                                    }
                                    hasToken = true
                                    j++
                                }
                                ch == '[' -> {
                                    hasToken = true
                                    bracketDepth++
                                    j++
                                }
                                ch == ']' -> {
                                    hasToken = true
                                    bracketDepth = maxOf(0, bracketDepth - 1)
                                    j++
                                }
                                ch == '{' -> {
                                    hasToken = true
                                    braceDepth++
                                    j++
                                }
                                ch == '}' -> {
                                    hasToken = true
                                    braceDepth = maxOf(0, braceDepth - 1)
                                    j++
                                }
                                ch == ',' && parenDepth == 1 && bracketDepth == 0 && braceDepth == 0 -> {
                                    if (hasToken) argCount++
                                    hasToken = false
                                    j++
                                }
                                else -> {
                                    hasToken = true
                                    j++
                                }
                            }
                        }

                        val (afterCloseIdx, _) = skipWsAndComments(text, j, jLine)
                        val hasTrailingLambda = afterCloseIdx < n && text[afterCloseIdx] == '{'
                        if (argCount < 2 && !hasTrailingLambda) {
                            violationLines.add(callLine)
                        }
                        i = afterKw
                        continue
                    }
                }
                i++
            }
            else -> i++
        }
    }
    return violationLines
}

fun checkBoundedSingletonCollections(projectRoot: File): List<String> {
    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    if (mainRoots.isEmpty()) return listOf("At least one src/main/kotlin directory must exist")

    val violations = mutableListOf<String>()
    val objectRegex = Regex("""(?m)^(?:\s*internal|\s*public)?\s*object\s+(\w+)""")
    val daemonClassRegex =
        Regex(
            """(?m)^(?:(?:public|internal|private|open|abstract|sealed|final)\s+)*class\s+(\w+(?:Service|Store|Cache|Registry|Manager|Coordinator|Tracker|Limiter|Resolver|Provider|Handler|Plugin))\b""",
        )
    val unboundedPatterns =
        listOf(
            Regex("""(?m)^[ \t]{2,4}(?:private\s+|internal\s+|public\s+)?val\s+(\w+)(?:\s*:\s*[^=]+)?\s*=\s*ConcurrentHashMap\.newKeySet"""),
            Regex("""(?m)^[ \t]{2,4}(?:private\s+|internal\s+|public\s+)?val\s+(\w+)(?:\s*:\s*[^=]+)?\s*=\s*ConcurrentHashMap<"""),
            Regex("""(?m)^[ \t]{2,4}(?:private\s+|internal\s+|public\s+)?val\s+(\w+)(?:\s*:\s*[^=]+)?\s*=\s*mutableSetOf<"""),
            Regex("""(?m)^[ \t]{2,4}(?:private\s+|internal\s+|public\s+)?val\s+(\w+)(?:\s*:\s*[^=]+)?\s*=\s*mutableMapOf<"""),
            Regex("""(?m)^[ \t]{2,4}(?:private\s+|internal\s+|public\s+)?val\s+(\w+)(?:\s*:\s*[^=]+)?\s*=\s*HashSet<"""),
            Regex("""(?m)^[ \t]{2,4}(?:private\s+|internal\s+|public\s+)?val\s+(\w+)(?:\s*:\s*[^=]+)?\s*=\s*HashMap<"""),
        )
    val allowedDaemonFields =
        setOf(
            "src/main/kotlin/luna/chatter/emoji/ChatterEmojiVisionResolver.kt#inFlight",
            "src/main/kotlin/luna/chatter/ChannelBurstRoundStore.kt#waiters",
        )

    mainRoots.forEach { root ->
        root.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
            for (match in objectRegex.findAll(text)) {
                val objectName = match.groupValues[1]
                val remaining = text.substring(match.range.first)
                val blockEnd = findClosingBraceIndex(remaining)
                val objectBody = if (blockEnd > 0) remaining.substring(0, blockEnd) else remaining

                val isBounded =
                    objectBody.contains("removeEldestEntry") ||
                        objectBody.contains("BoundedStatusCache")

                if (!isBounded) {
                    for (pattern in unboundedPatterns) {
                        for (f in pattern.findAll(objectBody)) {
                            val lineIndex = text.substring(0, match.range.first + f.range.first).count { it == '\n' } + 1
                            violations.add(
                                "[Rule 1: bounded-daemon-collections] $relPath:$lineIndex in object $objectName: " +
                                    "Unbounded collection '${f.value.trim()}' found. " +
                                    "Use a bounded LRU LinkedHashMap (override removeEldestEntry) or BoundedStatusCache.",
                            )
                        }
                    }
                }
            }
            for (match in daemonClassRegex.findAll(text)) {
                val className = match.groupValues[1]
                val remaining = text.substring(match.range.first)
                val blockEnd = findClosingBraceIndex(remaining)
                val classBody = if (blockEnd > 0) remaining.substring(0, blockEnd) else remaining

                val isBounded =
                    classBody.contains("removeEldestEntry") ||
                        classBody.contains("BoundedStatusCache")

                if (!isBounded) {
                    for (pattern in unboundedPatterns) {
                        for (f in pattern.findAll(classBody)) {
                            val fieldName = f.groupValues[1]
                            if ("$relPath#$fieldName" in allowedDaemonFields) continue
                            val lineIndex = text.substring(0, match.range.first + f.range.first).count { it == '\n' } + 1
                            violations.add(
                                "[Rule 1: bounded-daemon-collections] $relPath:$lineIndex in class $className: " +
                                    "Unbounded daemon collection '${f.value.trim()}' found. " +
                                    "Enforce LRU/TTL capacity bounds (override removeEldestEntry or BoundedStatusCache).",
                            )
                        }
                    }
                }
            }
        }
    }
    return violations
}

fun checkBrittleServiceTestAssertions(projectRoot: File): List<String> {
    val serviceTests =
        findKotlinSourceRoots(projectRoot, "test")
            .flatMap { root ->
                root.walkTopDown().filter { it.isFile && it.name.endsWith("ServiceTest.kt") }.toList()
            }
    if (serviceTests.isEmpty()) return listOf("At least one *ServiceTest.kt file must exist")

    val violations = mutableListOf<String>()
    val brittleAssertRegex =
        Regex("""assertEquals\s*\([^,]+,\s*(?:capturedInput|capturedInitialInput|input)\.content\s*\)""")

    serviceTests.forEach { file ->
        val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
        file.useLines { lines ->
            lines.forEachIndexed { index, line ->
                if (brittleAssertRegex.containsMatchIn(line)) {
                    violations.add(
                        "[Rule 2: brittle-service-test-assert] $relPath:${index + 1}: " +
                            "Brittle assertEquals on formatted transcript content found: '$line'. " +
                            "Use substring containment (assertTrue(content.contains(...), \"reason\")) instead.",
                    )
                }
            }
        }
    }
    return violations
}

fun checkJvmLegalTestNames(projectRoot: File): List<String> {
    val testRoots = findKotlinSourceRoots(projectRoot, "test")
    if (testRoots.isEmpty()) return listOf("At least one src/test/kotlin directory must exist")

    val violations = mutableListOf<String>()
    val illegalChars = listOf('<', '>', ':', '"', '/', '\\', '|', '?', '*', '.', ';', '[', ']')
    val testNameRegex = Regex("""fun\s+`([^`]+)`\s*\(""")

    testRoots.forEach { root ->
        root.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
            val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
            file.useLines { lines ->
                lines.forEachIndexed { index, line ->
                    val match = testNameRegex.find(line)
                    if (match != null) {
                        val testName = match.groupValues[1]
                        val foundIllegal = illegalChars.filter { it in testName }
                        if (foundIllegal.isNotEmpty()) {
                            violations.add(
                                "[Rule 3: jvm-legal-test-names] $relPath:${index + 1}: " +
                                    "Test name contains JVM-illegal characters $foundIllegal: '$testName'. " +
                                    "Use natural JVM-legal phrasing without punctuation.",
                            )
                        }
                    }
                }
            }
        }
    }
    return violations
}

fun checkDockerfileSubprojectParity(projectRoot: File): List<String> {
    val settingsFile = File(projectRoot, "settings.gradle.kts")
    if (!settingsFile.exists()) return listOf("settings.gradle.kts must exist")

    val dockerfile = File(projectRoot, "Dockerfile")
    if (!dockerfile.exists()) return listOf("Dockerfile must exist")

    val dockerfileContent = dockerfile.readText()
    val includeRegex = Regex("""include\s*\(\s*["']([^"']+)["']\s*\)""")
    val includedProjects =
        includeRegex
            .findAll(settingsFile.readText())
            .map { it.groupValues[1].trimStart(':').replace(':', '/') }
            .toList()

    val violations = mutableListOf<String>()
    for (projectPath in includedProjects) {
        val buildKtsPattern = Regex("""COPY\s+.*$projectPath/build\.gradle\.kts""")
        val sourceCopyPattern = Regex("""COPY\s+.*$projectPath""")
        if (!buildKtsPattern.containsMatchIn(dockerfileContent) || !sourceCopyPattern.containsMatchIn(dockerfileContent)) {
            violations.add(
                "[Rule 4: dockerfile-subproject-parity] Subproject '$projectPath' included in settings.gradle.kts " +
                    "is missing from Dockerfile build stage. Add COPY for '$projectPath/build.gradle.kts' and source directory to Dockerfile.",
            )
        }
    }
    return violations
}

fun checkCiWorkflowSubprojectParity(projectRoot: File): List<String> {
    val settingsFile = File(projectRoot, "settings.gradle.kts")
    if (!settingsFile.exists()) return listOf("settings.gradle.kts must exist")

    val ciWorkflow = File(projectRoot, ".github/workflows/ci.yml")
    if (!ciWorkflow.exists()) return listOf(".github/workflows/ci.yml must exist")

    val ciContent = ciWorkflow.readText()
    val includeRegex = Regex("""include\s*\(\s*["']([^"']+)["']\s*\)""")
    val topLevelDirs =
        includeRegex
            .findAll(settingsFile.readText())
            .map { it.groupValues[1].trimStart(':').substringBefore(':') }
            .distinct()
            .sorted()
            .toList()

    fun extractTriggerPathsSection(trigger: String): String {
        val pattern = Regex("""(?ms)^  $trigger:\s*\n(.*?)(?=^  \w+:|^\w+:|\Z)""")
        val section = pattern.find(ciContent)?.groupValues?.get(1) ?: return ""
        val pathsPattern = Regex("""(?ms)^    paths:\s*\n((?:      -\s+.*\n?)*)""")
        return pathsPattern.find(section)?.groupValues?.get(1) ?: ""
    }

    val violations = mutableListOf<String>()
    for (trigger in listOf("push", "pull_request")) {
        val pathsBlock = extractTriggerPathsSection(trigger)
        for (dir in topLevelDirs) {
            val expectedPattern = Regex("""['"]${Regex.escape(dir)}/\*\*['"]""")
            if (!expectedPattern.containsMatchIn(pathsBlock)) {
                violations.add(
                    "[Rule 24: ci-subproject-parity] Subproject directory '$dir' included in settings.gradle.kts " +
                        "is missing from .github/workflows/ci.yml '$trigger.paths'. Add `- '$dir/**'`.",
                )
            }
        }
    }
    return violations
}

fun checkEnvExampleParity(projectRoot: File): List<String> {
    val envFile = File(projectRoot, ".env.example")
    if (!envFile.exists()) return listOf(".env.example must exist at project root")

    val envContent = envFile.readText()
    val envKeyRegex = Regex("""^\s*(?:#\s*)?([A-Z][A-Z0-9_]+)\s*=""", RegexOption.MULTILINE)
    val envKeyLineNumbers = mutableMapOf<String, MutableList<Int>>()
    envKeyRegex.findAll(envContent).forEach { match ->
        val lineNumber = envContent.take(match.range.first).count { it == '\n' } + 1
        envKeyLineNumbers.getOrPut(match.groupValues[1]) { mutableListOf() }.add(lineNumber)
    }
    val declaredEnvKeys = envKeyLineNumbers.keys.toSet()
    if (declaredEnvKeys.isEmpty()) {
        return listOf("[Rule 5: env-example-parity] Declared configuration keys extracted from .env.example must not be empty")
    }

    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    if (mainRoots.isEmpty()) return listOf("At least one src/main/kotlin directory must exist")

    val codebaseKeys = mutableSetOf<String>()
    val sysEnvRegex = Regex("""System\.getenv\s*\(\s*["']([A-Z][A-Z0-9_]+)["']\s*\)""")
    val envReaderSingleKeyRegex =
        Regex(
            """\b(?:env|envReader)\s*\.\s*(?:string|requiredString|int|long|double|boolean|csv|port)\s*\(\s*["']([A-Z][A-Z0-9_]+)["']""",
        )
    val envReaderFirstStringRegex = Regex("""\b(?:env|envReader)\s*\.\s*firstString\s*\(([^)]*)\)""")
    val keyLiteralRegex = Regex("""["']([A-Z][A-Z0-9_]+)["']""")

    mainRoots.forEach { root ->
        root.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
            val content = file.readText()
            sysEnvRegex.findAll(content).forEach { codebaseKeys.add(it.groupValues[1]) }
            envReaderSingleKeyRegex.findAll(content).forEach { codebaseKeys.add(it.groupValues[1]) }
            envReaderFirstStringRegex.findAll(content).forEach { callMatch ->
                val keyArgs = callMatch.groupValues[1].substringBefore("default")
                keyLiteralRegex.findAll(keyArgs).forEach { keyMatch ->
                    codebaseKeys.add(keyMatch.groupValues[1])
                }
            }
        }
    }

    val legacyFallbackAliases =
        setOf(
            "DISCORD_APP_ID",
            "REDIRECT_URI",
            "MCP_CLIENT_ID",
            "MCP_CLIENT_SECRET",
        )

    val violations = mutableListOf<String>()

    val duplicateEnvKeys = envKeyLineNumbers.filterValues { it.size > 1 }
    if (duplicateEnvKeys.isNotEmpty()) {
        violations.add(
            buildString {
                appendLine(
                    "[Rule 5: env-example-parity] Duplicate key declarations in .env.example (each key must be declared exactly once, including commented entries):",
                )
                duplicateEnvKeys.toSortedMap().forEach { (key, lines) ->
                    appendLine("  - $key declared ${lines.size} times at line(s): ${lines.joinToString(", ")}")
                }
                append("  Remove or rename the extra declarations so a single source of truth remains.")
            },
        )
    }

    val declaredAliases = declaredEnvKeys.intersect(legacyFallbackAliases)
    if (declaredAliases.isNotEmpty()) {
        violations.add(
            "[Rule 5: env-example-parity] Legacy fallback aliases must not be declared as active keys in .env.example: $declaredAliases",
        )
    }

    val canonicalCodebaseKeys = codebaseKeys - legacyFallbackAliases
    val missingInEnv = canonicalCodebaseKeys - declaredEnvKeys
    val unconsumedInCode = declaredEnvKeys - canonicalCodebaseKeys

    if (missingInEnv.isNotEmpty() || unconsumedInCode.isNotEmpty()) {
        violations.add(
            buildString {
                appendLine("[Rule 5: env-example-parity] Bidirectional parity violation between .env.example and codebase configuration declarations:")
                if (missingInEnv.isNotEmpty()) {
                    appendLine("  [Missing in .env.example] Used in codebase but missing in .env.example:")
                    missingInEnv.sorted().forEach { appendLine("    - $it") }
                }
                if (unconsumedInCode.isNotEmpty()) {
                    append("  [Unconsumed in codebase] Declared in .env.example but has no active codebase reference:")
                    unconsumedInCode.sorted().forEach { append("\n    - $it") }
                }
            },
        )
    }

    val envSchemaFile = File(projectRoot, "libs/config/src/main/kotlin/luna/config/EnvSchema.kt")
    if (envSchemaFile.isFile) {
        val schemaText = envSchemaFile.readText()
        val fallbackBlock =
            Regex("""fun\s+defaultFallbackSchema\s*\([^)]*\).*?listOf\s*\((.*?)\n\s*\)""", RegexOption.DOT_MATCHES_ALL)
                .find(schemaText)
                ?.groupValues
                ?.get(1)
        if (fallbackBlock != null) {
            val fallbackKeyList =
                Regex("""EnvVarSchema\(\s*["']([A-Z][A-Z0-9_]+)["']""")
                    .findAll(fallbackBlock)
                    .map { it.groupValues[1] }
                    .toList()
            val fallbackKeys = fallbackKeyList.toSet()
            val duplicateFallbackKeys = fallbackKeyList.groupingBy { it }.eachCount().filterValues { it > 1 }
            if (duplicateFallbackKeys.isNotEmpty()) {
                violations.add(
                    "[Rule 5: env-example-parity] Duplicate key declarations in EnvSchemaAuditor.defaultFallbackSchema() " +
                        "(libs/config/src/main/kotlin/luna/config/EnvSchema.kt): ${duplicateFallbackKeys.toSortedMap()}",
                )
            }
            val missingInFallback = declaredEnvKeys - fallbackKeys
            val extraInFallback = fallbackKeys - declaredEnvKeys
            if (missingInFallback.isNotEmpty() || extraInFallback.isNotEmpty()) {
                violations.add(
                    buildString {
                        appendLine(
                            "[Rule 5: env-example-parity] Bidirectional parity violation between .env.example and EnvSchemaAuditor.defaultFallbackSchema() (libs/config/src/main/kotlin/luna/config/EnvSchema.kt):",
                        )
                        if (missingInFallback.isNotEmpty()) {
                            appendLine("  [Missing in EnvSchema.kt defaultFallbackSchema()]:")
                            missingInFallback.sorted().forEach { appendLine("    - $it") }
                        }
                        if (extraInFallback.isNotEmpty()) {
                            append("  [Extra in EnvSchema.kt defaultFallbackSchema() not in .env.example]:")
                            extraInFallback.sorted().forEach { append("\n    - $it") }
                        }
                    },
                )
            }
        }
    }
    return violations
}

fun checkNoGitignoredKotlinSources(projectRoot: File): List<String> {
    if (!File(projectRoot, ".git").exists()) {
        return emptyList()
    }
    val allRoots = findKotlinSourceRoots(projectRoot, "main") + findKotlinSourceRoots(projectRoot, "test")
    val relPaths =
        allRoots.flatMap { root ->
            root
                .walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "kts") }
                .map { it.relativeTo(projectRoot).path.replace('\\', '/') }
        }
    if (relPaths.isEmpty()) return emptyList()

    val process =
        ProcessBuilder("git", "check-ignore", "--stdin", "-z")
            .directory(projectRoot)
            .apply {
                environment().remove("GIT_DIR")
                environment().remove("GIT_WORK_TREE")
                environment().remove("GIT_INDEX_FILE")
            }.start()
    process.outputStream.bufferedWriter().use { writer ->
        relPaths.forEach { path ->
            writer.write(path)
            writer.write('\u0000'.code)
        }
    }
    val stdout = process.inputStream.bufferedReader().use { it.readText() }
    val stderr = process.errorStream.bufferedReader().use { it.readText() }
    val exitCode = process.waitFor()
    if (exitCode != 0 && exitCode != 1) {
        return listOf("[Rule 6: gitignored-kotlin-sources] git check-ignore failed with exit code $exitCode: $stderr")
    }
    val ignoredFiles = stdout.split('\u0000').filter { it.isNotEmpty() }
    if (ignoredFiles.isEmpty()) return emptyList()
    return listOf(
        "[Rule 6: gitignored-kotlin-sources] The following Kotlin source files are ignored by .gitignore:\n" +
            ignoredFiles.joinToString("\n") { "  - $it" },
    )
}

fun checkNoCrossPluginImports(projectRoot: File): List<String> {
    val metaInfService = File(projectRoot, "src/main/resources/META-INF/services/luna.plugin.LunaPlugin")
    if (!metaInfService.exists()) return listOf("META-INF/services/luna.plugin.LunaPlugin must exist")

    val pluginPackages =
        metaInfService
            .readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { fqcn ->
                val parts = fqcn.split(".")
                if (parts.size >= 3 && parts[0] == "luna") parts[1] else null
            }.toSet()
    if (pluginPackages.isEmpty()) return listOf("At least one first-party plugin must be registered")

    val sharedLibraryPrefixes =
        File(projectRoot, "libs")
            .takeIf { it.exists() }
            ?.walkTopDown()
            ?.filter { it.isFile && it.extension == "kt" }
            ?.mapNotNull { file ->
                file
                    .useLines { lines -> lines.firstOrNull { it.trim().startsWith("package ") } }
                    ?.trim()
                    ?.removePrefix("package ")
                    ?.trim()
            }?.toSet()
            ?: emptySet()

    val importRegex = Regex("""^import\s+luna\.([a-zA-Z0-9_]+)""")
    val violations = mutableListOf<String>()
    val appRoots = listOf(File(projectRoot, "src/main/kotlin"), File(projectRoot, "src/test/kotlin")).filter { it.exists() }

    appRoots.forEach { root ->
        pluginPackages.forEach { ownerPlugin ->
            val pluginDir = File(root, "luna/$ownerPlugin")
            if (!pluginDir.exists()) return@forEach

            pluginDir.walkTopDown().filter { it.extension == "kt" }.forEach { file ->
                val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
                file.useLines { lines ->
                    lines.forEachIndexed { index, line ->
                        val trimmed = line.trim()
                        val match = importRegex.find(trimmed) ?: return@forEachIndexed
                        val importedPkg = match.groupValues[1]
                        val importedPath = trimmed.removePrefix("import ").trim()
                        val isSharedLibImport =
                            sharedLibraryPrefixes.any { prefix ->
                                importedPath == prefix || importedPath.startsWith("$prefix.")
                            }
                        if (importedPkg in pluginPackages && importedPkg != ownerPlugin && !isSharedLibImport) {
                            violations.add(
                                "[Rule 7: no-cross-plugin-imports] $relPath:${index + 1}: " +
                                    "Plugin '$ownerPlugin' must not import sibling plugin '$importedPkg' ($trimmed). " +
                                    "Extract shared logic into 'luna.core' instead.",
                            )
                        }
                    }
                }
            }
        }
    }
    return violations
}

fun checkTestSuiteLineLimit(projectRoot: File): List<String> {
    val maxLines = 600
    val testRoots = findKotlinSourceRoots(projectRoot, "test")
    if (testRoots.isEmpty()) return listOf("At least one src/test/kotlin directory must exist")

    val violations = mutableListOf<String>()
    testRoots.forEach { root ->
        root
            .walkTopDown()
            .filter { it.isFile && it.name.endsWith("Test.kt") }
            .forEach { file ->
                val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
                val lineCount = file.useLines { it.count() }
                if (lineCount > maxLines) {
                    violations.add(
                        "[Rule 8: test-suite-line-limit] $relPath: $lineCount lines exceeds limit $maxLines. " +
                            "Split new concerns into a focused *Test.kt file.",
                    )
                }
            }
    }
    return violations
}

fun checkDiagnosticBooleanAssertions(projectRoot: File): List<String> {
    val baselineFile = File(projectRoot, "gradle/coding-standards-assert-baseline.txt")
    if (!baselineFile.exists()) {
        return listOf(
            "[Rule 9: diagnostic-boolean-assertions] Baseline file missing: gradle/coding-standards-assert-baseline.txt",
        )
    }

    val baseline = mutableMapOf<String, Int>()
    baselineFile.useLines { lines ->
        lines.forEachIndexed { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachIndexed
            val sep = trimmed.lastIndexOf('=')
            if (sep <= 0 || sep == trimmed.length - 1) {
                throw GradleException(
                    "Invalid baseline entry at gradle/coding-standards-assert-baseline.txt:${idx + 1}: '$trimmed'",
                )
            }
            val path = trimmed.substring(0, sep).trim()
            val maxAllowed =
                trimmed.substring(sep + 1).trim().toIntOrNull()
                    ?: throw GradleException(
                        "Invalid count at gradle/coding-standards-assert-baseline.txt:${idx + 1}: '$trimmed'",
                    )
            baseline[path] = maxAllowed
        }
    }

    val testRoots = findKotlinSourceRoots(projectRoot, "test")
    if (testRoots.isEmpty()) return listOf("At least one src/test/kotlin directory must exist")

    val violations = mutableListOf<String>()
    testRoots.forEach { root ->
        root
            .walkTopDown()
            .filter { it.isFile && it.name.endsWith("Test.kt") }
            .forEach { file ->
                val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
                val bareLines = findBareBooleanAssertions(file.readText())
                val maxAllowed = baseline[relPath] ?: 0
                if (bareLines.size > maxAllowed) {
                    violations.add(
                        "[Rule 9: diagnostic-boolean-assertions] $relPath: ${bareLines.size} bare assertTrue/assertFalse calls " +
                            "(max allowed: $maxAllowed) at lines ${bareLines.joinToString(", ", "[", "]")}. " +
                            "Pass a positional 2nd String message argument (e.g. assertTrue(cond, \"reason\") — " +
                            "works with both JUnit 5 and kotlin.test) to each new/edited assertion.",
                    )
                }
            }
    }
    return violations
}

fun checkMainSourceLineLimit(projectRoot: File): List<String> {
    val defaultMaxLines = 600
    val baselineFile = File(projectRoot, "gradle/coding-standards-main-lines-baseline.txt")
    if (!baselineFile.exists()) {
        return listOf(
            "[Rule 10: main-source-line-limit] Baseline file missing: gradle/coding-standards-main-lines-baseline.txt",
        )
    }

    val baseline = mutableMapOf<String, Int>()
    baselineFile.useLines { lines ->
        lines.forEachIndexed { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachIndexed
            val sep = trimmed.lastIndexOf('=')
            if (sep <= 0 || sep == trimmed.length - 1) {
                throw GradleException(
                    "Invalid baseline entry at gradle/coding-standards-main-lines-baseline.txt:${idx + 1}: '$trimmed'",
                )
            }
            val path = trimmed.substring(0, sep).trim()
            val maxAllowed =
                trimmed.substring(sep + 1).trim().toIntOrNull()
                    ?: throw GradleException(
                        "Invalid line count at gradle/coding-standards-main-lines-baseline.txt:${idx + 1}: '$trimmed'",
                    )
            baseline[path] = maxAllowed
        }
    }

    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    if (mainRoots.isEmpty()) return listOf("At least one src/main/kotlin directory must exist")

    val violations = mutableListOf<String>()
    val ratchetSlackLines = 20
    val seenBaselinePaths = mutableSetOf<String>()
    mainRoots.forEach { root ->
        root
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
                val lineCount = file.useLines { it.count() }
                val baselinedMax = baseline[relPath]
                val maxAllowed = baselinedMax ?: defaultMaxLines
                if (baselinedMax != null) {
                    seenBaselinePaths.add(relPath)
                }
                if (lineCount > maxAllowed) {
                    violations.add(
                        "[Rule 10: main-source-line-limit] $relPath: $lineCount lines exceeds limit $maxAllowed. " +
                            "Extract cohesive collaborator components to keep files <= $defaultMaxLines lines.",
                    )
                } else if (baselinedMax != null && lineCount <= defaultMaxLines) {
                    violations.add(
                        "[Rule 10: main-source-line-limit] $relPath: $lineCount lines is now <= $defaultMaxLines. " +
                            "Remove its obsolete entry from gradle/coding-standards-main-lines-baseline.txt " +
                            "(or run './gradlew tightenCodingStandardsBaselines').",
                    )
                } else if (baselinedMax != null && lineCount <= baselinedMax - ratchetSlackLines) {
                    violations.add(
                        "[Rule 10: main-source-line-limit] $relPath: $lineCount lines dropped >= $ratchetSlackLines below baseline $baselinedMax. " +
                            "Tighten its entry in gradle/coding-standards-main-lines-baseline.txt to $lineCount " +
                            "(or run './gradlew tightenCodingStandardsBaselines').",
                    )
                }
            }
    }
    (baseline.keys - seenBaselinePaths).sorted().forEach { missingPath ->
        violations.add(
            "[Rule 10: main-source-line-limit] Baseline entry '$missingPath' no longer exists. " +
                "Remove it from gradle/coding-standards-main-lines-baseline.txt " +
                "(or run './gradlew tightenCodingStandardsBaselines').",
        )
    }
    return violations
}

fun checkLoggerClassMatch(projectRoot: File): List<String> {
    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    if (mainRoots.isEmpty()) return listOf("At least one src/main/kotlin directory must exist")

    val violations = mutableListOf<String>()
    val loggerCallRegex = Regex("""LoggerFactory\.getLogger\s*\(\s*([A-Za-z0-9_.]+)::class\.java\s*\)""")

    mainRoots.forEach { root ->
        root
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val text = file.readText()
                val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
                val fileStem = file.nameWithoutExtension
                for (match in loggerCallRegex.findAll(text)) {
                    val targetExpr = match.groupValues[1]
                    val simpleName = targetExpr.substringAfterLast('.')
                    val declaredInFile =
                        Regex("""\b(?:class|object|interface)\s+${Regex.escape(simpleName)}\b""")
                            .containsMatchIn(text)
                    if (!declaredInFile && simpleName != fileStem) {
                        val lineNumber = text.substring(0, match.range.first).count { it == '\n' } + 1
                        violations.add(
                            "[Rule 11: logger-class-match] $relPath:$lineNumber: " +
                                "LoggerFactory.getLogger($targetExpr::class.java) does not match any type declared in this file. " +
                                "Attribute loggers to their own class/object.",
                        )
                    }
                }
            }
    }
    return violations
}

val codingStandardsRoot = project.projectDir.canonicalFile

fun stripKotlinComments(
    text: String,
    stripStrings: Boolean,
): String {
    val sb = StringBuilder(text.length)
    var i = 0
    val n = text.length
    while (i < n) {
        val c = text[i]
        when {
            c == '"' || c == '\'' -> {
                val (nextIdx, _) = skipStringOrChar(text, i, 1)
                if (stripStrings) {
                    for (k in i until nextIdx) {
                        sb.append(if (text[k] == '\n') '\n' else ' ')
                    }
                } else {
                    sb.append(text, i, nextIdx)
                }
                i = nextIdx
            }
            text.startsWith("//", i) || text.startsWith("/*", i) -> {
                val (nextIdx, _) = skipWsAndComments(text, i, 1)
                for (k in i until nextIdx) {
                    sb.append(if (text[k] == '\n') '\n' else ' ')
                }
                i = nextIdx
            }
            else -> {
                sb.append(c)
                i++
            }
        }
    }
    return sb.toString()
}

fun stripCommentsAndStringsForParamScan(text: String): String = stripKotlinComments(text, stripStrings = true)

fun stripCommentsOnly(text: String): String = stripKotlinComments(text, stripStrings = false)

fun countTopLevelParameters(paramBlock: String): Int {
    var depthParen = 0
    var depthBracket = 0
    var depthBrace = 0
    var depthAngle = 0
    var count = 0
    var hasToken = false
    for (ch in paramBlock) {
        when (ch) {
            '(' -> {
                depthParen++
                hasToken = true
            }
            ')' -> {
                depthParen--
                hasToken = true
            }
            '[' -> {
                depthBracket++
                hasToken = true
            }
            ']' -> {
                depthBracket--
                hasToken = true
            }
            '{' -> {
                depthBrace++
                hasToken = true
            }
            '}' -> {
                depthBrace--
                hasToken = true
            }
            '<' -> {
                depthAngle++
                hasToken = true
            }
            '>' -> {
                depthAngle = maxOf(0, depthAngle - 1)
                hasToken = true
            }
            ',' -> {
                if (depthParen == 0 && depthBracket == 0 && depthBrace == 0 && depthAngle == 0) {
                    if (hasToken) count++
                    hasToken = false
                }
            }
            else -> {
                if (!ch.isWhitespace()) hasToken = true
            }
        }
    }
    if (hasToken) count++
    return count
}

data class ParamCountDeclaration(
    val key: String,
    val relPath: String,
    val line: Int,
    val kind: String,
    val name: String,
    val paramCount: Int,
)

fun scanProductionParameterCounts(projectRoot: File): List<ParamCountDeclaration> {
    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    val declRegex =
        Regex(
            """(?m)^[ \t]*(?:(?:public|internal|private|protected|open|abstract|sealed|final|override|suspend|inline|tailrec|operator|infix|external|actual|expect|inner|value|enum|annotation|data)\s+)*(class|fun)\s+(?:<[^>]+>\s*)?([A-Za-z_][A-Za-z0-9_.]*)\s*(?:<[^>]+>\s*)?(?:(?:private|internal|protected|public)\s+constructor\s*)?\(""",
        )
    val secondaryCtorRegex =
        Regex(
            """(?m)^[ \t]*(?:(?:public|internal|private|protected)\s+)?constructor\s*\(""",
        )
    val dataClassRegex = Regex("""\bdata\s+class\b""")
    val results = mutableListOf<ParamCountDeclaration>()

    mainRoots.forEach { root ->
        root
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
                val clean = stripCommentsAndStringsForParamScan(file.readText())
                for (match in declRegex.findAll(clean)) {
                    val prefix = clean.substring(match.range.first, match.range.last + 1)
                    if (dataClassRegex.containsMatchIn(prefix)) continue
                    val kind = match.groupValues[1]
                    val name = match.groupValues[2]
                    var j = match.range.last + 1
                    var depth = 1
                    while (j < clean.length && depth > 0) {
                        when (clean[j]) {
                            '(' -> depth++
                            ')' -> depth--
                        }
                        j++
                    }
                    if (depth != 0) continue
                    val paramBlock = clean.substring(match.range.last + 1, j - 1)
                    val paramCount = countTopLevelParameters(paramBlock)
                    val line = clean.substring(0, match.range.first).count { it == '\n' } + 1
                    results.add(
                        ParamCountDeclaration(
                            key = "$relPath#$name",
                            relPath = relPath,
                            line = line,
                            kind = kind,
                            name = name,
                            paramCount = paramCount,
                        ),
                    )
                }
                for (match in secondaryCtorRegex.findAll(clean)) {
                    var j = match.range.last + 1
                    var depth = 1
                    while (j < clean.length && depth > 0) {
                        when (clean[j]) {
                            '(' -> depth++
                            ')' -> depth--
                        }
                        j++
                    }
                    if (depth != 0) continue
                    val paramBlock = clean.substring(match.range.last + 1, j - 1)
                    val paramCount = countTopLevelParameters(paramBlock)
                    val line = clean.substring(0, match.range.first).count { it == '\n' } + 1
                    results.add(
                        ParamCountDeclaration(
                            key = "$relPath#constructor",
                            relPath = relPath,
                            line = line,
                            kind = "constructor",
                            name = "constructor",
                            paramCount = paramCount,
                        ),
                    )
                }
            }
    }
    return results
}

fun defaultMaxParamsForKind(kind: String): Int = if (kind == "fun") 8 else 10

fun checkParameterCountLimit(projectRoot: File): List<String> {
    val baselineFile = File(projectRoot, "gradle/coding-standards-param-count-baseline.txt")
    if (!baselineFile.exists()) {
        return listOf(
            "[Rule 12: parameter-count-limit] Baseline file missing: gradle/coding-standards-param-count-baseline.txt",
        )
    }

    val baseline = mutableMapOf<String, Int>()
    baselineFile.useLines { lines ->
        lines.forEachIndexed { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachIndexed
            val sep = trimmed.lastIndexOf('=')
            if (sep <= 0 || sep == trimmed.length - 1) {
                throw GradleException(
                    "Invalid baseline entry at gradle/coding-standards-param-count-baseline.txt:${idx + 1}: '$trimmed'",
                )
            }
            val key = trimmed.substring(0, sep).trim()
            val maxAllowed =
                trimmed.substring(sep + 1).trim().toIntOrNull()
                    ?: throw GradleException(
                        "Invalid parameter count at gradle/coding-standards-param-count-baseline.txt:${idx + 1}: '$trimmed'",
                    )
            baseline[key] = maxAllowed
        }
    }

    val declarations = scanProductionParameterCounts(projectRoot)
    val maxDeclByKey =
        declarations.groupBy { it.key }.mapValues { (_, list) -> list.maxBy { it.paramCount } }
    val violations = mutableListOf<String>()

    declarations.forEach { decl ->
        val defaultMaxParams = defaultMaxParamsForKind(decl.kind)
        val baselinedMax = baseline[decl.key]
        val maxAllowed = baselinedMax ?: defaultMaxParams
        if (decl.paramCount > maxAllowed) {
            violations.add(
                "[Rule 12: parameter-count-limit] ${decl.relPath}:${decl.line} (${decl.kind} ${decl.name}): " +
                    "${decl.paramCount} parameters exceeds limit $maxAllowed. " +
                    "Bundle cohesive collaborators or request/config data classes.",
            )
        }
    }

    baseline.forEach { (key, baselinedMax) ->
        val currentDecl = maxDeclByKey[key]
        val currentMax = currentDecl?.paramCount
        val defaultMaxParams = currentDecl?.let { defaultMaxParamsForKind(it.kind) } ?: 10
        when {
            currentMax == null -> {
                violations.add(
                    "[Rule 12: parameter-count-limit] Baseline entry '$key' no longer exists. " +
                        "Remove it from gradle/coding-standards-param-count-baseline.txt " +
                        "(or run './gradlew tightenCodingStandardsBaselines').",
                )
            }
            currentMax <= defaultMaxParams -> {
                violations.add(
                    "[Rule 12: parameter-count-limit] '$key' now has $currentMax parameters (<= $defaultMaxParams). " +
                        "Remove its obsolete entry from gradle/coding-standards-param-count-baseline.txt " +
                        "(or run './gradlew tightenCodingStandardsBaselines').",
                )
            }
            currentMax < baselinedMax -> {
                violations.add(
                    "[Rule 12: parameter-count-limit] '$key' dropped from $baselinedMax to $currentMax parameters. " +
                        "Tighten its entry in gradle/coding-standards-param-count-baseline.txt to $currentMax " +
                        "(or run './gradlew tightenCodingStandardsBaselines').",
                )
            }
        }
    }

    return violations
}

fun checkSqliteJsonCoerceInputValues(projectRoot: File): List<String> {
    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    val violations = mutableListOf<String>()
    val jsonBuilderRegex = Regex("""\bJson\s*\{""")
    val coerceInputValuesRegex = Regex("""\bcoerceInputValues\s*=\s*true\b""")

    mainRoots.forEach { mainRoot ->
        mainRoot
            .walkTopDown()
            .filter { it.isFile && it.name.startsWith("Sqlite") && it.name.endsWith("Store.kt") }
            .forEach { file ->
                val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
                val text = file.readText()
                jsonBuilderRegex.findAll(text).forEach { match ->
                    val openBraceIdx = match.range.last
                    val remaining = text.substring(openBraceIdx)
                    val closingOffset = findClosingBraceIndex(remaining)
                    if (closingOffset >= 0) {
                        val blockBody = remaining.substring(0, closingOffset + 1)
                        if (!coerceInputValuesRegex.containsMatchIn(blockBody)) {
                            val lineNumber = text.substring(0, match.range.first).count { it == '\n' } + 1
                            violations.add(
                                "[Rule 13: sqlite-json-coerce-input-values] $relPath:$lineNumber: " +
                                    "Persisted SQLite Json configuration must set 'coerceInputValues = true' so unknown " +
                                    "enum values in legacy rows gracefully fall back to defaults instead of throwing SerializationException.",
                            )
                        }
                    }
                }
            }
    }

    return violations
}

fun checkNoSecondaryConstructorBodies(projectRoot: File): List<String> {
    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    val violations = mutableListOf<String>()
    val secondaryCtorRegex =
        Regex(
            """(?m)^[ \t]*(?:(?:public|internal|private|protected)\s+)?constructor\s*\(""",
        )

    mainRoots.forEach { root ->
        root
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
                val clean = stripCommentsAndStringsForParamScan(file.readText())
                val n = clean.length
                for (match in secondaryCtorRegex.findAll(clean)) {
                    var j = match.range.last + 1
                    var depth = 1
                    while (j < n && depth > 0) {
                        when (clean[j]) {
                            '(' -> depth++
                            ')' -> depth--
                        }
                        j++
                    }
                    if (depth != 0) continue
                    while (j < n && clean[j].isWhitespace()) j++
                    if (j < n && clean[j] == ':') {
                        j++
                        while (j < n && clean[j] != '(' && clean[j] != '{') j++
                        if (j < n && clean[j] == '(') {
                            j++
                            var delDepth = 1
                            while (j < n && delDepth > 0) {
                                when (clean[j]) {
                                    '(' -> delDepth++
                                    ')' -> delDepth--
                                }
                                j++
                            }
                            if (delDepth != 0) continue
                            while (j < n && clean[j].isWhitespace()) j++
                        }
                    }
                    if (j < n && clean[j] == '{') {
                        val line = clean.substring(0, match.range.first).count { it == '\n' } + 1
                        violations.add(
                            "[Rule 14: no-secondary-ctor-body] $relPath:$line: " +
                                "Secondary constructor must purely delegate via ': this(...)' without a body block. " +
                                "Move configuration into the primary constructor or a config data class.",
                        )
                    }
                }
            }
    }
    return violations
}

fun checkAdrAmendmentParity(projectRoot: File): List<String> {
    val adrDir = File(projectRoot, "docs/adr")
    if (!adrDir.exists() || !adrDir.isDirectory) return emptyList()

    val adrFileRegex = Regex("""^(\d{4})-.*\.md$""")
    val statusRegex = Regex("""(?m)^Status:\s*(.+)$""")
    val amendmentLineRegex =
        Regex(
            """(?im)^(?:>\s*_?(?:Amends|Supersedes)\b.*|This\s+(?:ADR|decision)\s+(?:amends|supersedes)\b.*|-\s*\*\*ADR\s+\d{4}\b[^*]*\*\*:\s*(?:Amends|Supersedes)\b.*)$""",
        )
    val adrRefRegex = Regex("""\bADR[\s-]+(\d{4})\b""")

    val adrFiles =
        adrDir
            .listFiles { file -> file.isFile && adrFileRegex.matches(file.name) }
            ?.sortedBy { it.name }
            ?: return emptyList()

    val statusByNum = mutableMapOf<String, String>()
    val fileByNum = mutableMapOf<String, File>()
    adrFiles.forEach { file ->
        val num = adrFileRegex.matchEntire(file.name)!!.groupValues[1]
        fileByNum[num] = file
        statusByNum[num] = statusRegex.find(file.readText())?.groupValues?.get(1).orEmpty()
    }

    val violations = mutableListOf<String>()
    adrFiles.forEach { file ->
        val srcNum = adrFileRegex.matchEntire(file.name)!!.groupValues[1]
        val text = file.readText()
        val referencedTargets = linkedSetOf<String>()
        amendmentLineRegex.findAll(text).forEach { lineMatch ->
            adrRefRegex.findAll(lineMatch.value).forEach { refMatch ->
                val targetNum = refMatch.groupValues[1]
                if (targetNum != srcNum) {
                    referencedTargets.add(targetNum)
                }
            }
        }
        referencedTargets.forEach { targetNum ->
            val targetFile = fileByNum[targetNum]
            if (targetFile == null) {
                violations.add(
                    "[Rule 15: adr-amendment-parity] docs/adr/${file.name}: " +
                        "References ADR $targetNum in an Amends/Supersedes declaration, but no matching docs/adr/$targetNum-*.md exists.",
                )
            } else {
                val targetStatus = statusByNum[targetNum].orEmpty()
                if (!Regex("""\bADR[\s-]+$srcNum\b""").containsMatchIn(targetStatus)) {
                    violations.add(
                        "[Rule 15: adr-amendment-parity] docs/adr/${targetFile.name}: " +
                            "Status line must reference ADR $srcNum (declared in docs/adr/${file.name}).",
                    )
                }
            }
        }
    }
    return violations
}

fun checkDiscordAllowedMentions(projectRoot: File): List<String> {
    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    val violations = mutableListOf<String>()
    val builderCallRegex = Regex("""\.(createMessage|reply)\s*\{""")

    mainRoots.forEach { root ->
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
            val clean = stripCommentsAndStringsForParamScan(file.readText())
            for (match in builderCallRegex.findAll(clean)) {
                val openBraceIdx = match.range.last
                val remaining = clean.substring(openBraceIdx)
                val closingOffset = findClosingBraceIndex(remaining)
                if (closingOffset >= 0) {
                    val blockBody = remaining.substring(0, closingOffset + 1)
                    if (!Regex("""\ballowedMentions\b""").containsMatchIn(blockBody)) {
                        val line = clean.substring(0, match.range.first).count { it == '\n' } + 1
                        violations.add(
                            "[Rule 16: discord-allowed-mentions] $relPath:$line: " +
                                "Discord '.${match.groupValues[1]} { ... }' builder must explicitly declare 'allowedMentions { ... }' " +
                                "to prevent accidental @everyone/@here/role pings.",
                        )
                    }
                }
            }
        }
    }
    return violations
}

fun checkNoTestStubsOrVestigialAnyInMain(projectRoot: File): List<String> {
    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    val violations = mutableListOf<String>()
    val testStubDeclRegex = Regex("""(?m)^\s*(?:(?:public|internal|private|open|final)\s+)*(?:class|object)\s+((?:InMemory|Fake|Stub|Mock)[A-Z]\w*)\b""")
    val vestigialAnyRegex = Regex("""\b(\w+)\s*:\s*Any\?\s*=\s*null\b""")
    val allowedAnyFiles = setOf("src/main/kotlin/luna/core/JsonLogger.kt")

    mainRoots.forEach { root ->
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
            val clean = stripCommentsAndStringsForParamScan(file.readText())
            for (match in testStubDeclRegex.findAll(clean)) {
                val line = clean.substring(0, match.range.first).count { it == '\n' } + 1
                violations.add(
                    "[Rule 17: no-test-stubs-or-vestigial-any-in-main] $relPath:$line: " +
                        "Test stub '${match.groupValues[1]}' must live in src/test, never in production src/main.",
                )
            }
            if (relPath !in allowedAnyFiles) {
                for (match in vestigialAnyRegex.findAll(clean)) {
                    val line = clean.substring(0, match.range.first).count { it == '\n' } + 1
                    violations.add(
                        "[Rule 17: no-test-stubs-or-vestigial-any-in-main] $relPath:$line: " +
                            "Vestigial parameter '${match.groupValues[1]}: Any? = null' found in production code. " +
                            "Retire obsolete compatibility parameters and update callers directly.",
                    )
                }
            }
        }
    }
    return violations
}

fun checkNoDirectSystemGetenv(projectRoot: File): List<String> {
    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    val violations = mutableListOf<String>()
    val getenvRegex = Regex("""\bSystem\s*\.\s*getenv\b""")
    val allowedFiles =
        setOf(
            "libs/config/src/main/kotlin/luna/config/EnvReader.kt",
            "src/main/kotlin/luna/core/LunaConfig.kt",
            "src/main/kotlin/luna/core/EnvSyncCli.kt",
            "mcp-server/src/main/kotlin/luna/mcp/server/McpServerConfig.kt",
        )

    mainRoots.forEach { root ->
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
            if (relPath in allowedFiles) return@forEach
            val clean = stripCommentsAndStringsForParamScan(file.readText())
            for (match in getenvRegex.findAll(clean)) {
                val line = clean.substring(0, match.range.first).count { it == '\n' } + 1
                violations.add(
                    "[Rule 18: no-direct-system-getenv] $relPath:$line: " +
                        "Direct System.getenv() call bypasses EnvReader. Read configuration via EnvReader / PluginContext.env instead.",
                )
            }
        }
    }
    return violations
}

fun checkModuleDependencyBoundaries(projectRoot: File): List<String> {
    val violations = mutableListOf<String>()
    val pureDataLibs = setOf("config", "sqlite", "mcp-data", "ledger", "portfolio")
    fun stripLineComments(text: String): String = text.lines().joinToString("\n") { it.substringBefore("//") }

    val libsDir = File(projectRoot, "libs")
    if (libsDir.isDirectory) {
        libsDir.listFiles { f -> f.isDirectory }?.sortedBy { it.name }?.forEach { libDir ->
            val libName = libDir.name
            val buildFile = File(libDir, "build.gradle.kts")
            if (buildFile.isFile) {
                val buildText = stripLineComments(buildFile.readText())
                if (Regex("""\blibs\.kord\b|\bdev\.kord\b""").containsMatchIn(buildText)) {
                    violations.add(
                        "[Rule 19: module-dependency-boundaries] libs/$libName/build.gradle.kts: " +
                            "Shared library ':libs:$libName' must not depend on Kord/Discord.",
                    )
                }
                if (Regex("""\blibs\.ktor\.server\b|\bio\.ktor:ktor-server\b""").containsMatchIn(buildText)) {
                    violations.add(
                        "[Rule 19: module-dependency-boundaries] libs/$libName/build.gradle.kts: " +
                            "Shared library ':libs:$libName' must not depend on Ktor Server.",
                    )
                }
                if (libName in pureDataLibs && Regex("""\blibs\.ktor\b|\bio\.ktor:""").containsMatchIn(buildText)) {
                    violations.add(
                        "[Rule 19: module-dependency-boundaries] libs/$libName/build.gradle.kts: " +
                            "Framework-independent library ':libs:$libName' must not depend on Ktor.",
                    )
                }
            }
            val srcMain = File(libDir, "src/main/kotlin")
            if (srcMain.isDirectory) {
                srcMain.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
                    val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
                    file.useLines { lines ->
                        lines.forEachIndexed { idx, raw ->
                            val trimmed = raw.trim()
                            if (trimmed.startsWith("import dev.kord.")) {
                                violations.add(
                                    "[Rule 19: module-dependency-boundaries] $relPath:${idx + 1}: " +
                                        "Shared library ':libs:$libName' must not import Kord ($trimmed).",
                                )
                            }
                            if (trimmed.startsWith("import io.ktor.server.")) {
                                violations.add(
                                    "[Rule 19: module-dependency-boundaries] $relPath:${idx + 1}: " +
                                        "Shared library ':libs:$libName' must not import Ktor Server ($trimmed).",
                                )
                            }
                            if (libName in pureDataLibs && trimmed.startsWith("import io.ktor.")) {
                                violations.add(
                                    "[Rule 19: module-dependency-boundaries] $relPath:${idx + 1}: " +
                                        "Framework-independent library ':libs:$libName' must not import Ktor ($trimmed).",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val mcpBuild = File(projectRoot, "mcp-server/build.gradle.kts")
    if (mcpBuild.isFile) {
        val buildText = stripLineComments(mcpBuild.readText())
        if (Regex("""\blibs\.kord\b|\bdev\.kord\b""").containsMatchIn(buildText)) {
            violations.add(
                "[Rule 19: module-dependency-boundaries] mcp-server/build.gradle.kts: " +
                    "Decoupled ':mcp-server' must have zero compile-time or runtime Kord/Discord Gateway dependencies.",
            )
        }
    }
    val mcpMain = File(projectRoot, "mcp-server/src/main/kotlin")
    if (mcpMain.isDirectory) {
        mcpMain.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
            file.useLines { lines ->
                lines.forEachIndexed { idx, raw ->
                    val trimmed = raw.trim()
                    if (trimmed.startsWith("import dev.kord.")) {
                        violations.add(
                            "[Rule 19: module-dependency-boundaries] $relPath:${idx + 1}: " +
                                "Decoupled ':mcp-server' must not import Kord ($trimmed).",
                        )
                    }
                }
            }
        }
    }

    val assistantBuild = File(projectRoot, "assistant/build.gradle.kts")
    if (assistantBuild.isFile) {
        val buildText = stripLineComments(assistantBuild.readText())
        if (Regex("""\blibs\.kord\b|\bdev\.kord\b""").containsMatchIn(buildText)) {
            violations.add(
                "[Rule 19: module-dependency-boundaries] assistant/build.gradle.kts: " +
                    "Decoupled ':assistant' must have zero compile-time or runtime Kord/Discord dependencies.",
            )
        }
        val forbiddenProjects = Regex("""project\s*\(\s*["']:(mcp-server|libs:ledger|libs:portfolio|libs:mcp-data)["']\s*\)""")
        forbiddenProjects.findAll(buildText).forEach { match ->
            violations.add(
                "[Rule 19: module-dependency-boundaries] assistant/build.gradle.kts: " +
                    "Decoupled ':assistant' must not depend on ':${match.groupValues[1]}'.",
            )
        }
    }
    val assistantMain = File(projectRoot, "assistant/src/main/kotlin")
    if (assistantMain.isDirectory) {
        assistantMain.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
            file.useLines { lines ->
                lines.forEachIndexed { idx, raw ->
                    val trimmed = raw.trim()
                    if (trimmed.startsWith("import dev.kord.")) {
                        violations.add(
                            "[Rule 19: module-dependency-boundaries] $relPath:${idx + 1}: " +
                                "Decoupled ':assistant' must not import Kord ($trimmed).",
                        )
                    }
                    if (trimmed.startsWith("import luna.mcp.") ||
                        trimmed.startsWith("import luna.ledger.") ||
                        trimmed.startsWith("import luna.portfolio.")
                    ) {
                        violations.add(
                            "[Rule 19: module-dependency-boundaries] $relPath:${idx + 1}: " +
                                "Decoupled ':assistant' must not import mcp-server/ledger/portfolio ($trimmed).",
                        )
                    }
                }
            }
        }
    }

    return violations
}

fun checkNoAmbientSideChannels(projectRoot: File): List<String> {
    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    val violations = mutableListOf<String>()
    val sideChannelRegex = Regex("""\b(?:ThreadLocal|AbstractCoroutineContextElement|CoroutineContext\.Key)\b""")
    val allowedFiles =
        setOf(
            "src/main/kotlin/luna/core/OwnerErrorNotifier.kt",
            "src/main/kotlin/luna/core/ai/AiTraceRecorder.kt",
        )

    mainRoots.forEach { root ->
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
            if (relPath in allowedFiles) return@forEach
            val clean = stripCommentsAndStringsForParamScan(file.readText())
            for (match in sideChannelRegex.findAll(clean)) {
                val line = clean.substring(0, match.range.first).count { it == '\n' } + 1
                violations.add(
                    "[Rule 20: no-ambient-side-channels] $relPath:$line: " +
                        "Ambient '${match.value}' side-channel forbidden in production code. " +
                        "Pass values through explicit optional parameters with safe defaults instead.",
                )
            }
        }
    }
    return violations
}

fun checkKordVersionAndGatewayGuards(projectRoot: File): List<String> {
    val violations = mutableListOf<String>()
    val versionsFile = File(projectRoot, "gradle/libs.versions.toml")
    if (versionsFile.isFile) {
        val kordVersionMatch = Regex("""(?m)^\s*kord\s*=\s*"([^"]+)"\s*$""").find(versionsFile.readText())
        val kordVersion = kordVersionMatch?.groupValues?.get(1)
        if (kordVersion != null && kordVersion.startsWith("0.18.")) {
            violations.add(
                "[Rule 21: kord-version-and-gateway-guards] gradle/libs.versions.toml: " +
                    "Kord $kordVersion crashes on nullable Discord channel.application_id in GUILD_CREATE (fixed in Kord PR #1072 / 0.19.0-SNAPSHOT). " +
                    "Retain 0.19.0-SNAPSHOT until 0.19.0 stable ships.",
            )
        }
    }

    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    val editPresenceRegex = Regex("""\.editPresence\s*\{""")
    mainRoots.forEach { root ->
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
            val clean = stripCommentsAndStringsForParamScan(file.readText())
            if (editPresenceRegex.containsMatchIn(clean) && !Regex("""\bReadyEvent\b""").containsMatchIn(clean)) {
                val match = editPresenceRegex.find(clean)!!
                val line = clean.substring(0, match.range.first).count { it == '\n' } + 1
                violations.add(
                    "[Rule 21: kord-version-and-gateway-guards] $relPath:$line: " +
                        "kord.editPresence must be gated behind Discord ReadyEvent because plugin init() runs before kord.login().",
                )
            }
        }
    }
    return violations
}

fun checkNoLocalSpecFiles(projectRoot: File): List<String> {
    val specsDir = File(projectRoot, "docs/specs")
    if (!specsDir.exists()) return emptyList()
    val specFiles = specsDir.walkTopDown().filter { it.isFile && it.extension == "md" }.toList()
    if (specFiles.isEmpty()) return emptyList()
    return specFiles.map { file ->
        val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
        "[Rule 22: no-local-spec-files] $relPath: Specs live in GitHub Issues, not local docs/specs/ files."
    }
}

fun checkChatterPluginTestIsolation(projectRoot: File): List<String> {
    val testRoots = findKotlinSourceRoots(projectRoot, "test")
    if (testRoots.isEmpty()) return listOf("At least one src/test/kotlin directory must exist")

    val pluginConstructRegex = Regex("""\bChatterPlugin\s*\(""")
    val scheduleDisableRegex = Regex(""""CHATTER_SCHEDULE_ENABLED"\s*(?:to|,)\s*"false"""")
    val httpClientFactoryRegex = Regex("""\bhttpClientFactory\b""")
    val initializeCallRegex = Regex("""\.initialize\s*\(""")
    val finallyRegex = Regex("""\bfinally\s*\{""")
    val shutdownCallRegex = Regex("""\.shutdown\s*\(""")
    val scopeCancelRegex = Regex("""\bpluginScope\.cancel\s*\(""")
    val funKeywordRegex = Regex("""\bfun\b""")
    val violations = mutableListOf<String>()

    testRoots.forEach { root ->
        root
            .walkTopDown()
            .filter { it.isFile && it.name.endsWith("Test.kt") }
            .forEach { file ->
                val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
                val rawText = file.readText()
                val clean = stripCommentsAndStringsForParamScan(rawText)
                val noComments = stripCommentsOnly(rawText)
                if (!pluginConstructRegex.containsMatchIn(clean)) return@forEach
                val n = clean.length

                val allFileConstructorsInjectHttpClientFactory =
                    pluginConstructRegex.findAll(clean).all { match ->
                        var j = match.range.last + 1
                        var depth = 1
                        while (j < n && depth > 0) {
                            when (clean[j]) {
                                '(' -> depth++
                                ')' -> depth--
                            }
                            j++
                        }
                        depth == 0 && httpClientFactoryRegex.containsMatchIn(clean.substring(match.range.last + 1, j - 1))
                    }

                var cursor = 0
                while (cursor < n) {
                    val funMatch = funKeywordRegex.find(clean, cursor) ?: break
                    val funStart = funMatch.range.first
                    if (funStart > 0 && clean[funStart - 1] == '.') {
                        cursor = funMatch.range.last + 1
                        continue
                    }
                    var j = funMatch.range.last + 1
                    while (j < n && clean[j].isWhitespace()) j++
                    if (j < n && clean[j] == '<') {
                        var angleDepth = 1
                        j++
                        while (j < n && angleDepth > 0) {
                            when (clean[j]) {
                                '<' -> angleDepth++
                                '>' -> angleDepth--
                            }
                            j++
                        }
                        while (j < n && clean[j].isWhitespace()) j++
                    }
                    if (j < n && clean[j] == '`') {
                        j++
                        while (j < n && clean[j] != '`') j++
                        if (j < n) j++
                    } else {
                        while (j < n && (clean[j].isLetterOrDigit() || clean[j] == '_' || clean[j] == '.')) j++
                    }
                    while (j < n && clean[j].isWhitespace()) j++
                    if (j >= n || clean[j] != '(') {
                        cursor = funMatch.range.last + 1
                        continue
                    }
                    var parenDepth = 1
                    j++
                    while (j < n && parenDepth > 0) {
                        when (clean[j]) {
                            '(' -> parenDepth++
                            ')' -> parenDepth--
                        }
                        j++
                    }
                    if (parenDepth != 0) {
                        cursor = funMatch.range.last + 1
                        continue
                    }
                    while (j < n && clean[j].isWhitespace()) j++
                    if (j < n && clean[j] == ':') {
                        j++
                        while (j < n && clean[j] != '{' && clean[j] != '=') j++
                    }
                    var funcEnd = -1
                    when {
                        j < n && clean[j] == '{' -> {
                            val closing = findClosingBraceIndex(clean.substring(j))
                            if (closing >= 0) funcEnd = j + closing + 1
                        }
                        j < n && clean[j] == '=' -> {
                            j++
                            var scanParen = 0
                            var scanBrace = 0
                            var sawBlock = false
                            var sawToken = false
                            while (j < n && funcEnd < 0) {
                                val c = clean[j]
                                when {
                                    c == '\n' -> {
                                        if (scanParen == 0 && scanBrace == 0 && !sawBlock && sawToken) {
                                            funcEnd = j
                                        } else {
                                            j++
                                        }
                                    }
                                    c.isWhitespace() -> j++
                                    c == '(' -> {
                                        scanParen++
                                        sawToken = true
                                        j++
                                    }
                                    c == ')' -> {
                                        scanParen--
                                        sawToken = true
                                        j++
                                    }
                                    c == '{' -> {
                                        scanBrace++
                                        sawBlock = true
                                        sawToken = true
                                        j++
                                    }
                                    c == '}' -> {
                                        scanBrace--
                                        sawToken = true
                                        j++
                                        if (sawBlock && scanBrace == 0 && scanParen == 0) funcEnd = j
                                    }
                                    else -> {
                                        sawToken = true
                                        j++
                                    }
                                }
                            }
                            if (funcEnd < 0) funcEnd = n
                        }
                    }
                    if (funcEnd < 0) {
                        cursor = funMatch.range.last + 1
                        continue
                    }
                    val funcClean = clean.substring(funStart, funcEnd)
                    val funcNoComments = noComments.substring(funStart, funcEnd)
                    cursor = funcEnd
                    if (!initializeCallRegex.containsMatchIn(funcClean)) continue
                    val funcLine = clean.substring(0, funStart).count { it == '\n' } + 1
                    val constructsPlugin = pluginConstructRegex.containsMatchIn(funcClean)
                    val scheduleDisabledInCode = scheduleDisableRegex.containsMatchIn(funcNoComments)
                    val hasHttpClientFactory = httpClientFactoryRegex.containsMatchIn(funcClean)
                    val isolated =
                        scheduleDisabledInCode ||
                            hasHttpClientFactory ||
                            (!constructsPlugin && allFileConstructorsInjectHttpClientFactory)
                    if (!isolated) {
                        violations.add(
                            "[Rule 23: chatter-plugin-test-isolation] $relPath:$funcLine: " +
                                "ChatterPlugin test calling initialize() must isolate DailyScheduleCoordinator via " +
                                "\"CHATTER_SCHEDULE_ENABLED\" to \"false\" or an injected httpClientFactory.",
                        )
                    }
                    val finallyBodies = StringBuilder()
                    for (match in finallyRegex.findAll(funcClean)) {
                        val openBrace = match.range.last
                        val closing = findClosingBraceIndex(funcClean.substring(openBrace))
                        if (closing >= 0) {
                            finallyBodies.append(funcClean, openBrace, openBrace + closing + 1)
                        }
                    }
                    val finallyText = finallyBodies.toString()
                    val hasShutdown = shutdownCallRegex.containsMatchIn(finallyText)
                    val hasScopeCancel = scopeCancelRegex.containsMatchIn(finallyText)
                    if (!hasShutdown || !hasScopeCancel) {
                        val missing = mutableListOf<String>()
                        if (!hasShutdown) missing.add("plugin.shutdown()")
                        if (!hasScopeCancel) missing.add("pluginScope.cancel()")
                        violations.add(
                            "[Rule 23: chatter-plugin-test-isolation] $relPath:$funcLine: " +
                                "ChatterPlugin test calling initialize() must clean up ${missing.joinToString(" and ")} " +
                                "inside a finally block (or via a helper whose finally block guarantees both).",
                        )
                    }
                }
            }
    }
    return violations
}

fun extractFunctionBodyAfter(text: String, signature: String): String? {
    val signatureIndex = text.indexOf(signature)
    if (signatureIndex < 0) return null
    val openBrace = text.indexOf('{', signatureIndex)
    if (openBrace < 0) return null
    var depth = 0
    var index = openBrace
    while (index < text.length) {
        when (text[index]) {
            '{' -> depth++
            '}' -> {
                depth--
                if (depth == 0) return text.substring(openBrace, index + 1)
            }
        }
        index++
    }
    return null
}

fun checkUnattendedDestructiveMcpTools(projectRoot: File): List<String> {
    // Explicit opt-out escape hatch: tool value -> non-blank justification rationale.
    val allowlistedDestructiveTools: Map<String, String> = emptyMap()

    val mcpRoot = File(projectRoot, "mcp-server/src/main/kotlin")
    if (!mcpRoot.isDirectory) {
        return listOf(
            "[Rule 25: unattended-destructive-mcp-tools] mcp-server/src/main/kotlin directory must exist " +
                "to verify destructive tool parity with UnattendedToolPolicy",
        )
    }

    val toolConstRegex =
        Regex("""\b(?:const\s+)?val\s+(TOOL_[A-Z0-9_]+)\s*(?::\s*String\s*)?=\s*"([^"]+)"""")
    val segmentRegex = Regex("""(?<=[a-z0-9])(?=[A-Z])|[_.-]""")
    val destructiveVerbs = setOf("delete", "remove", "trash", "disconnect", "drop", "purge")

    data class DiscoveredTool(val constantName: String, val toolValue: String, val location: String)

    val discoveredTools = mutableListOf<DiscoveredTool>()
    mcpRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
        val relativePath = file.relativeTo(projectRoot).path.replace('\\', '/')
        val uncommented = stripCommentsOnly(file.readText())
        toolConstRegex.findAll(uncommented).forEach { match ->
            val lineNumber = uncommented.take(match.range.first).count { it == '\n' } + 1
            discoveredTools.add(
                DiscoveredTool(
                    constantName = match.groupValues[1],
                    toolValue = match.groupValues[2],
                    location = "$relativePath:$lineNumber",
                ),
            )
        }
    }
    if (discoveredTools.isEmpty()) {
        return listOf(
            "[Rule 25: unattended-destructive-mcp-tools] No TOOL_* string constant declarations found under " +
                "mcp-server/src/main/kotlin; destructive tool parity checks require them",
        )
    }

    fun isDestructive(value: String): Boolean =
        segmentRegex.split(value).any { it.lowercase() in destructiveVerbs }

    val violations = mutableListOf<String>()

    val discoveredDestructiveValues =
        discoveredTools.filter { isDestructive(it.toolValue) }.map { it.toolValue }.toSet()
    for ((toolValue, rationale) in allowlistedDestructiveTools) {
        if (toolValue !in discoveredDestructiveValues) {
            violations.add(
                "[Rule 25: unattended-destructive-mcp-tools] Allowlisted destructive tool '$toolValue' no longer " +
                    "matches any destructive TOOL_* constant discovered under mcp-server/src/main/kotlin; " +
                    "remove the stale allowlist entry.",
            )
        }
        if (rationale.isBlank()) {
            violations.add(
                "[Rule 25: unattended-destructive-mcp-tools] Allowlisted destructive tool '$toolValue' " +
                    "must carry a non-blank justification rationale.",
            )
        }
    }

    val policyFile = File(projectRoot, "assistant/src/main/kotlin/luna/assistant/schedule/UnattendedToolPolicy.kt")
    if (!policyFile.isFile) {
        violations.add(
            "[Rule 25: unattended-destructive-mcp-tools] " +
                "assistant/src/main/kotlin/luna/assistant/schedule/UnattendedToolPolicy.kt must exist " +
                "to verify destructive tool blocking",
        )
        return violations
    }
    val policyText = stripCommentsOnly(policyFile.readText())

    fun parseBlockedCollection(declarationRegex: Regex): List<String>? =
        declarationRegex
            .find(policyText)
            ?.groupValues
            ?.get(1)
            ?.let { group ->
                Regex(""""([^"]+)"""")
                    .findAll(group)
                    .map { it.groupValues[1].trim().lowercase() }
                    .toList()
            }

    val blockedPrefixes = parseBlockedCollection(Regex("""BLOCKED_PREFIXES\s*=\s*listOf\(([^)]*)\)"""))
    val blockedDestructiveSegments =
        parseBlockedCollection(Regex("""BLOCKED_DESTRUCTIVE_SEGMENTS\s*=\s*setOf\(([^)]*)\)"""))
    val blockedExactNames = parseBlockedCollection(Regex("""BLOCKED_EXACT_NAMES\s*=\s*setOf\(([^)]*)\)"""))

    for (
        (label, parsed) in listOf(
            "BLOCKED_PREFIXES" to blockedPrefixes,
            "BLOCKED_DESTRUCTIVE_SEGMENTS" to blockedDestructiveSegments,
            "BLOCKED_EXACT_NAMES" to blockedExactNames,
        )
    ) {
        if (parsed == null) {
            violations.add(
                "[Rule 25: unattended-destructive-mcp-tools] Could not parse $label string literals " +
                    "from UnattendedToolPolicy.kt",
            )
        }
    }

    val isDisallowedNameBody = extractFunctionBodyAfter(policyText, "fun isDisallowedName")
    if (
        isDisallowedNameBody == null ||
        !isDisallowedNameBody.contains("BLOCKED_PREFIXES") ||
        !isDisallowedNameBody.contains("BLOCKED_DESTRUCTIVE_SEGMENTS") ||
        !isDisallowedNameBody.contains("BLOCKED_EXACT_NAMES")
    ) {
        violations.add(
            "[Rule 25: unattended-destructive-mcp-tools] UnattendedToolPolicy.isDisallowedName must reference " +
                "BLOCKED_PREFIXES, BLOCKED_DESTRUCTIVE_SEGMENTS and BLOCKED_EXACT_NAMES",
        )
    }

    if (blockedPrefixes == null || blockedDestructiveSegments == null || blockedExactNames == null) {
        return violations
    }

    for (
        tool in discoveredTools.filter {
            isDestructive(it.toolValue) && it.toolValue !in allowlistedDestructiveTools
        }
    ) {
        val normalized = tool.toolValue.trim().lowercase()
        val blocked =
            normalized in blockedExactNames ||
                blockedPrefixes.any { normalized.startsWith(it) } ||
                normalized.split('_', '-', '.').any { it in blockedDestructiveSegments }
        if (!blocked) {
            violations.add(
                "[Rule 25: unattended-destructive-mcp-tools] TOOL constant '${tool.constantName}' " +
                    "(value '${tool.toolValue}', ${tool.location}) is NOT blocked by UnattendedToolPolicy " +
                    "(exact names, prefixes, or destructive segments); block it there or add an explicit " +
                    "allowlist entry with a non-blank rationale.",
            )
        }
    }
    return violations
}

fun checkNoRawKordMentionFlows(projectRoot: File): List<String> {
    val mainRoots = findKotlinSourceRoots(projectRoot, "main")
    val violations = mutableListOf<String>()
    val mentionFlowRegex = Regex("""(?:\?\.|\.|::)\s*(mentionedUsers|mentionedRoles|mentionedChannels)\b""")

    mainRoots.forEach { root ->
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
            val clean = stripCommentsAndStringsForParamScan(file.readText())
            for (match in mentionFlowRegex.findAll(clean)) {
                val lineNo = clean.take(match.range.first).count { it == '\n' } + 1
                violations.add(
                    "[Rule 26: no-raw-kord-mention-flows] $relPath:$lineNo: Direct access to Kord " +
                        "'${match.groupValues[1]}' flow is forbidden in src/main (defaults to cacheWithRestFallback and " +
                        "leaks unbounded REST calls). Use DiscordMentionResolver / DiscordMentionEntityPort cache-only " +
                        "reads instead.",
                )
            }
        }
    }
    return violations
}

tasks.register("lintCodingStandards") {
    group = "verification"
    description = "Enforces mechanical coding and architectural standards without compiling Kotlin sources."

    doLast {
        val violations =
            buildList {
                addAll(checkBoundedSingletonCollections(codingStandardsRoot))
                addAll(checkBrittleServiceTestAssertions(codingStandardsRoot))
                addAll(checkJvmLegalTestNames(codingStandardsRoot))
                addAll(checkDockerfileSubprojectParity(codingStandardsRoot))
                addAll(checkCiWorkflowSubprojectParity(codingStandardsRoot))
                addAll(checkEnvExampleParity(codingStandardsRoot))
                addAll(checkNoGitignoredKotlinSources(codingStandardsRoot))
                addAll(checkNoCrossPluginImports(codingStandardsRoot))
                addAll(checkTestSuiteLineLimit(codingStandardsRoot))
                addAll(checkDiagnosticBooleanAssertions(codingStandardsRoot))
                addAll(checkMainSourceLineLimit(codingStandardsRoot))
                addAll(checkLoggerClassMatch(codingStandardsRoot))
                addAll(checkParameterCountLimit(codingStandardsRoot))
                addAll(checkSqliteJsonCoerceInputValues(codingStandardsRoot))
                addAll(checkNoSecondaryConstructorBodies(codingStandardsRoot))
                addAll(checkAdrAmendmentParity(codingStandardsRoot))
                addAll(checkDiscordAllowedMentions(codingStandardsRoot))
                addAll(checkNoTestStubsOrVestigialAnyInMain(codingStandardsRoot))
                addAll(checkNoDirectSystemGetenv(codingStandardsRoot))
                addAll(checkModuleDependencyBoundaries(codingStandardsRoot))
                addAll(checkNoAmbientSideChannels(codingStandardsRoot))
                addAll(checkKordVersionAndGatewayGuards(codingStandardsRoot))
                addAll(checkNoLocalSpecFiles(codingStandardsRoot))
                addAll(checkChatterPluginTestIsolation(codingStandardsRoot))
                addAll(checkUnattendedDestructiveMcpTools(codingStandardsRoot))
                addAll(checkNoRawKordMentionFlows(codingStandardsRoot))
            }

        if (violations.isNotEmpty()) {
            throw GradleException(
                "Coding standards violations found (${violations.size}):\n\n" +
                    violations.joinToString("\n\n"),
            )
        }
        logger.lifecycle("lintCodingStandards: all 26 rules passed.")
    }
}

tasks.register("tightenCodingStandardsBaselines") {
    group = "verification"
    description = "Auto-tightens shrunk or obsolete Rule 10 and Rule 12 baseline entries (never increases limits)."

    doLast {
        val defaultMaxLines = 600
        val baselineFile = File(codingStandardsRoot, "gradle/coding-standards-main-lines-baseline.txt")
        if (!baselineFile.exists()) {
            throw GradleException("Baseline file missing: gradle/coding-standards-main-lines-baseline.txt")
        }

        val headerLines = mutableListOf<String>()
        val updatedEntries = linkedMapOf<String, Int>()
        val changes = mutableListOf<String>()

        baselineFile.readLines().forEachIndexed { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                if (updatedEntries.isEmpty()) headerLines.add(raw)
                return@forEachIndexed
            }
            val sep = trimmed.lastIndexOf('=')
            if (sep <= 0 || sep == trimmed.length - 1) {
                throw GradleException(
                    "Invalid baseline entry at gradle/coding-standards-main-lines-baseline.txt:${idx + 1}: '$trimmed'",
                )
            }
            val relPath = trimmed.substring(0, sep).trim()
            val baselinedMax =
                trimmed.substring(sep + 1).trim().toIntOrNull()
                    ?: throw GradleException(
                        "Invalid line count at gradle/coding-standards-main-lines-baseline.txt:${idx + 1}: '$trimmed'",
                    )
            val file = File(codingStandardsRoot, relPath)
            if (!file.exists()) {
                changes.add("removed missing $relPath (was $baselinedMax)")
                return@forEachIndexed
            }
            val lineCount = file.useLines { it.count() }
            when {
                lineCount <= defaultMaxLines -> {
                    changes.add("removed $relPath ($lineCount <= $defaultMaxLines, was $baselinedMax)")
                }
                lineCount < baselinedMax -> {
                    updatedEntries[relPath] = lineCount
                    changes.add("tightened $relPath: $baselinedMax -> $lineCount")
                }
                else -> {
                    updatedEntries[relPath] = baselinedMax
                }
            }
        }

        if (changes.isEmpty()) {
            logger.lifecycle("tightenCodingStandardsBaselines: no Rule 10 baseline changes needed.")
        } else {
            val content =
                buildString {
                    headerLines.forEach { appendLine(it) }
                    updatedEntries.entries.sortedBy { it.key }.forEach { (path, count) ->
                        appendLine("$path=$count")
                    }
                }
            baselineFile.writeText(content)
            logger.lifecycle("tightenCodingStandardsBaselines: updated ${changes.size} Rule 10 entry(ies):\n  - " + changes.joinToString("\n  - "))
        }

        // Tighten Rule 12 parameter count baseline
        val paramBaselineFile = File(codingStandardsRoot, "gradle/coding-standards-param-count-baseline.txt")
        if (!paramBaselineFile.exists()) {
            throw GradleException("Baseline file missing: gradle/coding-standards-param-count-baseline.txt")
        }
        val maxDeclByKey =
            scanProductionParameterCounts(codingStandardsRoot)
                .groupBy { it.key }
                .mapValues { (_, list) -> list.maxBy { it.paramCount } }
        val paramHeaderLines = mutableListOf<String>()
        val paramUpdatedEntries = linkedMapOf<String, Int>()
        val paramChanges = mutableListOf<String>()
        paramBaselineFile.readLines().forEachIndexed { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                if (paramUpdatedEntries.isEmpty()) paramHeaderLines.add(raw)
                return@forEachIndexed
            }
            val sep = trimmed.lastIndexOf('=')
            if (sep <= 0 || sep == trimmed.length - 1) {
                throw GradleException(
                    "Invalid baseline entry at gradle/coding-standards-param-count-baseline.txt:${idx + 1}: '$trimmed'",
                )
            }
            val key = trimmed.substring(0, sep).trim()
            val baselinedMax =
                trimmed.substring(sep + 1).trim().toIntOrNull()
                    ?: throw GradleException(
                        "Invalid parameter count at gradle/coding-standards-param-count-baseline.txt:${idx + 1}: '$trimmed'",
                    )
            val currentDecl = maxDeclByKey[key]
            val currentMax = currentDecl?.paramCount
            val defaultMaxParams = currentDecl?.let { defaultMaxParamsForKind(it.kind) } ?: 10
            when {
                currentMax == null -> {
                    paramChanges.add("removed missing $key (was $baselinedMax)")
                }
                currentMax <= defaultMaxParams -> {
                    paramChanges.add("removed $key ($currentMax <= $defaultMaxParams, was $baselinedMax)")
                }
                currentMax < baselinedMax -> {
                    paramUpdatedEntries[key] = currentMax
                    paramChanges.add("tightened $key: $baselinedMax -> $currentMax")
                }
                else -> {
                    paramUpdatedEntries[key] = baselinedMax
                }
            }
        }
        if (paramChanges.isEmpty()) {
            logger.lifecycle("tightenCodingStandardsBaselines: no Rule 12 baseline changes needed.")
        } else {
            val content =
                buildString {
                    paramHeaderLines.forEach { appendLine(it) }
                    paramUpdatedEntries.entries.sortedBy { it.key }.forEach { (key, count) ->
                        appendLine("$key=$count")
                    }
                }
            paramBaselineFile.writeText(content)
            logger.lifecycle(
                "tightenCodingStandardsBaselines: updated ${paramChanges.size} Rule 12 entry(ies):\n  - " + paramChanges.joinToString("\n  - "),
            )
        }
    }
}
