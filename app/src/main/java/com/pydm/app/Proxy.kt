package com.pydm.app

import android.net.Uri
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** One saved proxy. type: none | socks5 | http | mtproto */
data class ProxyCfg(
    val type: String = ProxyUtil.NONE,
    val server: String = "",
    val port: Int = 0,
    val user: String = "",
    val password: String = "",
    val secret: String = "",
    val forDirect: Boolean = false      // also use it for normal direct-link downloads
)

data class ProxyParse(val cfg: ProxyCfg? = null, val error: String? = null)

object ProxyUtil {
    const val NONE = "none"
    const val SOCKS5 = "socks5"
    const val HTTP = "http"
    const val MTPROTO = "mtproto"
    const val WEB = "web"          // web proxy: only a server (address) and a secret

    const val MTPROTO_NOTE = "MTProto proxies only carry Telegram's own traffic. They cannot carry YouTube, music or file " +
        "downloads, so this app cannot use one. Use a SOCKS5 or Web (HTTP) proxy, or use this one inside Telegram (button below)."

    /** "socks5://host:1080/" or "host:1080" typed into the server box -> plain host. */
    fun cleanHost(s: String): String =
        s.trim().substringAfter("://").substringBefore("/").substringBefore("?")
            .let { if (it.count { c -> c == ':' } == 1) it.substringBefore(":") else it }
            .removePrefix("[").removeSuffix("]").trim()

    /** If the user typed host:port in the server box and left the port empty. */
    fun portFromServerBox(s: String): Int {
        val h = s.trim().substringAfter("://").substringBefore("/")
        return if (h.count { c -> c == ':' } == 1) h.substringAfter(":").toIntOrNull() ?: 0 else 0
    }

    /** Null = fine, otherwise a message for the user. */
    fun validate(c: ProxyCfg): String? {
        if (c.type == NONE) return null
        val host = cleanHost(c.server)
        if (host.isEmpty()) return "Enter the server address."
        if (host.any { it.isWhitespace() }) return "The server address must not contain spaces."
        if (c.type == WEB) return if (c.secret.isBlank()) "Enter the secret." else null
        if (c.port !in 1..65535) return "Enter a port between 1 and 65535."
        return when (c.type) {
            SOCKS5, HTTP ->
                if (c.user.isBlank() && c.password.isNotEmpty()) "A password was entered without a username." else null
            MTPROTO ->
                if (c.secret.isBlank()) "Enter the secret."
                else if (!Regex("[0-9A-Za-z_=+/-]+").matches(c.secret.trim())) "The secret contains characters that are not allowed."
                else null
            else -> "Unknown proxy type."
        }
    }

    const val WEB_NOTE = "Web proxy: server and secret are saved, but the app does not yet know how this web proxy " +
        "expects requests (address format and how the secret is sent), so downloads still go direct."

    /** Whether downloads can really go through it (MTProto cannot). */
    fun usable(c: ProxyCfg) = (c.type == SOCKS5 || c.type == HTTP) && validate(c) == null

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun hostForUrl(h: String) = if (h.contains(':')) "[$h]" else h

    /** URL for yt-dlp (--proxy). socks5h = the proxy also resolves the names (needed for blocked sites). */
    fun ytUrl(c: ProxyCfg): String {
        if (!usable(c)) return ""
        val auth = if (c.user.isNotBlank()) "${enc(c.user)}:${enc(c.password)}@" else ""
        val scheme = if (c.type == SOCKS5) "socks5h" else "http"
        return "$scheme://$auth${hostForUrl(cleanHost(c.server))}:${c.port}"
    }

    fun javaProxy(c: ProxyCfg): Proxy? {
        if (!usable(c)) return null
        val type = if (c.type == SOCKS5) Proxy.Type.SOCKS else Proxy.Type.HTTP
        return Proxy(type, InetSocketAddress.createUnresolved(cleanHost(c.server), c.port))
    }

    // ---- user name / password for SOCKS5 and for plain Java connections ----------------------------
    private val authCfg = AtomicReference<ProxyCfg?>(null)

    init {
        Authenticator.setDefault(object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication? {
                val c = authCfg.get() ?: return null
                if (c.user.isBlank()) return null
                val isSocks = requestingProtocol?.startsWith("SOCKS", ignoreCase = true) == true
                return if (isSocks || requestorType == RequestorType.PROXY) PasswordAuthentication(c.user, c.password.toCharArray()) else null
            }
        })
    }

    fun prepareAuth(c: ProxyCfg) { authCfg.set(if (usable(c) && c.user.isNotBlank()) c else null) }

    /** Puts the proxy on an OkHttp client. [enabled] false = make sure that this client is direct. */
    fun applyTo(b: OkHttpClient.Builder, c: ProxyCfg, enabled: Boolean = true): OkHttpClient.Builder {
        val jp = if (enabled) javaProxy(c) else null
        if (jp == null) return b.proxy(Proxy.NO_PROXY)
        prepareAuth(c)
        b.proxy(jp)
        if (c.type == HTTP && c.user.isNotBlank()) {
            b.proxyAuthenticator { _, resp ->
                if (resp.request.header("Proxy-Authorization") != null) null
                else resp.request.newBuilder().header("Proxy-Authorization", Credentials.basic(c.user, c.password)).build()
            }
        }
        return b
    }

    /** Runs [block] with the proxy as the JVM default (for libraries that open plain URL connections). */
    fun <T> withDefaultProxy(c: ProxyCfg, block: () -> T): T {
        val jp = javaProxy(c) ?: return block()
        prepareAuth(c)
        val old = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI?): MutableList<Proxy> = mutableListOf(jp)
            override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) {}
        })
        try { return block() } finally { ProxySelector.setDefault(old) }
    }

    // ---- links ----------------------------------------------------------------------------------------
    /** Understands socks5://, socks5h://, http://, https://, tg://socks, tg://proxy and t.me links. */
    fun parseLink(text: String): ProxyParse {
        val t = text.trim()
        if (t.isEmpty()) return ProxyParse(error = "Paste a proxy link first.")
        val uri = try { Uri.parse(t) } catch (e: Exception) { return ProxyParse(error = "This is not a valid link.") }
        val scheme = uri.scheme?.lowercase() ?: return ProxyParse(error = "Start the link with socks5:// or http:// (or paste a Telegram proxy link).")
        val isTg = scheme == "tg" || uri.host?.lowercase() in listOf("t.me", "telegram.me")
        if (isTg) {
            val kind = (if (scheme == "tg") uri.host else uri.path?.trim('/'))?.lowercase() ?: ""
            val server = uri.getQueryParameter("server").orEmpty()
            val port = uri.getQueryParameter("port")?.toIntOrNull() ?: 0
            return when (kind) {
                "socks" -> ProxyParse(ProxyCfg(SOCKS5, server, port, uri.getQueryParameter("user").orEmpty(), uri.getQueryParameter("pass").orEmpty()))
                "proxy" -> ProxyParse(ProxyCfg(MTPROTO, server, port, secret = uri.getQueryParameter("secret").orEmpty()))
                else -> ProxyParse(error = "Unknown Telegram link.")
            }.let { if (it.cfg != null && (it.cfg.server.isBlank() || it.cfg.port == 0)) ProxyParse(error = "The link has no server or port.") else it }
        }
        val type = when (scheme) {
            "socks5", "socks5h", "socks" -> SOCKS5
            "http", "https" -> HTTP
            "socks4", "socks4a" -> return ProxyParse(error = "SOCKS4 is not supported. Use a SOCKS5 or HTTP proxy.")
            else -> return ProxyParse(error = "Unsupported link type \"$scheme\". Use socks5:// or http://.")
        }
        return try {
            val u = URI(t)
            val ui = u.rawUserInfo.orEmpty()
            val user = URLDecoder.decode(ui.substringBefore(":"), "UTF-8")
            val pass = if (ui.contains(":")) URLDecoder.decode(ui.substringAfter(":"), "UTF-8") else ""
            val host = u.host.orEmpty().removePrefix("[").removeSuffix("]")
            val port = if (u.port > 0) u.port else if (type == HTTP) 8080 else 1080
            if (host.isEmpty()) ProxyParse(error = "The link has no server.") else ProxyParse(ProxyCfg(type, host, port, user, pass))
        } catch (e: Exception) { ProxyParse(error = "This is not a valid proxy link.") }
    }

    /** A link that Telegram itself opens (for MTProto / SOCKS5 inside Telegram). */
    fun telegramLink(c: ProxyCfg): String? {
        if (validate(c) != null) return null
        val host = enc(cleanHost(c.server))
        return when (c.type) {
            MTPROTO -> "tg://proxy?server=$host&port=${c.port}&secret=${enc(c.secret.trim())}"
            SOCKS5 -> "tg://socks?server=$host&port=${c.port}" +
                if (c.user.isNotBlank()) "&user=${enc(c.user)}&pass=${enc(c.password)}" else ""
            else -> null
        }
    }

    fun describe(c: ProxyCfg): String = when {
        c.type == NONE -> "No proxy (direct connection)."
        validate(c) != null -> "Proxy incomplete: ${validate(c)}"
        c.type == MTPROTO -> "MTProto selected: cannot be used for downloads (direct connection is used)."
        c.type == WEB -> "Web proxy ${cleanHost(c.server)} saved; not connected to downloads yet (direct connection is used)."
        else -> "${if (c.type == SOCKS5) "SOCKS5" else "Web proxy"} ${cleanHost(c.server)}:${c.port}" +
            if (c.forDirect) " (YouTube, Music and direct links)" else " (YouTube and Music)"
    }

    // ---- test -----------------------------------------------------------------------------------------
    /** Blocking. First checks that the proxy server answers, then loads a YouTube page through it. */
    fun test(c: ProxyCfg): Pair<Boolean, String> {
        validate(c)?.let { return false to it }
        if (c.type == MTPROTO) return false to MTPROTO_NOTE
        if (c.type == WEB) return false to WEB_NOTE
        if (c.type == NONE) return true to "No proxy is set; the connection is direct."
        val host = cleanHost(c.server)
        // step 1: does the proxy server accept connections at all?
        try {
            Socket().use { it.connect(InetSocketAddress(host, c.port), 8000) }
        } catch (e: java.net.UnknownHostException) {
            return false to "The server name \"$host\" cannot be resolved. Check the address."
        } catch (e: java.net.SocketTimeoutException) {
            return false to "$host:${c.port} did not answer within 8 seconds. Wrong address/port, or the server is blocked or down."
        } catch (e: Exception) {
            return false to "Cannot connect to $host:${c.port} (${e.message ?: e.javaClass.simpleName}). Check the address and port."
        }
        // step 2: a real HTTPS request through it
        val client = applyTo(OkHttpClient.Builder().callTimeout(25, TimeUnit.SECONDS), c).build()
        val t0 = System.currentTimeMillis()
        return try {
            client.newCall(Request.Builder().url("https://www.youtube.com/generate_204").build()).execute().use { r ->
                val ms = System.currentTimeMillis() - t0
                when {
                    r.code == 407 -> false to "The proxy asks for a username and password (or they are wrong)."
                    r.code in 200..399 -> true to "Proxy works: YouTube reached through ${if (c.type == SOCKS5) "SOCKS5" else "the web proxy"} in $ms ms."
                    else -> false to "The proxy answered, but YouTube returned HTTP ${r.code}."
                }
            }
        } catch (e: Exception) {
            val m = (e.message ?: "").lowercase()
            false to when {
                m.contains("auth") -> "The proxy rejected the username/password."
                m.contains("407") -> "The proxy asks for a username and password (or they are wrong)."
                m.contains("connection refused") -> "The proxy refused the connection. Wrong port or the proxy is not running."
                m.contains("timeout") || m.contains("timed out") -> "The proxy accepted the connection but YouTube did not answer in time."
                m.contains("ssl") || m.contains("handshake") -> "TLS error through the proxy (${e.message}). It may be the wrong proxy type (SOCKS5 vs HTTP)."
                m.contains("socks") -> "SOCKS error: ${e.message}. Check that this really is a SOCKS5 proxy."
                else -> "Failed through the proxy: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }
}
