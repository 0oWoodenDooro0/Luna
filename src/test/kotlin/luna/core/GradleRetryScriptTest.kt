package luna.core

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GradleRetryScriptTest {
    @TempDir
    lateinit var tempDir: Path

    private lateinit var projectRoot: File
    private lateinit var script: File
    private lateinit var dockerfile: File
    private lateinit var counterFile: File

    @BeforeEach
    fun setUp() {
        projectRoot = File(".").canonicalFile
        script = File(projectRoot, "gradle/gradle-retry.sh")
        dockerfile = File(projectRoot, "Dockerfile")
        counterFile = File(tempDir.toFile(), "gradle-attempts.txt")
    }

    @Test
    fun `retry script exists executable and Dockerfile wires it into both Gradle build steps`() {
        assertTrue(script.exists(), "gradle/gradle-retry.sh must exist in the gradle directory")
        assertTrue(script.canExecute(), "gradle/gradle-retry.sh must be executable")

        val dockerfileText = dockerfile.readText()
        assertTrue(
            dockerfileText.contains("COPY gradle ./gradle"),
            "Dockerfile must copy the gradle directory so gradle-retry.sh reaches the builder stage",
        )
        assertTrue(
            dockerfileText.contains("chmod +x gradlew gradle/gradle-retry.sh"),
            "Dockerfile must mark gradle/gradle-retry.sh executable alongside gradlew",
        )
        assertTrue(
            dockerfileText.contains("RUN ./gradle/gradle-retry.sh ./gradlew dependencies --no-daemon || true"),
            "Dockerfile must wrap the dependency resolution step with gradle-retry.sh",
        )
        assertTrue(
            hasWrappedJarBuildStep(dockerfileText),
            "Dockerfile must wrap the jar and installDist build step with gradle-retry.sh " +
                "(including :mcp-server:installDist and --no-daemon)",
        )
    }

    @Test
    fun `jar build step check accepts future installDist modules and rejects unwrapped or incomplete commands`() {
        assertTrue(
            hasWrappedJarBuildStep(
                "RUN ./gradle/gradle-retry.sh ./gradlew jar :mcp-server:installDist :assistant:installDist :worker:installDist --no-daemon",
            ),
            "Adding future :module:installDist tasks must stay compatible with the Dockerfile check",
        )
        assertTrue(
            hasWrappedJarBuildStep(
                "RUN ./gradle/gradle-retry.sh ./gradlew jar :apps:notifier:installDist :mcp-server:installDist --no-daemon",
            ),
            "Nested subproject installDist tasks and task reordering must stay compatible",
        )
        assertFalse(
            hasWrappedJarBuildStep("RUN ./gradlew jar :mcp-server:installDist :assistant:installDist --no-daemon"),
            "Unwrapped ./gradlew jar command must be rejected",
        )
        assertFalse(
            hasWrappedJarBuildStep("RUN ./gradle/gradle-retry.sh ./gradlew jar :assistant:installDist --no-daemon"),
            "Build step missing :mcp-server:installDist must be rejected",
        )
        assertFalse(
            hasWrappedJarBuildStep("RUN ./gradle/gradle-retry.sh ./gradlew jar :mcp-server:installDist :assistant:installDist"),
            "Build step missing --no-daemon must be rejected",
        )
        assertFalse(
            hasWrappedJarBuildStep(
                """
                RUN ./gradle/gradle-retry.sh ./gradlew dependencies --no-daemon || true
                RUN ./gradle/gradle-retry.sh ./gradlew jar :mcp-server:installDist
                """.trimIndent(),
            ),
            "--no-daemon on another RUN line must not satisfy the jar build step check",
        )
    }

    @Test
    fun `succeeds on first attempt without retrying and replays output`() {
        val fake = writeFakeGradleInvocation()
        val (exitCode, output) =
            runRetryScript(
                listOf(fake.absolutePath, "", "BUILD SUCCESSFUL in 2s", "0", "0"),
                fastEnv(),
            )

        assertEquals(0, exitCode, "Successful command must exit 0. Output:\n$output")
        assertEquals(1, attemptCount(), "Fake Gradle command must run exactly once on success")
        assertTrue(output.contains("BUILD SUCCESSFUL in 2s"), "Full Gradle output must be replayed. Output:\n$output")
        assertFalse(output.contains("retrying"), "Success must not print a retry notice. Output:\n$output")
    }

    @Test
    fun `retries transient Maven Central 429 and succeeds on second attempt`() {
        val fake = writeFakeGradleInvocation()
        val failOutput =
            "Could not GET 'https://repo.maven.apache.org/maven2/org/example/missing-1.0.pom'.\n" +
                "Received status code 429 from server: Too Many Requests"
        val (exitCode, output) =
            runRetryScript(
                listOf(fake.absolutePath, failOutput, "BUILD SUCCESSFUL in 2s", "1", "42"),
                fastEnv(),
            )

        assertEquals(0, exitCode, "Retry after transient 429 must exit 0. Output:\n$output")
        assertEquals(2, attemptCount(), "Fake Gradle command must run exactly twice (transient 429 then success)")
        assertTrue(
            output.contains("Received status code 429 from server: Too Many Requests"),
            "Transient 429 output must be visible. Output:\n$output",
        )
        assertTrue(output.contains("transient failure detected"), "Retry notice must be printed. Output:\n$output")
        assertTrue(output.contains("attempt 1/3"), "Retry notice must report attempt 1 of 3. Output:\n$output")
        assertTrue(output.contains("BUILD SUCCESSFUL in 2s"), "Successful replayed output must be visible. Output:\n$output")
    }

    @Test
    fun `retries transient 503 and read timeout up to max attempts then exits with original code`() {
        val fake = writeFakeGradleInvocation()
        val failOutput =
            "Received status code 503 from server: Service Unavailable\n" +
                "java.net.SocketTimeoutException: Read timed out"
        val (exitCode, output) =
            runRetryScript(
                listOf(fake.absolutePath, failOutput, "", "99", "42"),
                fastEnv(),
            )

        // Distinctive exit code 42 proves the wrapper preserves the command's exact
        // status instead of remapping it to a generic failure code.
        assertEquals(42, exitCode, "Exhausted retries must exit with the command's original code 42. Output:\n$output")
        assertEquals(3, attemptCount(), "Fake Gradle command must run exactly 3 attempts")
        assertEquals(
            3,
            output.split("Received status code 503 from server: Service Unavailable").size - 1,
            "Captured log must be replayed on every attempt",
        )
        assertTrue(output.contains("attempt 1/3"), "First retry notice must be printed. Output:\n$output")
        assertTrue(output.contains("attempt 2/3"), "Second retry notice must be printed. Output:\n$output")
        assertFalse(output.contains("attempt 3/3"), "Final failed attempt must not print another retry notice. Output:\n$output")
    }

    @Test
    fun `fails fast without retry on non transient Kotlin compilation error preserving exit code`() {
        val fake = writeFakeGradleInvocation()
        val failOutput =
            "e: file:///app/src/main/kotlin/luna/core/Broken.kt:12:5 Unresolved reference: missingSymbol\n" +
                "> Task :compileKotlin FAILED"
        val (exitCode, output) =
            runRetryScript(
                listOf(fake.absolutePath, failOutput, "", "99", "3"),
                fastEnv(),
            )

        assertEquals(3, exitCode, "Compilation failure must exit with the original code 3. Output:\n$output")
        assertEquals(1, attemptCount(), "Non-transient failure must not be retried")
        assertFalse(output.contains("retrying"), "Non-transient failure must not print a retry notice. Output:\n$output")
        assertTrue(output.contains("Unresolved reference"), "Compilation error output must be visible. Output:\n$output")
    }

    @Test
    fun `fails fast without retry on http 404 preserving exit code`() {
        val fake = writeFakeGradleInvocation()
        val failOutput =
            "Could not GET 'https://repo.maven.apache.org/maven2/org/example/missing/1.0/missing-1.0.pom'.\n" +
                "Received status code 404 from server: Not Found"
        val (exitCode, output) =
            runRetryScript(
                listOf(fake.absolutePath, failOutput, "", "99", "7"),
                fastEnv(),
            )

        assertEquals(7, exitCode, "HTTP 404 failure must exit with the original code 7. Output:\n$output")
        assertEquals(1, attemptCount(), "HTTP 404 must not be retried")
        assertFalse(output.contains("retrying"), "HTTP 404 must not print a retry notice. Output:\n$output")
        assertTrue(
            output.contains("Received status code 404 from server: Not Found"),
            "404 output must be visible. Output:\n$output",
        )
    }

    @Test
    fun `exits non zero with usage message when invoked without command arguments`() {
        val (exitCode, output) = runRetryScript(emptyList(), fastEnv())

        assertEquals(2, exitCode, "Invoking the retry wrapper without a command must fail with exit code 2")
        assertTrue(output.contains("usage"), "Usage message must be printed when no command is given. Output:\n$output")
    }

    @Test
    fun `retries up to default three attempts when max attempts env var is unset`() {
        val fake = writeFakeGradleInvocation()
        val (exitCode, output) =
            runRetryScript(
                listOf(fake.absolutePath, "Received status code 503 from server: Service Unavailable", "", "99", "1"),
                mapOf("GRADLE_RETRY_BASE_SLEEP_SECONDS" to "0"),
                envRemovals = listOf("GRADLE_RETRY_MAX_ATTEMPTS"),
            )

        assertEquals(1, exitCode, "Exhausted default retries must exit with the original code. Output:\n$output")
        assertEquals(3, attemptCount(), "Default GRADLE_RETRY_MAX_ATTEMPTS must be 3")
    }

    @Test
    fun `exits non zero without running command when max attempts is less than one`() {
        val fake = writeFakeGradleInvocation()
        val (exitCode, output) =
            runRetryScript(
                listOf(fake.absolutePath, "", "BUILD SUCCESSFUL in 2s", "0", "0"),
                mapOf(
                    "GRADLE_RETRY_BASE_SLEEP_SECONDS" to "0",
                    "GRADLE_RETRY_MAX_ATTEMPTS" to "0",
                ),
            )

        assertEquals(2, exitCode, "GRADLE_RETRY_MAX_ATTEMPTS below 1 must fail with exit code 2. Output:\n$output")
        assertTrue(output.contains("GRADLE_RETRY_MAX_ATTEMPTS"), "Error message must name the invalid variable. Output:\n$output")
        assertFalse(counterFile.exists(), "Command must not run when GRADLE_RETRY_MAX_ATTEMPTS is invalid")
    }

    @Test
    fun `exits non zero without running command when base sleep seconds is not a non negative integer`() {
        val fake = writeFakeGradleInvocation()
        val (exitCode, output) =
            runRetryScript(
                listOf(fake.absolutePath, "", "BUILD SUCCESSFUL in 2s", "0", "0"),
                mapOf(
                    "GRADLE_RETRY_BASE_SLEEP_SECONDS" to "abc",
                    "GRADLE_RETRY_MAX_ATTEMPTS" to "3",
                ),
            )

        assertEquals(2, exitCode, "Non-numeric GRADLE_RETRY_BASE_SLEEP_SECONDS must fail with exit code 2. Output:\n$output")
        assertTrue(
            output.contains("GRADLE_RETRY_BASE_SLEEP_SECONDS"),
            "Error message must name the invalid variable. Output:\n$output",
        )
        assertFalse(counterFile.exists(), "Command must not run when GRADLE_RETRY_BASE_SLEEP_SECONDS is invalid")
    }

    /**
     * Writes a small POSIX sh stand-in for `./gradlew`. The retry wrapper forwards
     * its own arguments verbatim, so the fake receives: $1=failOutput, $2=finalOutput,
     * $3=failAttempts, $4=exitCode. Each invocation bumps the shared counter file,
     * emits [failOutput] and exits [exitCode] while the attempt is within the fail
     * window, otherwise emits finalOutput and exits 0.
     */
    private fun writeFakeGradleInvocation(): File {
        val counterPath = counterFile.absolutePath
        val fake = File(tempDir.toFile(), "fake-gradlew.sh")
        fake.writeText(
            """
            #!/bin/sh
            fail_output="${'$'}1"
            final_output="${'$'}2"
            fail_attempts="${'$'}3"
            exit_code="${'$'}4"
            count=1
            if [ -f "$counterPath" ]; then
                count=$(( $(cat "$counterPath") + 1 ))
            fi
            echo "${'$'}count" > "$counterPath"
            if [ "${'$'}count" -le "${'$'}fail_attempts" ]; then
                printf '%s\n' "${'$'}fail_output"
                exit "${'$'}exit_code"
            fi
            printf '%s\n' "${'$'}final_output"
            exit 0
            """.trimIndent(),
        )
        fake.setExecutable(true)
        return fake
    }

    private fun runRetryScript(
        args: List<String>,
        envOverrides: Map<String, String>,
        envRemovals: List<String> = emptyList(),
    ): Pair<Int, String> {
        val process =
            ProcessBuilder(listOf(script.absolutePath) + args)
                .redirectErrorStream(true)
                .also { builder ->
                    builder.environment().putAll(envOverrides)
                    envRemovals.forEach { builder.environment().remove(it) }
                }.start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        return exitCode to output
    }

    private fun fastEnv(maxAttempts: String = "3"): Map<String, String> =
        mapOf(
            "GRADLE_RETRY_BASE_SLEEP_SECONDS" to "0",
            "GRADLE_RETRY_MAX_ATTEMPTS" to maxAttempts,
        )

    private fun attemptCount(): Int {
        assertTrue(counterFile.exists(), "Attempt counter file must exist after invoking the fake Gradle command")
        return counterFile.readText().trim().toInt()
    }

    private fun hasWrappedJarBuildStep(dockerfileText: String): Boolean =
        dockerfileText
            .lineSequence()
            .map(String::trim)
            .any { line ->
                JAR_BUILD_STEP_REGEX.matches(line) &&
                    ":mcp-server:installDist" in line.split(WHITESPACE_REGEX)
            }

    private companion object {
        val JAR_BUILD_STEP_REGEX =
            Regex("""^RUN \./gradle/gradle-retry\.sh \./gradlew jar(?:\s+:[A-Za-z0-9:_-]+:installDist)+\s+--no-daemon$""")
        val WHITESPACE_REGEX = Regex("""\s+""")
    }
}
