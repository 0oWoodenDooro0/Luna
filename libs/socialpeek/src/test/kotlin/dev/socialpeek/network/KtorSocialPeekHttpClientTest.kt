package dev.socialpeek.network

import dev.socialpeek.exception.HttpStatusException
import dev.socialpeek.exception.PostNotFoundException
import dev.socialpeek.exception.RateLimitedException
import dev.socialpeek.exception.SocialPeekException
import dev.socialpeek.test.createMockHttpClient
import dev.socialpeek.test.jsonResponse
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KtorSocialPeekHttpClientTest {
    @Test
    fun `get returns body text on 200 OK`() =
        runTest {
            val client = createMockHttpClient { jsonResponse("hello world") }
            assertEquals("hello world", client.get("https://example.com/resource"))
        }

    @Test
    fun `get throws PostNotFoundException on 404`() =
        runTest {
            val client = createMockHttpClient { jsonResponse("missing", status = HttpStatusCode.NotFound) }
            assertFailsWith<PostNotFoundException> { client.get("https://example.com/gone") }
        }

    @Test
    fun `get throws RateLimitedException on 429`() =
        runTest {
            val client = createMockHttpClient { jsonResponse("slow down", status = HttpStatusCode.TooManyRequests) }
            assertFailsWith<RateLimitedException> { client.get("https://example.com/resource") }
        }

    @Test
    fun `get throws HttpStatusException with details for other non-2xx statuses`() =
        runTest {
            val cases =
                listOf(
                    Triple(HttpStatusCode.Forbidden, """{"error":{"code":403}}""", "HTTP 403: {\"error\":{\"code\":403}}"),
                    Triple(HttpStatusCode.ServiceUnavailable, "Service Unavailable", "HTTP 503: Service Unavailable"),
                    Triple(HttpStatusCode.InternalServerError, "", "HTTP 500"),
                )

            for ((status, body, expectedMessage) in cases) {
                val client = createMockHttpClient { jsonResponse(body, status = status) }
                val exception =
                    assertFailsWith<HttpStatusException> {
                        client.get("https://example.com/resource")
                    }
                assertTrue(exception is SocialPeekException, "HttpStatusException must remain a SocialPeekException")
                assertEquals("https://example.com/resource", exception.url)
                assertEquals(status.value, exception.statusCode)
                assertEquals(body, exception.responseBody)
                assertEquals(expectedMessage, exception.message)
            }
        }

    @Test
    fun `HttpStatusException message never leaks URL query parameters such as API keys`() =
        runTest {
            val client =
                createMockHttpClient {
                    jsonResponse("""{"error":{"code":403}}""", status = HttpStatusCode.Forbidden)
                }
            val urlWithKey = "https://example.com/resource?key=SECRET_KEY"
            val exception =
                assertFailsWith<HttpStatusException> {
                    client.get(urlWithKey)
                }
            assertEquals(urlWithKey, exception.url)
            assertFalse(exception.message!!.contains("SECRET_KEY"), "message must not contain the URL query secret")
            assertEquals("HTTP 403: {\"error\":{\"code\":403}}", exception.message)
        }
}
