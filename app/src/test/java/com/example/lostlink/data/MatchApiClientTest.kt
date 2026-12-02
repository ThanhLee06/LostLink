package com.example.lostlink.data

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress

class MatchApiClientTest {

    @Test
    fun getPostMatchesParsesSuggestionsAndPrivacy() = runBlocking {
        var authHeader: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/v1/posts/lost-1/matches") { exchange ->
                authHeader = exchange.requestHeaders.getFirst("Authorization")
                val body = """{"postId":"lost-1","items":[{"matchId":"found-1__lost-1","pairKey":"found-1__lost-1","postId":"lost-1","status":"PENDING","score":0.875,"counterpartActive":true,"counterpart":{"postId":"found-1","title":"Nhặt được ví da nâu","type":"FOUND","status":"OPEN","categoryId":"wallet","areaId":"canteen","location":"Căn tin CS1","createdAt":"2026-11-28T08:00:00Z","imageUrl":"https://res.cloudinary.com/demo/image/upload/v1/wallet.jpg","authorName":"Minh","allowContact":false,"contactEmail":null}}]}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            val client = BackendApiClient("http://127.0.0.1:${server.address.port}", tokenProvider = { "id-tok" }, allowCleartext = true)
            val items = client.getPostMatches("lost-1").getOrThrow()
            assertEquals("Bearer id-tok", authHeader)
            assertEquals(1, items.size)
            assertEquals("found-1__lost-1", items[0].matchId)
            assertEquals(0.875, items[0].score, 0.001)
            assertFalse(items[0].counterpart.allowContact)
            assertNull(items[0].counterpart.contactEmail)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun submitMatchFeedbackHandlesSuccessAndConflict() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/v1/matches/pair-ok/feedback") { exchange ->
                val reqJson = SimpleJson.parseObject(exchange.requestBody.reader(Charsets.UTF_8).readText())
                assertEquals("lost-1", SimpleJson.stringValue(reqJson, "postId"))
                assertEquals("CONFIRM", SimpleJson.stringValue(reqJson, "action"))
                val body = """{"matchId":"pair-ok","postId":"lost-1","status":"CONFIRMED","myResponse":"CONFIRMED","allowContact":true,"contactEmail":"finder@ut.edu.vn"}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            createContext("/api/v1/matches/pair-gone/feedback") { exchange ->
                val body = """{"detail":"Bài đăng đối ứng đã bị ẩn.","code":"COUNTERPART_UNAVAILABLE"}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(409, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            val client = BackendApiClient("http://127.0.0.1:${server.address.port}", tokenProvider = { "id-tok" }, allowCleartext = true)
            val ok = client.submitMatchFeedback("pair-ok", "lost-1", "CONFIRM").getOrThrow()
            assertEquals("CONFIRMED", ok.status)
            assertEquals("finder@ut.edu.vn", ok.contactEmail)

            val ex = client.submitMatchFeedback("pair-gone", "lost-1", "CONFIRM").exceptionOrNull() as BackendApiException
            assertEquals(409, ex.statusCode)
            assertEquals("COUNTERPART_UNAVAILABLE", ex.code)
        } finally {
            server.stop(0)
        }
    }
}
