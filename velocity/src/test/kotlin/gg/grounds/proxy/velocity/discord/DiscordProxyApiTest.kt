package gg.grounds.proxy.velocity.discord

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DiscordProxyApiTest {
    @Test
    fun `proxy uses authenticated players uuid and rotates token without following redirects`() {
        val player = UUID.randomUUID()
        val paths = mutableListOf<String>()
        val tokens = mutableListOf<String>()
        var token = "first"
        var redirect = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                paths += exchange.requestURI.path
                tokens += exchange.requestHeaders.getFirst("Authorization")
                val bytes = """{"connection":null,"sync":null,"cleanup":null}""".toByteArray()
                if (redirect)
                    exchange.responseHeaders.add(
                        "Location",
                        "http://127.0.0.1:${server.address.port}/foreign",
                    )
                exchange.sendResponseHeaders(if (redirect) 307 else 200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            }
        }
        server.start()
        try {
            HttpDiscordProxyApi(URI("http://127.0.0.1:${server.address.port}")) { token }
                .use { api ->
                    assertNull(api.connection(player).discordId)
                    token = "second"
                    redirect = true
                    assertThrows(DiscordApiFailure::class.java) { api.connection(player) }
                    assertEquals(listOf("Bearer first", "Bearer second"), tokens)
                    assertEquals(
                        listOf(
                            "/v1/internal/account/discord/proxy/accounts/$player/connection",
                            "/v1/internal/account/discord/proxy/accounts/$player/connection",
                        ),
                        paths,
                    )
                }
        } finally {
            server.stop(0)
        }
    }
}
