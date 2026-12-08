package com.pydm.app

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings block: choose the proxy type and enter its details. Everything is saved at once. */
@Composable
fun ProxySettings() {
    val p = Manager.prefs
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val start = remember { p.proxyCfg() }
    var type by remember { mutableStateOf(start.type) }
    var server by remember { mutableStateOf(start.server) }
    var port by remember { mutableStateOf(if (start.port > 0) start.port.toString() else "") }
    var user by remember { mutableStateOf(start.user) }
    var pass by remember { mutableStateOf(start.password) }
    var secret by remember { mutableStateOf(start.secret) }
    var forDirect by remember { mutableStateOf(start.forDirect) }
    var showPass by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf("") }
    var linkMsg by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var testMsg by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    fun cfg(): ProxyCfg {
        val typedPort = port.toIntOrNull() ?: 0
        return ProxyCfg(type, server.trim(), if (typedPort > 0) typedPort else ProxyUtil.portFromServerBox(server),
            user.trim(), pass, secret.trim(), forDirect)
    }
    fun save() { p.saveProxy(cfg()); testMsg = null }
    val err = ProxyUtil.validate(cfg())

    Text("Proxy for YouTube and Music", style = MaterialTheme.typography.titleSmall)
    Drop("Type:", listOf(
        ProxyUtil.NONE to "No proxy (direct)", ProxyUtil.SOCKS5 to "SOCKS5 proxy",
        ProxyUtil.WEB to "Web proxy", ProxyUtil.HTTP to "HTTP proxy (port, user, password)", ProxyUtil.MTPROTO to "MTProto proxy"
    ), type) { type = it; save() }

    if (type != ProxyUtil.NONE) {
        Field(server, { server = it; save() }, if (type == ProxyUtil.WEB) "Server" else "Server (e.g. 0.0.0.0 or proxy.example.com)")
        if (type != ProxyUtil.WEB) Field(port, { port = it.filter(Char::isDigit).take(5); save() }, "Port", Modifier.fillMaxWidth(), number = true)
    }
    if (type == ProxyUtil.WEB) {
        Field(secret, { secret = it; save() }, "Secret")
        Text(ProxyUtil.WEB_NOTE, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    if (type == ProxyUtil.SOCKS5 || type == ProxyUtil.HTTP) {
        Field(user, { user = it; save() }, "Username (leave empty if none)")
        OutlinedTextField(
            value = pass, onValueChange = { pass = it; save() }, label = { Text("Password (leave empty if none)") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Password)
        )
        CheckRow("Show password", showPass) { showPass = it }
        CheckRow("Also use this proxy for normal direct-link downloads", forDirect) { forDirect = it; save() }
    }
    if (type == ProxyUtil.MTPROTO) {
        Field(secret, { secret = it; save() }, "Secret")
        Text(ProxyUtil.MTPROTO_NOTE, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        Btn("Open this proxy in Telegram", {
            val l = ProxyUtil.telegramLink(cfg())
            linkMsg = if (l == null) (err ?: "Fill in the proxy first.") else try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(l)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); ""
            } catch (e: Exception) { "Telegram is not installed." }
        }, enabled = err == null)
    }

    if (type != ProxyUtil.NONE && err != null) Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)

    if (type == ProxyUtil.SOCKS5 || type == ProxyUtil.HTTP) {
        Btn(if (testing) "Testing…" else "Test proxy", {
            val c = cfg()
            testing = true; testMsg = null
            scope.launch {
                testMsg = withContext(Dispatchers.IO) { ProxyUtil.test(c) }
                testing = false
            }
        }, primary = true, enabled = !testing && err == null)
    }
    testMsg?.let { (ok, msg) ->
        Text(msg, color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }

    Field(link, { link = it }, "Or paste a proxy link (socks5://user:pass@host:port, http://…, tg://socks…, t.me/proxy…)")
    Btn("Fill in from link", {
        val r = ProxyUtil.parseLink(link)
        val c = r.cfg
        if (c == null) linkMsg = r.error ?: "Invalid link."
        else {
            type = c.type; server = c.server; port = c.port.toString(); user = c.user; pass = c.password; secret = c.secret
            save(); link = ""
            linkMsg = "Filled in: ${ProxyUtil.describe(c)}"
        }
    })
    if (linkMsg.isNotEmpty()) Hint(linkMsg)
    Hint(ProxyUtil.describe(cfg()))
}
