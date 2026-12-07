package me.sorihiko.dango.music

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.HttpURLConnection
import java.net.URL

/** Spotify Web API：带上登录令牌，过期了自动刷新一次。只连 api.spotify.com。 */
internal object SpotifyHttp {
    private const val BASE = "https://api.spotify.com/v1"

    class Response(val code: Int, val body: JsonElement?) {
        val ok: Boolean get() = code in 200..299
        val json: JsonObject get() = body?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        /** Spotify 错误里的 reason（比如 NO_ACTIVE_DEVICE、PREMIUM_REQUIRED） */
        val reason: String get() = json.obj("error")?.text("reason").orEmpty()
    }

    /** [path] 以 / 开头（相对 /v1），或者是 Spotify 给的完整 next 地址 */
    fun call(method: String, path: String, body: JsonElement? = null): Response {
        val url = if (path.startsWith("https://api.spotify.com/")) path else BASE + path
        var res = raw(method, url, SpotifyAuth.token(), body)
        if (res.code == 401) res = raw(method, url, SpotifyAuth.token(forceRefresh = true), body)
        if (res.code == 429) throw SourceAccessException("Spotify is limiting requests. Please wait a moment and try again.")
        return res
    }

    /** GET，失败就抛出给玩家看的错误 */
    fun get(path: String): JsonObject {
        val res = call("GET", path)
        if (!res.ok) throw error(res)
        return res.json
    }

    fun error(res: Response): SourceAccessException = SourceAccessException(when {
        res.reason == "PREMIUM_REQUIRED" -> "Controlling Spotify playback requires Spotify Premium."
        res.reason == "NO_ACTIVE_DEVICE" ->
            "No Spotify device found. Open Spotify on this computer or your phone, then try again."
        res.code == 403 -> "Spotify refused this request. Your Spotify app may only allow accounts added under User Management in the dashboard."
        res.code == 404 -> "Spotify could not find this item."
        res.code >= 500 -> "Spotify is having problems right now. Please try again later."
        else -> "Spotify request failed. Please try again."
    })

    /** 刚换到令牌时读一下账号资料；读不到（开发模式没把这个账号加进去）返回 null */
    fun profile(token: String): JsonObject? {
        val res = raw("GET", "$BASE/me", token, null)
        return if (res.ok) res.json else null
    }

    private fun raw(method: String, url: String, token: String, body: JsonElement?): Response {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            require(conn.url.host == "api.spotify.com")
            conn.requestMethod = method
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/json")
            if (method != "GET") {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                val bytes = (body?.toString() ?: "").toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            val json = if (text.isBlank()) null else try { JsonParser().parse(text) } catch (_: Exception) { null }
            return Response(code, json)
        } finally { conn.disconnect() }
    }

    /** 不用登录的公开接口（LRCLIB 歌词）：失败返回 null */
    fun publicJson(url: String): JsonElement? {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.setRequestProperty("User-Agent", "DangoMusic (https://github.com/Sorihiko/DangoMusic)")
            conn.setRequestProperty("Accept", "application/json")
            if (conn.responseCode !in 200..299) return null
            val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            return try { JsonParser().parse(text) } catch (_: Exception) { null }
        } catch (_: java.io.IOException) {
            return null
        } finally { conn.disconnect() }
    }
}
