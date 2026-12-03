package com.devicesync

import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ephemeral one-time LAN HTTP companion page for Android TV Personal Access Token onboarding.
 *
 * When a TV user opens "Use Personal Token", the TV serves a local webpage on a random secret path
 * (`http://<tv-ip>:<port>/<secret>#<mask-pad>`). The `#` fragment never leaves the phone browser in
 * the GET request; pure JS uses it to XOR-mask the token before POSTing back over Wi-Fi.
 */
internal class LocalTokenDropServer(
    private val deviceName: String,
    private val githubTokenUrl: String = GitHubAuth.patNewUrl(deviceName),
    private val fineGrainedTokenUrl: String = GitHubAuth.PAT_FINE_GRAINED_URL,
    private val manageTokensUrl: String = GitHubAuth.PAT_MANAGE_URL,
    private val hostProvider: () -> String? = { LanScan.localAddress() },
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val allowRemoteClients: Boolean = false,
    private val onValidateToken: (String) -> GitHubSync.AuthPollResult,
    private val onAccepted: ((GitHubSync.AuthPollResult.Authorized) -> Unit)? = null,
    private val onRejected: ((String) -> Unit)? = null,
) {

    companion object {
        const val DEFAULT_TTL_MS = 10 * 60_000L
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_BODY_BYTES = 8 * 1024
        private const val MAX_BAD_SECRET_ATTEMPTS = 8
        private const val MAX_FAILED_TOKEN_ATTEMPTS = 5
        private const val MASK_PAD_BYTES = 108 // 144 Base64url chars -> comfortably within QR v10 213-byte cap
        private const val SECRET_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
        private const val B64_URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        private val random = SecureRandom()

        fun generateSecret(length: Int = 10): String = buildString(length) {
            repeat(length) {
                append(SECRET_ALPHABET[random.nextInt(SECRET_ALPHABET.length)])
            }
        }

        internal fun encodeBase64Url(bytes: ByteArray): String {
            require(bytes.size % 3 == 0)
            val out = StringBuilder((bytes.size / 3) * 4)
            var i = 0
            while (i < bytes.size) {
                val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                    ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                    (bytes[i + 2].toInt() and 0xFF)
                out.append(B64_URL[(n ushr 18) and 0x3F])
                out.append(B64_URL[(n ushr 12) and 0x3F])
                out.append(B64_URL[(n ushr 6) and 0x3F])
                out.append(B64_URL[n and 0x3F])
                i += 3
            }
            return out.toString()
        }

        internal fun unmaskHex(cipherHex: String, pad: ByteArray): String? {
            if (cipherHex.isEmpty() || cipherHex.length % 2 != 0 || pad.isEmpty()) return null
            val out = ByteArray(cipherHex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(cipherHex[i * 2], 16)
                val lo = Character.digit(cipherHex[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                val b = ((hi shl 4) or lo) xor (pad[i % pad.size].toInt() and 0xFF)
                out[i] = b.toByte()
            }
            return out.toString(Charsets.UTF_8).trim()
        }

        /** Extracts `token` or decodes masked `cipher` from a form-urlencoded or JSON POST payload. */
        fun extractToken(contentType: String?, body: String, maskPad: ByteArray = ByteArray(0)): String {
            val lower = contentType?.lowercase().orEmpty()
            if ("application/json" in lower || body.trimStart().startsWith("{")) {
                val obj = GitHubJson.parseObject(body)
                val cipher = GitHubJson.str(obj, "cipher")?.trim()
                if (!cipher.isNullOrEmpty() && maskPad.isNotEmpty()) {
                    unmaskHex(cipher, maskPad)?.let { return it }
                }
                return GitHubJson.str(obj, "token")?.trim().orEmpty()
            }
            val form = body.split('&')
                .asSequence()
                .mapNotNull { pair ->
                    val eq = pair.indexOf('=')
                    if (eq <= 0) null
                    else SyncProtocol.urlDecode(pair.substring(0, eq)).trim() to
                        SyncProtocol.urlDecode(pair.substring(eq + 1))
                }
                .toMap()
            val cipher = form["cipher"]?.trim()
            if (!cipher.isNullOrEmpty() && maskPad.isNotEmpty()) {
                unmaskHex(cipher, maskPad)?.let { return it }
            }
            return form["token"]?.trim().orEmpty()
        }
    }

    private val running = AtomicBoolean(false)
    private val badSecretAttempts = ConcurrentHashMap<String, Int>()
    private val failedTokenAttempts = ConcurrentHashMap<String, Int>()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var maskPad: ByteArray = ByteArray(0)

    @Volatile
    var secret: String = ""
        private set

    @Volatile
    var dropUrl: String? = null
        private set

    @Volatile
    var expiresAtMs: Long = 0L
        private set

    val isRunning: Boolean get() = running.get()
    val port: Int get() = serverSocket?.localPort ?: 0

    /** Starts listening on an ephemeral port and returns the QR URL, or null if no LAN IP exists. */
    fun start(): String? {
        stop()
        val host = hostProvider()?.takeIf { it.isNotBlank() } ?: return null
        val bound = runCatching { ServerSocket(0) }.getOrNull() ?: return null

        val nextSecret = generateSecret()
        val nextPad = ByteArray(MASK_PAD_BYTES).also { random.nextBytes(it) }
        val url = "http://$host:${bound.localPort}/$nextSecret#${encodeBase64Url(nextPad)}"
        serverSocket = bound
        secret = nextSecret
        maskPad = nextPad
        dropUrl = url
        expiresAtMs = System.currentTimeMillis() + ttlMs
        running.set(true)

        acceptThread = Thread({ acceptLoop(bound) }, "DeviceSyncTokenDrop").apply {
            isDaemon = true
            start()
        }
        return url
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
        dropUrl = null
        maskPad = ByteArray(0)
        badSecretAttempts.clear()
        failedTokenAttempts.clear()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (_: Throwable) {
                break
            }
            Thread({ handle(client) }, "DeviceSyncTokenClient").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(client: Socket) {
        var stopAfterResponse = false
        var acceptedAuth: GitHubSync.AuthPollResult.Authorized? = null

        client.use { socket ->
            try {
                if (!allowRemoteClients && !SyncProtocol.isLocalClientAddress(socket.inetAddress)) {
                    writeAndFlush(socket, SyncProtocol.response(403, "text/plain", "LAN access only"))
                    return
                }
                socket.soTimeout = SOCKET_TIMEOUT_MS
                val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"
                val input = socket.getInputStream()
                val requestLine = SyncProtocol.readHttpLine(input) ?: return

                val headers = SyncProtocol.readHttpHeaders(input) ?: run {
                    writeAndFlush(socket, SyncProtocol.response(400, "text/plain", "Headers too large"))
                    return
                }

                val length = headers["content-length"]?.toLongOrNull() ?: 0L
                if (length < 0L || length > MAX_BODY_BYTES) {
                    writeAndFlush(socket, SyncProtocol.response(413, "text/plain", "Payload too large"))
                    return
                }

                val bodyBytes = if (length > 0L) SyncProtocol.readHttpBytes(input, length.toInt()) else ByteArray(0)
                val request = SyncProtocol.parseRequestLine(requestLine)
                val expectedPath = "/$secret"

                val response = when {
                    request == null -> SyncProtocol.response(400, "text/plain", "Bad request")
                    secret.isBlank() || !SyncProtocol.constantTimeEquals(request.path, expectedPath) -> {
                        val misses = badSecretAttempts.compute(remoteIp) { _, v -> (v ?: 0) + 1 } ?: 1
                        if (misses >= MAX_BAD_SECRET_ATTEMPTS) {
                            SyncProtocol.response(429, "text/plain", "Too many invalid requests")
                        } else {
                            SyncProtocol.response(404, "text/html", renderPage(
                                statusTitle = "Link not found",
                                error = "Scan the QR code again from DeviceSync on your TV.",
                                showForm = false,
                            ))
                        }
                    }
                    System.currentTimeMillis() > expiresAtMs -> {
                        stopAfterResponse = true
                        SyncProtocol.response(410, "text/html", renderPage(
                            statusTitle = "QR link expired",
                            error = "Close and reopen Personal Token on your TV to get a fresh QR code.",
                            showForm = false,
                        ))
                    }
                    request.method == "GET" -> SyncProtocol.response(200, "text/html", renderPage())
                    request.method == "POST" -> {
                        val priorFails = failedTokenAttempts.getOrDefault(remoteIp, 0)
                        if (priorFails >= MAX_FAILED_TOKEN_ATTEMPTS) {
                            stopAfterResponse = true
                            SyncProtocol.response(429, "text/html", renderPage(
                                statusTitle = "Too many attempts",
                                error = "Reopen Personal Token on your TV to generate a fresh link.",
                                showForm = false,
                            ))
                        } else {
                            val token = extractToken(headers["content-type"], bodyBytes.toString(Charsets.UTF_8), maskPad)
                            if (token.isBlank()) {
                                val nextFails = failedTokenAttempts.compute(remoteIp) { _, v -> (v ?: 0) + 1 } ?: 1
                                onRejected?.invoke("Empty token received from phone")
                                if (nextFails >= MAX_FAILED_TOKEN_ATTEMPTS) stopAfterResponse = true
                                SyncProtocol.response(400, "text/html", renderPage(
                                    error = "Paste your GitHub token before tapping Verify & Connect.",
                                    showForm = !stopAfterResponse,
                                ))
                            } else {
                                when (val auth = onValidateToken(token)) {
                                    is GitHubSync.AuthPollResult.Authorized -> {
                                        stopAfterResponse = true
                                        acceptedAuth = auth
                                        SyncProtocol.response(200, "text/html", renderSuccessPage(auth.username))
                                    }
                                    is GitHubSync.AuthPollResult.Failed -> {
                                        val nextFails = failedTokenAttempts.compute(remoteIp) { _, v -> (v ?: 0) + 1 } ?: 1
                                        onRejected?.invoke(auth.reason)
                                        if (nextFails >= MAX_FAILED_TOKEN_ATTEMPTS) {
                                            stopAfterResponse = true
                                            SyncProtocol.response(429, "text/html", renderPage(
                                                statusTitle = "Too many invalid tokens",
                                                error = "Reopen Personal Token on your TV for a fresh QR code.",
                                                showForm = false,
                                            ))
                                        } else {
                                            SyncProtocol.response(400, "text/html", renderPage(error = auth.reason))
                                        }
                                    }
                                    else -> {
                                        val nextFails = failedTokenAttempts.compute(remoteIp) { _, v -> (v ?: 0) + 1 } ?: 1
                                        onRejected?.invoke("Could not verify GitHub token.")
                                        if (nextFails >= MAX_FAILED_TOKEN_ATTEMPTS) stopAfterResponse = true
                                        SyncProtocol.response(400, "text/html", renderPage(
                                            error = "Could not verify GitHub token.",
                                            showForm = !stopAfterResponse,
                                        ))
                                    }
                                }
                            }
                        }
                    }
                    else -> SyncProtocol.response(405, "text/plain", "Method not allowed")
                }

                writeAndFlush(socket, response)
            } catch (_: Throwable) {
                // Ignore client socket disconnects so the companion server stays healthy.
            }
        }

        val auth = acceptedAuth
        if (auth != null) {
            stop()
            onAccepted?.invoke(auth)
        } else if (stopAfterResponse) {
            stop()
        }
    }

    private fun writeAndFlush(socket: Socket, payload: ByteArray) {
        socket.getOutputStream().apply {
            write(payload)
            flush()
        }
    }

    private fun renderSuccessPage(username: String): String {
        val safeUser = SyncProtocol.htmlEscape(username)
        val safeDev = SyncProtocol.htmlEscape(deviceName)
        return renderShell(
            """
            <div class="pill ok">CONNECTED</div>
            <h1>Signed in to GitHub</h1>
            <p class="muted"><b>$safeDev</b> is now connected as <b>@$safeUser</b>.</p>
            <div class="banner okbox">Your TV screen will update automatically. You can close this tab.</div>
            """.trimIndent()
        )
    }

    private fun renderPage(
        statusTitle: String = "Connect GitHub to $deviceName",
        error: String? = null,
        showForm: Boolean = true,
    ): String {
        val safeDev = SyncProtocol.htmlEscape(deviceName)
        val safeTitle = SyncProtocol.htmlEscape(statusTitle)
        val safeGitUrl = SyncProtocol.htmlEscape(githubTokenUrl)
        val safeFineUrl = SyncProtocol.htmlEscape(fineGrainedTokenUrl)
        val safeManageUrl = SyncProtocol.htmlEscape(manageTokensUrl)
        val safePath = SyncProtocol.htmlEscape("/$secret")
        val errorHtml = error?.let {
            """<div class="banner errbox">${SyncProtocol.htmlEscape(it)}</div>"""
        }.orEmpty()
        val formHtml = if (showForm) {
            """
            <div class="step">
              <div class="step-num">STEP 1 · PASTE SAVED TOKEN FOR $safeDev</div>
              <p class="hint" style="margin:0 0 10px">Already have a token saved? Reuse it across all your phones &amp; TVs.</p>
              <form method="post" action="$safePath" onsubmit="return sendTok(this);">
                <input type="hidden" id="cip" name="cipher" value="">
                <div class="row">
                  <input id="tok" name="token" type="password" placeholder="github_pat_... or ghp_..." autocomplete="off" autocapitalize="none" spellcheck="false" required autofocus>
                  <button type="button" class="eye" onclick="var i=document.getElementById('tok');var p=i.type==='password';i.type=p?'text':'password';this.textContent=p?'Hide':'Show';">Show</button>
                </div>
                <button id="go" class="btn primary" type="submit">Verify &amp; Connect TV</button>
              </form>
              <p class="hint">Only use QR Wi-Fi drop on a trusted home network. Do not submit tokens over public or hotel Wi-Fi.</p>
            </div>
            <div class="step">
              <div class="step-num">SAFER OPTION · SINGLE-REPO FINE-GRAINED TOKEN</div>
              <a class="btn secondary" href="$safeFineUrl" target="_blank" rel="noopener noreferrer">Create Fine-Grained Token (Recommended)</a>
              <div class="tip"><b>Least privilege:</b> Limit repository access strictly to <code>${SyncProtocol.htmlEscape(GitHubAuth.REPO_NAME)}</code> with <b>Contents: Read &amp; write</b> so the token cannot touch your other private repos.</div>
            </div>
            <div class="step">
              <div class="step-num">QUICK CLASSIC TOKEN · CREATE ONCE &amp; SAVE SAFELY</div>
              <a class="btn secondary" href="$safeGitUrl" target="_blank" rel="noopener noreferrer">Create Classic Token on GitHub (repo)</a>
              <div class="tip"><b>Tip:</b> Keep <b>repo</b> checked, tap <b>Generate token</b>, copy it, and <b>save it in Notes or a password manager</b> so you don't need to create new tokens for future devices.</div>
              <a class="linkrow" href="$safeManageUrl" target="_blank" rel="noopener noreferrer">Manage or regenerate existing tokens &rarr;</a>
            </div>
            <script>
            (function(){
              var k=location.hash?location.hash.slice(1):'';
              try{if(!k&&sessionStorage.getItem('ds_pad'))k=sessionStorage.getItem('ds_pad');if(k)sessionStorage.setItem('ds_pad',k);}catch(e){}
              window._dsPad=k;
            })();
            function decPad(s){
              var a='$B64_URL',out=[];
              if(!s||s.length%4!==0)return null;
              for(var i=0;i<s.length;i+=4){
                var c0=a.indexOf(s[i]),c1=a.indexOf(s[i+1]),c2=a.indexOf(s[i+2]),c3=a.indexOf(s[i+3]);
                if(c0<0||c1<0||c2<0||c3<0)return null;
                var n=(c0<<18)|(c1<<12)|(c2<<6)|c3;
                out.push((n>>16)&255,(n>>8)&255,n&255);
              }
              return out;
            }
            function sendTok(f){
              var b=document.getElementById('go'),t=document.getElementById('tok'),c=document.getElementById('cip');
              b.disabled=true;b.textContent='Checking token...';
              var p=decPad(window._dsPad);
              if(p&&p.length&&window.TextEncoder){
                var raw=new TextEncoder().encode(t.value),hex='';
                for(var i=0;i<raw.length;i++){var v=(raw[i]^p[i%p.length]).toString(16);hex+=(v.length<2?'0'+v:v);}
                c.value=hex;t.name='';
              }else{c.name='';}
              return true;
            }
            </script>
            """.trimIndent()
        } else {
            ""
        }

        return renderShell(
            """
            <div class="pill">DEVICESYNC · WI-FI DROP</div>
            <h1>$safeTitle</h1>
            <p class="muted">Paste an existing GitHub token or create a repo-scoped token safely from your phone and send it to your TV.</p>
            $errorHtml
            $formHtml
            """.trimIndent()
        )
    }

    private fun renderShell(inner: String): String = """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
          <title>DeviceSync · GitHub Setup</title>
          <style>
            *{box-sizing:border-box}
            body{margin:0;padding:18px;background:#090d12;color:#e6edf3;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;line-height:1.45}
            .wrap{max-width:460px;margin:12px auto;background:#111822;border:1px solid #233041;border-radius:18px;padding:20px}
            .pill{display:inline-block;padding:4px 10px;border-radius:999px;font-size:11px;font-weight:700;letter-spacing:.6px;background:#142336;color:#58a6ff;margin-bottom:10px}
            .pill.ok{background:#122a1e;color:#3fb950}
            h1{margin:0 0 6px;font-size:20px;line-height:1.25}
            p.muted{margin:0 0 14px;color:#8b9bb0;font-size:13.5px}
            .step{background:#17202c;border:1px solid #233041;border-radius:14px;padding:14px;margin-top:12px}
            .step-num{font-size:11px;font-weight:700;color:#8b9bb0;letter-spacing:.5px;margin-bottom:8px}
            .hint{margin:8px 0 0;color:#8b9bb0;font-size:12.5px}
            code{background:#090d12;padding:1px 5px;border-radius:5px;color:#e6edf3}
            .row{display:flex;gap:8px;margin-bottom:10px}
            input{flex:1;min-width:0;padding:12px;border-radius:12px;border:1px solid #2d3d52;background:#090d12;color:#e6edf3;font-size:14px;font-family:ui-monospace,SFMono-Regular,Menlo,monospace}
            input:focus{outline:none;border-color:#58a6ff}
            .eye{padding:0 12px;border-radius:12px;border:1px solid #2d3d52;background:#111822;color:#e6edf3;font-weight:600;font-size:12.5px;cursor:pointer}
            .btn{display:block;width:100%;padding:13px 16px;border-radius:12px;border:0;text-align:center;text-decoration:none;font-size:14.5px;font-weight:700;cursor:pointer}
            .primary{background:#58a6ff;color:#08111c}
            .primary:disabled{opacity:.55;cursor:wait}
            .secondary{background:#1d2836;color:#e6edf3;border:1px solid #2d3d52}
            .banner{padding:12px;border-radius:12px;font-size:13px;font-weight:600;margin-top:10px}
            .errbox{background:#3b161b;color:#ff7b72;border:1px solid #6b252c}
            .okbox{background:#122a1e;color:#3fb950;border:1px solid #24573c}
            .tip{background:#102218;border:1px solid #24573c;border-radius:11px;padding:10px 11px;margin-top:10px;color:#bfe8cb;font-size:12.5px}
            .linkrow{display:block;margin-top:10px;color:#58a6ff;font-size:12.5px;font-weight:600;text-decoration:none}
          </style>
        </head>
        <body><div class="wrap">$inner</div></body>
        </html>
    """.trimIndent()
}
