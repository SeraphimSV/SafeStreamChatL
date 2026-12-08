package com.example.safestreamchat.network

import android.os.SystemClock
import com.example.safestreamchat.security.SafeNetworkClient
import com.example.safestreamchat.security.SecurityGuards
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

class TwitchReadOnlyClient(
    channel: String,
    private val onMessage: (author: String, text: String, isInitial: Boolean) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private var webSocket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var watchdogJob: Job? = null
    private val cleanChannel = channel.lowercase()
    private val isManuallyStopped = AtomicBoolean(false)
    private var lastPongTimestamp = 0L
    @Volatile
    private var lastServerActivityMs = 0L
    private var reconnectDelayMs = 4000L

    fun start(scope: CoroutineScope) {
        stop()
        isManuallyStopped.set(false)
        reconnectDelayMs = 4000L
        connectInternal(scope)
    }

    private fun connectInternal(scope: CoroutineScope) {
        if (isManuallyStopped.get()) return

        if (SafeNetworkClient.requireActiveVpn && !SafeNetworkClient.isVpnConnected()) {
            onStatus("Ожидание включения VPN...")
            scheduleReconnect(scope)
            return
        }

        val request = Request.Builder()
            .url("wss://irc-ws.chat.twitch.tv:443")
            .build()
        lastServerActivityMs = SystemClock.elapsedRealtime()
        val ws = SafeNetworkClient.client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                lastServerActivityMs = SystemClock.elapsedRealtime()
                reconnectDelayMs = 4000L
                val anonNick = "justinfan${(10000..99999).random()}"
                ws.send("NICK $anonNick")
                ws.send("JOIN #$cleanChannel")
                onStatus("Twitch подключён: $cleanChannel")
                startWatchdog(scope, ws)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                ws.cancel()
            }

            override fun onMessage(ws: WebSocket, text: String) {
                lastServerActivityMs = SystemClock.elapsedRealtime()
                if (text.length > 8192) return

                text.split("\r\n").forEach { line ->
                    if (line.length > 2048) return@forEach

                    if (line.startsWith("PING")) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastPongTimestamp >= 5000L) {
                            lastPongTimestamp = now
                            ws.send("PONG :tmi.twitch.tv")
                        }
                        return@forEach
                    }

                    if (line.startsWith(":")) {
                        val spaceAfterPrefix = line.indexOf(' ')
                        if (spaceAfterPrefix > 1) {
                            val prefix = line.substring(1, spaceAfterPrefix)
                            val rest = line.substring(spaceAfterPrefix + 1)
                            val expectedCmd = "PRIVMSG #$cleanChannel :"

                            if (rest.startsWith(expectedCmd)) {
                                val rawNick = prefix.substringBefore("!")
                                var rawMsg = rest.substring(expectedCmd.length)
                                if (rawMsg.startsWith("\u0001ACTION ") && rawMsg.endsWith("\u0001")) {
                                    rawMsg = rawMsg.removePrefix("\u0001ACTION ").removeSuffix("\u0001")
                                }

                                val safeNick = SecurityGuards.cleanAuthorName(rawNick)
                                val safeMsg = SecurityGuards.cleanTwitchMessage(rawMsg)

                                if (safeNick.isNotEmpty() && safeMsg.isNotEmpty()) {
                                    onMessage(safeNick, safeMsg, false)
                                }
                            }
                        }
                    }
                }
            }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                watchdogJob?.cancel()
                scheduleReconnect(scope)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                watchdogJob?.cancel()
                if (!isManuallyStopped.get()) {
                    val msg = if (SafeNetworkClient.requireActiveVpn && !SafeNetworkClient.isVpnConnected()) {
                        "VPN отключён. Ожидание..."
                    } else {
                        "Переподключение к Twitch..."
                    }
                    onStatus(msg)
                    scheduleReconnect(scope)
                }
            }
        })

        if (isManuallyStopped.get()) {
            ws.cancel()
        } else {
            webSocket = ws
        }
    }

    private fun startWatchdog(scope: CoroutineScope, ws: WebSocket) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch(Dispatchers.IO) {
            while (isActive && !isManuallyStopped.get()) {
                delay(10_000L)
                if (SystemClock.elapsedRealtime() - lastServerActivityMs > 35_000L) {
                    ws.cancel()
                    break
                }
            }
        }
    }

    private fun scheduleReconnect(scope: CoroutineScope) {
        if (isManuallyStopped.get()) return
        reconnectJob?.cancel()
        val waitMs = reconnectDelayMs
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(15_000L)
        reconnectJob = scope.launch(Dispatchers.IO) {
            delay(waitMs)
            if (!isManuallyStopped.get() && isActive) {
                connectInternal(scope)
            }
        }
    }

    fun stop() {
        isManuallyStopped.set(true)
        watchdogJob?.cancel()
        watchdogJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        webSocket?.close(1000, "Stopped")
        webSocket?.cancel()
        webSocket = null
    }
}
class YoutubeInnerTubeClient(
    private val videoId: String,
    private val onMessage: (author: String, text: String, isInitial: Boolean) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private var job: Job? = null
    private val sessionSalt = SecureRandom().nextLong()
    private val fnvOffsetBasis = -3750763034362895579L
    private val fnvPrime = 1099511628211L

    private val seenLock = Any()
    private val seenMessageHashes = LinkedHashSet<Long>(2048)

    private val youtubeHost = listOf("www", "youtube", "com").joinToString(".")
    private val apiKeyRegex = Regex("\"INNERTUBE_API_KEY\"\\s*:\\s*\"(AIza[a-zA-Z0-9_-]{30,45})\"")
    private val clientVersionRegex = Regex("\"INNERTUBE_CLIENT_VERSION\"\\s*:\\s*\"([0-9.]{8,25})\"")
    private val visitorDataRegex = Regex("\"VISITOR_DATA\"\\s*:\\s*\"([a-zA-Z0-9_.~%=-]{10,150})\"")
    private val continuationRegex = Regex("\"continuation\"\\s*:\\s*\"([a-zA-Z0-9_+.~/=%\\\\-]{20,1200})\"")
    private val validContinuationRegex = Regex("^[a-zA-Z0-9_+.~/=%-]{20,1200}$")
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val consentCookie = "SOCS=CAI"

    private data class ChatSession(
        val innerTubeKey: String,
        val continuation: String,
        val clientVersion: String,
        val visitorData: String?
    )

    private fun decodeContinuation(raw: String): String {
        return raw.replace("\\u003d", "=").replace("\\u0026", "&")
    }

    private fun saltedIdHash64(id: String): Long {
        var hash = fnvOffsetBasis xor sessionSalt
        for (i in id.indices) {
            hash = hash xor id[i].code.toLong()
            hash *= fnvPrime
        }
        return hash
    }
    fun start(scope: CoroutineScope) {
        job?.cancel()
        job = scope.launch(Dispatchers.IO) {
            var hasEverConnected = false
            try {
                while (isActive) {
                    var isFirstPoll = true
                    if (SafeNetworkClient.requireActiveVpn && !SafeNetworkClient.isVpnConnected()) {
                        onStatus("Ожидание включения VPN...")
                        delay(4000L)
                        continue
                    }

                    if (!hasEverConnected) {
                        onStatus("Подключение к YouTube...")
                    }

                    val session = fetchPopoutChatSession(videoId)
                    if (session == null) {
                        if (!hasEverConnected) {
                            onStatus("Чат недоступен (проверьте эфир/VPN)...")
                        }
                        delay(5000L)
                        continue
                    }

                    var currentContinuation: String? = session.continuation
                    var consecutiveErrors = 0
                    val sessionStartTime = SystemClock.elapsedRealtime()
                    val maxSessionDurationMs = 45 * 60 * 1000L

                    while (isActive && currentContinuation != null) {
                        if (SystemClock.elapsedRealtime() - sessionStartTime > maxSessionDurationMs) {
                            break
                        }

                        val result = pollInnerTube(
                            session = session,
                            continuation = currentContinuation,
                            isInitialFetch = isFirstPoll
                        )

                        if (result.success && result.nextContinuation != null) {
                            if (!hasEverConnected) {
                                onStatus("YouTube чат подключён")
                                hasEverConnected = true
                            }
                            isFirstPoll = false
                            consecutiveErrors = 0
                            currentContinuation = result.nextContinuation
                            delay(result.timeoutMs.coerceIn(1200L, 2800L))
                        } else {
                            consecutiveErrors++
                            if (consecutiveErrors >= 3) {
                                break
                            }
                            delay(2500L)
                        }
                    }
                }
            } catch (_: CancellationException) {
            } catch (_: Exception) {
                onStatus("Ошибка модуля YouTube")
            }
        }
    }
    private fun readBodySafely(body: ResponseBody?, maxBytes: Long): String? {
        val source = body?.source() ?: return null
        val sb = StringBuilder()
        val chunkSize = 16_384L
        var totalRead = 0L
        while (!source.exhausted()) {
            source.request(chunkSize)
            val toRead = minOf(source.buffer.size, chunkSize)
            if (toRead <= 0) break
            totalRead += toRead
            if (totalRead > maxBytes) return null
            sb.append(source.readUtf8(toRead))
        }
        return sb.toString()
    }

    private fun fetchPopoutChatSession(vid: String): ChatSession? {
        if (!Regex("^[a-zA-Z0-9_-]{3,45}$").matches(vid)) return null
        return try {
            val url = HttpUrl.Builder()
                .scheme("https")
                .host(youtubeHost)
                .addPathSegment("live_chat")
                .addQueryParameter("v", vid)
                .addQueryParameter("is_popout", "1")
                .build()

            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Cookie", consentCookie)
                .get()
                .build()

            SafeNetworkClient.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = readBodySafely(resp.body, 3_145_728L) ?: return null

                val foundKey = apiKeyRegex.find(body)?.groupValues?.getOrNull(1) ?: return null
                val foundVersion = clientVersionRegex.find(body)?.groupValues?.getOrNull(1) ?: "2.20261201.01.00"
                val foundVisitor = visitorDataRegex.find(body)?.groupValues?.getOrNull(1)

                val chatPos = body.indexOf("liveChatRenderer").coerceAtLeast(0)
                val searchSlice = body.substring(chatPos)
                val rawCont = continuationRegex.find(searchSlice)?.groupValues?.getOrNull(1) ?: return null
                val foundCont = decodeContinuation(rawCont)
                if (!validContinuationRegex.matches(foundCont)) return null

                ChatSession(foundKey, foundCont, foundVersion, foundVisitor)
            }
        } catch (_: Exception) {
            null
        }
    }
    private data class InnerTubeResult(
        val success: Boolean,
        val nextContinuation: String?,
        val timeoutMs: Long
    )

    private fun pollInnerTube(
        session: ChatSession,
        continuation: String,
        isInitialFetch: Boolean
    ): InnerTubeResult {
        return try {
            val youtubeOrigin = "https://$youtubeHost"
            val url = HttpUrl.Builder()
                .scheme("https")
                .host(youtubeHost)
                .addPathSegments("youtubei/v1/live_chat/get_live_chat")
                .addQueryParameter("key", session.innerTubeKey)
                .build()

            val payload = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB")
                        put("clientVersion", session.clientVersion)
                        put("hl", "en")
                        put("gl", "US")
                    })
                })
                put("continuation", continuation)
            }.toString()

            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36")
                .header("Origin", youtubeOrigin)
                .header("Referer", "$youtubeOrigin/live_chat?v=$videoId&is_popout=1")
                .header("X-YouTube-Client-Name", "1")
                .header("X-YouTube-Client-Version", session.clientVersion)
                .header("Cookie", consentCookie)

            if (!session.visitorData.isNullOrEmpty()) {
                reqBuilder.header("X-Goog-Visitor-Id", session.visitorData)
            }

            val req = reqBuilder.post(payload.toRequestBody(jsonMediaType)).build()
            SafeNetworkClient.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return InnerTubeResult(false, null, 2500L)
                val body = readBodySafely(resp.body, 2_097_152L) ?: return InnerTubeResult(false, null, 2500L)

                val json = JSONObject(body)
                val chatCont = json.optJSONObject("continuationContents")
                    ?.optJSONObject("liveChatContinuation")
                    ?: return InnerTubeResult(false, null, 2500L)

                var nextCont: String? = null
                var timeoutMs = 2000L
                val continuations = chatCont.optJSONArray("continuations")
                if (continuations != null && continuations.length() > 0) {
                    val firstCont = continuations.getJSONObject(0)
                    val invData = firstCont.optJSONObject("invalidationContinuationData")
                        ?: firstCont.optJSONObject("timedContinuationData")
                        ?: firstCont.optJSONObject("reloadContinuationData")
                        ?: firstCont.optJSONObject("liveChatReplayContinuationData")
                    if (invData != null) {
                        val candidate = decodeContinuation(invData.optString("continuation", ""))
                        if (validContinuationRegex.matches(candidate)) {
                            nextCont = candidate
                        }
                        timeoutMs = invData.optLong("timeoutMs", 2000L)
                    }
                }
                val actions = chatCont.optJSONArray("actions")
                if (actions != null) {
                    val flatActions = ArrayList<JSONObject>(actions.length())
                    for (i in 0 until minOf(actions.length(), 100)) {
                        val rawAction = actions.getJSONObject(i)
                        val replayActions = rawAction.optJSONObject("replayChatItemAction")?.optJSONArray("actions")
                        if (replayActions != null) {
                            for (j in 0 until minOf(replayActions.length(), 20)) {
                                flatActions.add(replayActions.getJSONObject(j))
                            }
                        } else {
                            flatActions.add(rawAction)
                        }
                    }

                    val startIdx = if (isInitialFetch && flatActions.size > 2) flatActions.size - 2 else 0
                    for (i in flatActions.indices) {
                        val itemObj = flatActions[i].optJSONObject("addChatItemAction")?.optJSONObject("item")
                            ?: continue

                        val renderer = itemObj.optJSONObject("liveChatTextMessageRenderer")
                            ?: itemObj.optJSONObject("liveChatPaidMessageRenderer")
                            ?: itemObj.optJSONObject("liveChatMembershipItemRenderer")
                            ?: continue

                        val msgId = renderer.optString("id", "")
                        if (msgId.isEmpty() || msgId.length > 150) continue

                        val msgHash = saltedIdHash64(msgId)
                        val isNew = synchronized(seenLock) {
                            if (msgHash in seenMessageHashes) {
                                false
                            } else {
                                if (seenMessageHashes.size >= 2000) {
                                    val oldest = seenMessageHashes.first()
                                    seenMessageHashes.remove(oldest)
                                }
                                seenMessageHashes.add(msgHash)
                                true
                            }
                        }
                        if (!isNew || i < startIdx) continue

                        val authorObj = renderer.optJSONObject("authorName")
                        val rawAuthor = authorObj?.optString("simpleText", "")?.ifEmpty {
                            authorObj.optJSONArray("runs")?.optJSONObject(0)?.optString("text", "") ?: ""
                        } ?: ""

                        val runs = renderer.optJSONObject("message")?.optJSONArray("runs")
                            ?: renderer.optJSONObject("headerSubtext")?.optJSONArray("runs")
                            ?: continue

                        val textBuilder = StringBuilder()
                        val maxRuns = minOf(runs.length(), 30)
                        for (r in 0 until maxRuns) {
                            val runObj = runs.getJSONObject(r)
                            if (runObj.has("text")) {
                                textBuilder.append(runObj.optString("text", ""))
                            } else if (runObj.has("emoji")) {
                                val shortcuts = runObj.optJSONObject("emoji")?.optJSONArray("shortcuts")
                                if (shortcuts != null && shortcuts.length() > 0) {
                                    textBuilder.append(shortcuts.optString(0, ""))
                                }
                            }
                            if (textBuilder.length >= 250) break
                        }

                        val safeAuthor = SecurityGuards.cleanAuthorName(rawAuthor)
                        val safeText = SecurityGuards.cleanYoutubeMessage(textBuilder.toString())

                        if (safeAuthor.isNotEmpty() && safeText.isNotEmpty()) {
                            onMessage(safeAuthor, safeText, isInitialFetch)
                        }
                    }
                }

                InnerTubeResult(true, nextCont, timeoutMs)
            }
        } catch (_: Exception) {
            InnerTubeResult(false, null, 2500L)
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        synchronized(seenLock) {
            seenMessageHashes.clear()
        }
    }
}