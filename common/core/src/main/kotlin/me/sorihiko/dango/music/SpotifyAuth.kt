package me.sorihiko.dango.music

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import me.sorihiko.dango.DangoLogger
import me.sorihiko.dango.DangoMusic
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Properties

/**
 * Spotify 登录：官方的 Authorization Code + PKCE 流程，不需要 Client Secret。
 *
 * Spotify 不给第三方应用音频流，所以 Spotify 音源的歌是在玩家自己的 Spotify App（电脑 / 手机，Spotify Connect）里放的，
 * 这里只负责拿到能控制播放、读歌单的令牌。
 *
 * 每个玩家要在 Spotify 开发者后台建一个自己的 App（Spotify 不让一个 Client ID 给很多人用），
 * Redirect URI 填 [REDIRECT_URI]，再把 Client ID 粘进登录窗口。也可以在
 * .minecraft/config/dangomusic/spotify.properties（或构建时打进 jar 的 /spotify.properties）里写 clientId=...
 *
 * 令牌和其它登录信息一样存在用户目录（[me.sorihiko.dango.CredentialStore]），不放 config。
 */
object SpotifyAuth {
    const val REDIRECT_PORT = 43117
    const val REDIRECT_URI = "http://127.0.0.1:$REDIRECT_PORT/callback"
    const val DASHBOARD_URL = "https://developer.spotify.com/dashboard"
    private const val AUTHORIZE_URL = "https://accounts.spotify.com/authorize"
    private const val TOKEN_URL = "https://accounts.spotify.com/api/token"
    private const val LOGIN_TIMEOUT_MS = 5 * 60_000L
    private val SCOPES = listOf(
        "user-read-playback-state", "user-modify-playback-state", "user-read-currently-playing",
        "user-library-read", "user-library-modify", "user-top-read", "user-read-recently-played",
        "playlist-read-private", "playlist-read-collaborative", "playlist-modify-private", "playlist-modify-public",
    ).joinToString(" ")
    private val CLIENT_ID = Regex("[0-9a-fA-F]{32}")

    private class Session(
        val clientId: String,
        val accessToken: String,
        val refreshToken: String,
        val expiresAt: Long,
        val userId: String,
        val displayName: String,
        val avatarUrl: String,
    )

    private val lock = Any()
    @Volatile private var session: Session? = null
    @Volatile private var loaded = false
    /** 只填了 Client ID、还没登录时也要记住它 */
    @Volatile private var savedClientId = ""

    private fun file() = DangoMusic.instance.credentialDir.resolve("spotify_auth.json")

    // ---------------------------------------------------------------- 账号信息

    val loggedIn: Boolean get() = load() != null
    val userId: String get() = load()?.userId.orEmpty()
    val displayName: String get() = load()?.displayName.orEmpty()
    val avatarUrl: String get() = load()?.avatarUrl.orEmpty()

    /** 正在用的 Client ID：登录窗口里粘的优先，其次 spotify.properties */
    val clientId: String
        get() {
            load()
            return session?.clientId ?: savedClientId.ifEmpty { configClientId }
        }

    private val configClientId: String by lazy {
        val p = Properties()
        try {
            val local = try { DangoMusic.instance.clientDir.resolve("spotify.properties").toFile() } catch (_: Throwable) { null }
            val stream: InputStream? = if (local != null && local.isFile) local.inputStream()
                else SpotifyAuth::class.java.getResourceAsStream("/spotify.properties")
            stream?.use { p.load(it) }
        } catch (_: Exception) {}
        p.getProperty("clientId", "").trim().takeIf { CLIENT_ID.matches(it) }.orEmpty()
    }

    /** 登录窗口里"粘贴 Client ID"；格式不对返回 false */
    fun setClientId(raw: String): Boolean {
        val id = raw.trim()
        if (!CLIENT_ID.matches(id)) return false
        synchronized(lock) {
            load()
            if (session?.clientId != id) session = null
            savedClientId = id.lowercase()
            write()
        }
        return true
    }

    /** 换一个 Client ID：清掉登录和保存的 ID（配置文件里的那个还在） */
    fun clearClientId() = synchronized(lock) {
        load()
        session = null
        savedClientId = ""
        write()
    }

    fun logout() = synchronized(lock) {
        load()
        session = null
        write()
        SpotifyConnect.reset()
    }

    private fun load(): Session? {
        if (loaded) return session
        synchronized(lock) {
            if (loaded) return session
            loaded = true
            try {
                val f = file()
                if (Files.isRegularFile(f)) {
                    val o = JsonParser().parse(String(Files.readAllBytes(f), Charsets.UTF_8)).asJsonObject
                    savedClientId = o.text("clientId").takeIf { CLIENT_ID.matches(it) }.orEmpty()
                    val refresh = o.text("refreshToken")
                    if (savedClientId.isNotEmpty() && refresh.isNotEmpty()) {
                        session = Session(savedClientId, o.text("accessToken"), refresh, o.number("expiresAt"),
                            o.text("userId"), o.text("displayName"), o.text("avatarUrl"))
                    }
                }
            } catch (e: Exception) {
                DangoLogger.warn("Spotify: saved login unreadable ({})", e.javaClass.simpleName)
            }
            return session
        }
    }

    /** 调用方持有 [lock] */
    private fun write() {
        try {
            val s = session
            val o = JsonObject().apply {
                addProperty("clientId", s?.clientId ?: savedClientId)
                if (s != null) {
                    addProperty("accessToken", s.accessToken); addProperty("refreshToken", s.refreshToken)
                    addProperty("expiresAt", s.expiresAt); addProperty("userId", s.userId)
                    addProperty("displayName", s.displayName); addProperty("avatarUrl", s.avatarUrl)
                }
            }
            val target = file()
            Files.createDirectories(target.parent)
            if (o.text("clientId").isEmpty() && s == null) {
                Files.deleteIfExists(target)
                return
            }
            val tmp = target.resolveSibling(target.fileName.toString() + ".tmp")
            Files.write(tmp, o.toString().toByteArray(Charsets.UTF_8))
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            DangoLogger.warn("Spotify: could not save login ({})", e.javaClass.simpleName)
        }
    }

    // ---------------------------------------------------------------- 令牌

    /** 能用的 access token（快过期就先刷新）；没登录 / 登录失效抛 [SourceAccessException] */
    fun token(forceRefresh: Boolean = false): String {
        val s = load() ?: throw SourceAccessException("Log in to Spotify first.")
        if (!forceRefresh && s.accessToken.isNotEmpty() && System.currentTimeMillis() < s.expiresAt - 60_000L) return s.accessToken
        synchronized(lock) {
            val cur = session ?: throw SourceAccessException("Log in to Spotify first.")
            if (cur !== s && !forceRefresh && System.currentTimeMillis() < cur.expiresAt - 60_000L) return cur.accessToken
            val (code, body) = postForm(mapOf("grant_type" to "refresh_token", "refresh_token" to cur.refreshToken, "client_id" to cur.clientId))
            if (code == 400 || code == 401) {
                DangoLogger.warn("Spotify: refresh rejected ({}), login cleared", code)
                session = null
                write()
                throw SourceAccessException("Spotify login is no longer valid. Please log in again.")
            }
            if (code !in 200..299 || body == null || body.text("access_token").isEmpty())
                throw SourceAccessException("Could not reach Spotify. Check your network and try again.")
            val next = Session(cur.clientId, body.text("access_token"), body.text("refresh_token").ifEmpty { cur.refreshToken },
                System.currentTimeMillis() + body.number("expires_in").coerceAtLeast(60) * 1000L, cur.userId, cur.displayName, cur.avatarUrl)
            session = next
            write()
            return next.accessToken
        }
    }

    private fun postForm(form: Map<String, String>): Pair<Int, JsonObject?> {
        val conn = URL(TOKEN_URL).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(form.entries.joinToString("&") { (k, v) -> k + "=" + SourceHttp.enc(v) }.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            val json = try { JsonParser().parse(text).takeIf { it.isJsonObject }?.asJsonObject } catch (_: Exception) { null }
            return code to json
        } finally { conn.disconnect() }
    }

    // ---------------------------------------------------------------- 登录（浏览器 + 本机回调）

    /** 复用扫码登录的状态，登录窗口按它显示 */
    @Volatile var state = NeteaseLogin.State.IDLE
        private set
    /** 出错时给玩家看的说明（英文原文，界面上再翻译） */
    @Volatile var message = ""
        private set
    /** 这次登录要打开的网址（浏览器没自己打开时可以复制） */
    @Volatile var authUrl = ""
        private set

    @Volatile private var server: ServerSocket? = null
    @Volatile private var attempt = 0

    fun start() {
        cancel()
        val id = clientId
        if (id.isEmpty()) {
            state = NeteaseLogin.State.IDLE
            message = ""
            return
        }
        val gen = synchronized(lock) { ++attempt }
        state = NeteaseLogin.State.LOADING
        message = ""
        val random = SecureRandom()
        val verifier = b64(ByteArray(64).also(random::nextBytes))
        val challenge = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        val csrf = b64(ByteArray(16).also(random::nextBytes))
        val url = AUTHORIZE_URL + "?response_type=code&client_id=" + SourceHttp.enc(id) +
            "&scope=" + SourceHttp.enc(SCOPES) + "&redirect_uri=" + SourceHttp.enc(REDIRECT_URI) +
            "&code_challenge_method=S256&code_challenge=" + challenge + "&state=" + csrf
        // 本机回调用最简单的 ServerSocket：Minecraft 自带的 Java 不一定有 com.sun.net.httpserver
        val socket = try {
            ServerSocket(REDIRECT_PORT, 8, InetAddress.getByName("127.0.0.1"))
        } catch (e: Exception) {
            DangoLogger.warn("Spotify: callback port unavailable: {}", e.toString())
            fail("Port $REDIRECT_PORT is in use. Close the program using it and try again.")
            return
        }
        server = socket
        Thread({ serve(socket, gen, id, csrf, verifier) }, "Dango-Spotify-Callback").apply { isDaemon = true }.start()
        authUrl = url
        state = NeteaseLogin.State.WAITING
        openInBrowser(url)
        Thread({
            try { Thread.sleep(LOGIN_TIMEOUT_MS) } catch (_: InterruptedException) {}
            if (gen == attempt && state == NeteaseLogin.State.WAITING) {
                stopServer()
                state = NeteaseLogin.State.EXPIRED
            }
        }, "Dango-Spotify-Login-Timeout").apply { isDaemon = true }.start()
    }

    fun cancel() {
        synchronized(lock) { attempt++ }
        stopServer()
        if (state != NeteaseLogin.State.SUCCESS) state = NeteaseLogin.State.IDLE
        message = ""
    }

    /** 登录窗口关掉后回到初始状态 */
    fun reset() {
        cancel()
        state = NeteaseLogin.State.IDLE
    }

    private fun stopServer() {
        val s = server ?: return
        server = null
        try { s.close() } catch (_: Exception) {}
    }

    /** 等浏览器跳回 /callback?code=…&state=…；别的请求（favicon 之类）回个 404 */
    private fun serve(socket: ServerSocket, gen: Int, id: String, csrf: String, verifier: String) {
        while (gen == attempt && !socket.isClosed) {
            val client = try { socket.accept() } catch (_: Exception) { return }
            client.use { c ->
                try {
                    c.soTimeout = 5000
                    val line = c.getInputStream().bufferedReader(Charsets.US_ASCII).readLine().orEmpty()
                    // "GET /callback?code=...&state=... HTTP/1.1"
                    val target = line.split(' ').getOrNull(1).orEmpty()
                    val callback = target.substringBefore('?') == "/callback"
                    val params = target.substringAfter('?', "").split('&').mapNotNull {
                        val k = it.substringBefore('=', "")
                        if (k.isEmpty()) null else k to try { URLDecoder.decode(it.substringAfter('='), "UTF-8") } catch (_: Exception) { "" }
                    }.toMap()
                    val mine = callback && params["state"] == csrf
                    val ok = mine && !params["code"].isNullOrEmpty()
                    val page = if (ok) "Logged in to Spotify. You can close this tab and return to Minecraft."
                        else "Spotify login was not completed. Return to Minecraft and try again."
                    val body = ("<!DOCTYPE html><meta charset=\"utf-8\"><title>Dango Music</title>" +
                        "<body style=\"font-family:sans-serif;background:#121212;color:#fff;text-align:center;padding-top:20vh\"><h2>Dango Music</h2><p>" +
                        page + "</p></body>").toByteArray(Charsets.UTF_8)
                    val head = (if (callback) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 404 Not Found\r\n") +
                        "Content-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    c.getOutputStream().apply { write(head.toByteArray(Charsets.US_ASCII)); write(body); flush() }
                    if (!mine || gen != attempt) return@use
                    stopServer()
                    val code = params["code"]
                    if (code.isNullOrEmpty()) {
                        fail(if (params["error"] == "access_denied") "Spotify login was cancelled." else "Spotify login failed. Please try again.")
                        return
                    }
                    state = NeteaseLogin.State.SCANNED
                    exchange(gen, id, code, verifier)
                    return
                } catch (_: Exception) { /* 这个连接坏了，等下一个 */ }
            }
        }
    }

    private fun fail(msg: String) {
        message = msg
        state = NeteaseLogin.State.ERROR
    }

    private fun exchange(gen: Int, id: String, code: String, verifier: String) {
        try {
            val (status, body) = postForm(mapOf("grant_type" to "authorization_code", "code" to code,
                "redirect_uri" to REDIRECT_URI, "client_id" to id, "code_verifier" to verifier))
            if (gen != attempt) return
            if (status !in 200..299 || body == null || body.text("access_token").isEmpty() || body.text("refresh_token").isEmpty()) {
                DangoLogger.warn("Spotify: token exchange failed ({} {})", status, body?.text("error").orEmpty())
                return fail(if (body?.text("error") == "invalid_client") "Spotify rejected the Client ID. Check it in the Spotify dashboard."
                    else "Spotify login failed. Please try again.")
            }
            val token = body.text("access_token")
            val profile = SpotifyHttp.profile(token)
            if (gen != attempt) return
            if (profile == null) return fail("Spotify accepted the login but refused to read your profile. " +
                "In the Spotify dashboard, add your account under User Management.")
            val images = profile.array("images").mapNotNull { if (it.isJsonObject) it.asJsonObject.text("url").takeIf { u -> u.isNotEmpty() } else null }
            synchronized(lock) {
                session = Session(id.lowercase(), token, body.text("refresh_token"),
                    System.currentTimeMillis() + body.number("expires_in").coerceAtLeast(60) * 1000L,
                    profile.text("id"), profile.text("display_name"), images.lastOrNull().orEmpty())
                savedClientId = id.lowercase()
                write()
            }
            DangoLogger.info("Spotify: logged in")
            state = NeteaseLogin.State.SUCCESS
        } catch (e: Exception) {
            DangoLogger.warn("Spotify: login failed: {}", e.javaClass.simpleName)
            if (gen == attempt) fail("Could not reach Spotify. Check your network and try again.")
        }
    }

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** 用系统默认程序打开网址 / spotify: 链接；打不开返回 false */
    fun openInBrowser(url: String): Boolean {
        val os = System.getProperty("os.name", "").lowercase()
        val command = when {
            "win" in os -> listOf("rundll32", "url.dll,FileProtocolHandler", url)
            "mac" in os || "darwin" in os -> listOf("open", url)
            else -> listOf("xdg-open", url)
        }
        return try {
            ProcessBuilder(command).start()
            true
        } catch (e: Exception) {
            DangoLogger.warn("Could not open the browser: {}", e.javaClass.simpleName)
            false
        }
    }
}
