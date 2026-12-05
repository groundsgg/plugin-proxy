package gg.grounds.proxy.velocity.discord

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class DiscordAccountView(
    val discordId: String?,
    val discordName: String?,
    val roleStatus: String?,
    val cleanupPending: Boolean,
)

data class DiscordLinkRequest(
    val id: UUID,
    val origin: String,
    val status: String,
    val expiresAt: Instant,
    val discordId: String?,
    val discordName: String?,
)

data class DiscordLinkChallenge(val id: UUID, val code: String, val expiresAt: Instant)

class DiscordApiFailure(val code: String) : RuntimeException(code)

interface DiscordProxyApi : AutoCloseable {
    fun connection(player: UUID): DiscordAccountView

    fun current(player: UUID): DiscordLinkRequest?

    fun request(player: UUID, request: UUID): DiscordLinkRequest

    fun start(player: UUID): DiscordLinkChallenge

    fun accept(player: UUID, code: String): DiscordLinkRequest

    fun confirm(player: UUID, request: UUID): DiscordAccountView

    fun cancel(player: UUID, request: UUID)
}

class HttpDiscordProxyApi(private val base: URI, private val token: () -> String?) :
    DiscordProxyApi {
    private val http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()

    init {
        require(base.scheme in setOf("http", "https") && base.host != null && base.userInfo == null)
    }

    override fun connection(player: UUID): DiscordAccountView {
        val root = call(player, "GET", "/connection")
        if (!root.has("connection")) throw DiscordApiFailure("invalid_account_response")
        val connection = root["connection"].takeUnless { it.isJsonNull }?.asJsonObject
        val sync = root["sync"]?.takeIf { it.isJsonObject }?.asJsonObject
        return view(
            connection,
            sync?.text("status"),
            root.has("cleanup") && !root["cleanup"].isJsonNull,
        )
    }

    override fun current(player: UUID): DiscordLinkRequest? {
        val root = call(player, "GET", "/link-requests/current")
        if (!root.has("request")) throw DiscordApiFailure("invalid_account_response")
        return root["request"].takeUnless { it.isJsonNull }?.let(::parseRequest)
    }

    override fun request(player: UUID, request: UUID) =
        parseRequest(call(player, "GET", "/link-requests/$request"))

    override fun start(player: UUID): DiscordLinkChallenge {
        val root = call(player, "POST", "/link-requests")
        val code =
            root.text("code")?.takeIf { it.matches(Regex("[A-Z0-9]{1,64}")) }
                ?: throw DiscordApiFailure("invalid_account_response")
        return DiscordLinkChallenge(
            UUID.fromString(root.text("id")),
            code,
            Instant.parse(root.text("expiresAt")),
        )
    }

    override fun accept(player: UUID, code: String): DiscordLinkRequest {
        if (code.length !in 1..64) throw DiscordApiFailure("invalid_link_code")
        val body = JsonObject().apply { addProperty("code", code) }
        return parseRequest(call(player, "POST", "/link-requests/accept", body))
    }

    override fun confirm(player: UUID, request: UUID) =
        view(call(player, "POST", "/link-requests/$request/confirm"), "PENDING", false)

    override fun cancel(player: UUID, request: UUID) {
        call(player, "POST", "/link-requests/$request/cancel")
    }

    private fun view(link: JsonObject?, status: String?, cleanup: Boolean): DiscordAccountView {
        val id = link?.text("discordId")
        if (link != null && (id == null || !id.matches(Regex("[1-9][0-9]{0,19}"))))
            throw DiscordApiFailure("invalid_account_response")
        return DiscordAccountView(
            id,
            link?.text("discordName"),
            status,
            cleanup || (id == null && status in setOf("PENDING", "ERROR")),
        )
    }

    private fun parseRequest(value: JsonElement): DiscordLinkRequest =
        try {
            val root = value.asJsonObject
            val origin =
                root.text("origin")!!.also { require(it in setOf("HUB", "MINECRAFT", "DISCORD")) }
            val status =
                root.text("status")!!.also {
                    require(
                        it in
                            setOf(
                                "WAITING",
                                "AWAITING_CONFIRMATION",
                                "CONNECTED",
                                "CANCELLED",
                                "EXPIRED",
                            )
                    )
                }
            DiscordLinkRequest(
                UUID.fromString(root.text("id")),
                origin,
                status,
                Instant.parse(root.text("expiresAt")),
                root.text("discordId"),
                root.text("discordName"),
            )
        } catch (error: Exception) {
            throw DiscordApiFailure("invalid_account_response")
        }

    private fun call(
        player: UUID,
        method: String,
        path: String,
        body: JsonObject? = null,
    ): JsonObject =
        try {
            val secret =
                token()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw DiscordApiFailure("account_credentials_unavailable")
            val request =
                HttpRequest.newBuilder(
                        base.resolve("/v1/internal/account/discord/proxy/accounts/$player$path")
                    )
                    .timeout(Duration.ofSeconds(5))
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer $secret")
            val publisher =
                if (body == null) HttpRequest.BodyPublishers.noBody()
                else {
                    request.header("Content-Type", "application/json")
                    HttpRequest.BodyPublishers.ofString(body.toString())
                }
            val response =
                http.send(
                    request.method(method, publisher).build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            if (response.body().length > 1_048_576)
                throw DiscordApiFailure("invalid_account_response")
            if (response.statusCode() == 204) return JsonObject()
            val root =
                runCatching { JsonParser.parseString(response.body()).asJsonObject }.getOrNull()
            if (response.statusCode() !in 200..299) {
                val code =
                    root?.text("code")?.takeIf { it.matches(Regex("[a-z_]{1,64}")) }
                        ?: "account_unavailable"
                throw DiscordApiFailure(code)
            }
            root ?: throw DiscordApiFailure("invalid_account_response")
        } catch (error: DiscordApiFailure) {
            throw error
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw DiscordApiFailure("account_unavailable")
        } catch (error: Exception) {
            throw DiscordApiFailure("account_unavailable")
        }

    private fun JsonObject.text(name: String) =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    override fun close() {
        http.close()
    }
}
