package luna.gmail

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.isActive
import luna.sqlite.SqliteRuntime
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * Covers HttpClient ownership for the two Gmail transport collaborators. A [GmailApiClient] or
 * [GmailOAuthService] constructed without an injected client owns the CIO client it creates and must
 * close it on shutdown; an injected client stays the caller's property and must survive [close].
 */
class GmailHttpClientLifecycleTest {
    @TempDir
    lateinit var tempDir: Path

    private var sqlite: SqliteRuntime? = null

    @AfterEach
    fun tearDown() {
        runCatching { sqlite?.shutdown() }
    }

    @Test
    fun `default GmailApiClient closes its owned HttpClient and repeated close is idempotent`() {
        val client = GmailApiClient()
        assertFalse(client.isClosed, "A freshly constructed GmailApiClient must start with an active HttpClient")

        client.close()
        assertTrue(client.isClosed, "close() must close the HttpClient the GmailApiClient created")

        client.close()
        assertTrue(client.isClosed, "repeated close() must stay idempotent instead of throwing")
    }

    @Test
    fun `GmailApiClient with an injected HttpClient leaves the caller-owned client open`() {
        val injected = unusedHttpClient()
        val client = GmailApiClient(httpClient = injected)

        client.close()
        client.close()

        assertTrue(injected.isActive, "close() must not close a caller-injected HttpClient")
        injected.close()
    }

    @Test
    fun `default GmailOAuthService closes its owned HttpClient and repeated close is idempotent`() {
        val service = GmailOAuthService(repository = repository(), tokenCipher = GmailTokenCipher("test-key"), config = testOAuthConfig())
        assertFalse(service.isClosed, "A freshly constructed GmailOAuthService must start with an active HttpClient")

        service.close()
        assertTrue(service.isClosed, "close() must close the HttpClient the GmailOAuthService created")

        service.close()
        assertTrue(service.isClosed, "repeated close() must stay idempotent instead of throwing")
    }

    @Test
    fun `GmailOAuthService with an injected HttpClient leaves the caller-owned client open`() {
        val injected = unusedHttpClient()
        val service =
            GmailOAuthService(
                repository = repository(),
                tokenCipher = GmailTokenCipher("test-key"),
                config = testOAuthConfig(),
                httpClient = injected,
            )

        service.close()
        service.close()

        assertTrue(injected.isActive, "close() must not close a caller-injected HttpClient")
        injected.close()
    }

    private fun repository(): GmailRepository {
        val runtime = GmailDatabase.connect(tempDir.resolve("gmail-lifecycle.db").toString())
        sqlite = runtime
        return GmailRepository(runtime)
    }

    private fun unusedHttpClient(): HttpClient =
        HttpClient(
            MockEngine { respond("ok", HttpStatusCode.OK, headersOf("Content-Type", "text/plain")) },
        )
}
