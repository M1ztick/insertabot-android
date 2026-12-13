package org.mistykmedia.insertabot.ui.chat

import android.annotation.SuppressLint
import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.mistykmedia.insertabot.data.AppPreferences
import org.mistykmedia.insertabot.data.ChatMessage
import org.mistykmedia.insertabot.data.ChatRole
import org.mistykmedia.insertabot.data.ContentPart
import org.mistykmedia.insertabot.data.McpServer
import org.mistykmedia.insertabot.data.AccessToken
import org.mistykmedia.insertabot.data.ConversationSummary
import org.mistykmedia.insertabot.network.ConversationsApi
import org.mistykmedia.insertabot.network.InsertaBotApi
import org.mistykmedia.insertabot.network.ConversationsError
import org.mistykmedia.insertabot.network.AgentWebSocket
import org.mistykmedia.insertabot.network.Credentials
import org.mistykmedia.insertabot.ui.JPEG_MEDIA_TYPE
import java.util.UUID

/** Connection parameters that require reopening the socket when they change. */
private data class Endpoint(
    val workerUrl: String,
    val credentials: Credentials
) {
    /**
     * Same Worker, same account: a reconnect here is the same conversation
     * list, so the transcript stays on screen. A refreshed sign-in for the
     * same email counts — only a different account or Worker clears it.
     */
    fun sameAccountAs(other: Endpoint?): Boolean =
        other != null && workerUrl == other.workerUrl &&
            credentials.identityKey == other.credentials.identityKey
}

class ChatViewModel(application: Application) : AndroidViewModel(application) {

    sealed interface Connection {
        /** No Worker URL saved yet. */
        data object Unconfigured : Connection
        data object Connecting : Connection
        data object Connected : Connection

        /** Retries exhausted — [reconnect] is the way back. */
        data class Disconnected(val reason: String?) : Connection

        /**
         * Nothing to authenticate with, or the sign-in ran out. Retrying
         * cannot fix this; signing in again can. [expired] tells the two
         * apart so the prompt can say which.
         */
        data class SignInRequired(val expired: Boolean) : Connection
    }

    private companion object {
        const val MAX_RETRIES = 5
        const val INITIAL_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 30_000L

        /** Longest a streamed token waits before it is drawn; about three frames. */
        const val STREAM_FLUSH_MS = 50L
    }

    private val prefs = AppPreferences(application)
    private val transport = AgentWebSocket()
    private val connectivity = application.getSystemService(ConnectivityManager::class.java)

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages = _messages.asStateFlow()

    private val _connection = MutableStateFlow<Connection>(Connection.Unconfigured)
    val connection = _connection.asStateFlow()

    /**
     * MCP servers as last reported by the agent. The agent is authoritative:
     * this is replaced wholesale on every `cf_agent_mcp_servers` frame rather
     * than edited locally, so a failed connection upstream is visible here.
     */
    private val _mcpServers = MutableStateFlow<List<McpServer>>(emptyList())
    val mcpServers = _mcpServers.asStateFlow()

    /**
     * True when the Worker keeps tools on the account, so one added here is
     * attached to every conversation, on the web too. Read from `/health`
     * each time the socket opens; false until then and on older Workers.
     */
    private val _accountTools = MutableStateFlow(false)
    val accountTools = _accountTools.asStateFlow()
    private val workerApi = InsertaBotApi()

    /** In flight while an addServer/removeServer RPC is outstanding. */
    private val _serverBusy = MutableStateFlow(false)
    val serverBusy = _serverBusy.asStateFlow()

    /** Failure text from the last server RPC, cleared when the next one starts. */
    private val _serverError = MutableStateFlow<String?>(null)
    val serverError = _serverError.asStateFlow()

    /** True from sending a turn until the agent finishes streaming its reply. */
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    /**
     * What the agent is doing while it is not visibly writing: thinking, or
     * using a named tool. Null when idle or while text is streaming.
     */
    private val activityTracker = TurnActivityTracker()
    private val _activity = MutableStateFlow<TurnActivity?>(null)
    val activity = _activity.asStateFlow()

    private fun publishActivity() {
        _activity.value = activityTracker.current
    }

    /**
     * The conversation list, shared with the web app: both sign in with the
     * same email, so the Worker files both clients' threads under one owner.
     */
    data class HistoryState(
        val items: List<ConversationSummary> = emptyList(),
        val nextCursor: String? = null,
        val loading: Boolean = false,
        /** At least one load has finished, so an empty [items] means "none yet". */
        val loaded: Boolean = false,
        val error: String? = null,
        /** The Worker has no conversation index; the list is not offered. */
        val unavailable: Boolean = false
    )

    private val conversationsApi = ConversationsApi()
    private val _history = MutableStateFlow(HistoryState())
    val history = _history.asStateFlow()
    private var historyJob: Job? = null

    /** The conversation the socket is pointed at, so the list can mark it. */
    private val _conversationId = MutableStateFlow<String?>(null)
    val conversationId = _conversationId.asStateFlow()

    /**
     * A base64 data URI currently staged to be sent with the next message.
     * Cleared after a successful send so one image is tied to one turn.
     */
    private val _pendingImage = MutableStateFlow<String?>(null)
    val pendingImage = _pendingImage.asStateFlow()

    private var session: Job? = null
    private var endpoint: Endpoint? = null

    /** Id of the assistant message currently being streamed into, if any. */
    private var streamingId: String? = null

    /**
     * The streaming message's full text so far, accumulated here and committed
     * to [messages] in [STREAM_FLUSH_MS] batches. Every byte still lands —
     * [flushPending] runs before any code reads the message — but the list copy
     * and Markdown re-parse happen at a bounded rate instead of per token.
     */
    private val pendingDelta = StringBuilder()

    /** Scheduled but not yet run batched commit, if any. */
    private var flushJob: Job? = null

    /** Id of the turn in flight — what a cancel has to be addressed to. */
    private var activeRequestId: String? = null

    /**
     * A reply that was still streaming when its socket went away, left on
     * screen as a partial. Consumed by a resume offer (see [withoutInterrupted]);
     * forgotten once anything else settles what the transcript holds.
     */
    private var interruptedId: String? = null
    /** The turn whose error already got a note, so its `finish` does not add a second one. */
    private var erroredRequestId: String? = null

    /**
     * True while the streaming message is filed under a placeholder id: a
     * resumed reply this view model never saw the start of (the app was
     * restarted mid-reply). The replayed `start` chunk supplies the real one.
     */
    private var provisionalStreamId = false

    /**
     * The turn the reader stopped. Its frames are dropped from here on: chunks
     * already in flight when the cancel lands would otherwise keep appending to
     * a message that has been closed off, and a resume offer for it would put
     * the composer back into busy after the socket blips.
     */
    private var cancelledRequestId: String? = null

    /** The default network the socket was last opened over. Main thread only. */
    private var lastNetwork: Network? = null

    /**
     * Resume once the network comes back, or moves.
     *
     * Doze and network handoffs fail DNS while the radio is still returning, so
     * the retry budget is spent against a dead link and the socket stays down
     * for good — the reader comes back to an app that quietly stopped working
     * and has to find the Reconnect link. Retrying on the signal that actually
     * matters makes that recovery invisible instead.
     *
     * A *different* default network (Wi-Fi to mobile, a VPN reconnecting)
     * means the open socket is bound to a route that no longer exists. It
     * fails silently until a keepalive notices, so reconnect right away rather
     * than wait out the ping timeout.
     */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            viewModelScope.launch {
                val switched = lastNetwork != null && lastNetwork != network
                lastNetwork = network
                val current = _connection.value
                // A sign-in problem is not a network problem; a new route won't fix it.
                val waiting = current is Connection.Unconfigured || current is Connection.SignInRequired
                if (current is Connection.Disconnected || (switched && !waiting)) {
                    endpoint?.let { open(it) }
                }
            }
        }
    }

    init {
        viewModelScope.launch {
            prefs.settings
                .map {
                    Endpoint(
                        it.workerUrl,
                        Credentials(
                            bearerToken = it.bearerToken,
                            cfAccessClientId = it.cfAccessClientId,
                            cfAccessClientSecret = it.cfAccessClientSecret,
                            accessToken = it.accessToken,
                            accessBinding = it.accessBinding
                        )
                    )
                }
                .distinctUntilChanged()
                .collect { open(it) }
        }
        viewModelScope.launch {
            // The lane is agent state, not a connection parameter: push it over
            // RPC instead of reopening the socket.
            prefs.settings.map { it.modelLane }.distinctUntilChanged().collect { lane ->
                if (transport.isOpen) transport.setModelLane(lane)
            }
        }
        runCatching { connectivity?.registerDefaultNetworkCallback(networkCallback) }
    }

    /** Stage a base64 image data URI to be sent with the next message. */
    fun attachImage(base64DataUri: String) {
        _pendingImage.value = base64DataUri
    }

    /** Discard the staged image without sending it. */
    fun clearPendingImage() {
        _pendingImage.value = null
    }

    /**
     * Send one turn. Returns false when the send was refused — busy, empty, or
     * no open socket — so the caller can keep what the reader typed rather
     * than discarding a draft the Worker never received.
     */
    fun submit(text: String): Boolean {
        val trimmed = text.trim()
        if ((trimmed.isEmpty() && _pendingImage.value == null) || _busy.value) return false

        // Order mirrors public/index.js in the Worker repo: text first, then files.
        val parts = buildList {
            if (trimmed.isNotEmpty()) {
                add(ContentPart.Text(trimmed))
            }
            _pendingImage.value?.let { uri ->
                add(ContentPart.File(url = uri, mediaType = JPEG_MEDIA_TYPE, filename = "image.jpg"))
            }
        }

        val user = ChatMessage(
            id = UUID.randomUUID().toString(),
            role = ChatRole.USER,
            // The attachment is rendered from contentParts, so the text carries
            // only what was typed — an "[Image]" prefix here would also have to
            // be stripped back out before the turn went on the wire.
            text = trimmed,
            contentParts = parts
        )
        val history = _messages.value + user
        _messages.value = history
        _pendingImage.value = null

        return send(history)
    }

    /**
     * Reissue the last turn.
     *
     * The reply being replaced is dropped along with any error card above it,
     * so a failed or unhelpful answer is retried in place rather than appended
     * to — the agent replays the whole history each turn, and keeping the dead
     * reply would feed it back as context for its own replacement.
     */
    fun retry() {
        if (_busy.value) return
        val history = truncateForRetry(_messages.value) ?: return
        _messages.value = history
        send(history)
    }

    /** True when there is a user turn to reissue and nothing in flight. */
    val canRetry = messages.map { !it.isEmpty() && truncateForRetry(it) != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private fun send(history: List<ChatMessage>): Boolean {
        val requestId = transport.sendChat(history)
        if (requestId == null) {
            _messages.value = _messages.value + ChatMessage(
                id = UUID.randomUUID().toString(),
                role = ChatRole.SYSTEM,
                text = "Not connected to the Worker. Check the URL in Settings, then reconnect.",
                error = true
            )
            return false
        }
        activeRequestId = requestId
        cancelledRequestId = null
        // A new turn supersedes whatever was cut off before it.
        interruptedId = null
        _busy.value = true
        activityTracker.turnStarted()
        publishActivity()
        return true
    }

    /**
     * Abandon the turn in flight — the model has gone after the wrong thing and
     * the reader wants the composer back.
     *
     * Nothing is awaited: a cancelled turn ends in silence rather than a
     * `finish` frame, so this closes the stream out locally and hands the input
     * back immediately.
     */
    fun stop() {
        if (!_busy.value) return
        // Queued tokens are part of what the reader saw arriving; publish them
        // before deciding whether anything was streamed at all.
        flushPending()
        activeRequestId?.let { requestId ->
            transport.cancelChat(requestId)
            cancelledRequestId = requestId
        }
        val streamed = streamingId?.let { id -> _messages.value.firstOrNull { it.id == id } }
        when {
            // Stopped before the first token: an empty card is worse than no
            // card, and the turn is fully described by the user message above it.
            streamed != null && streamed.text.isBlank() ->
                _messages.value = _messages.value.filterNot { it.id == streamed.id }

            streamed != null -> appendNote("Stopped")
        }
        finishStream()
    }

    /** Manual retry after the backoff gave up. */
    fun reconnect() {
        endpoint?.let { open(it) }
    }

    /**
     * The app is back in front of the reader.
     *
     * The backoff gives up after a handful of attempts, and a phone that was
     * dozing spends them against a radio that is still asleep. Without this the
     * reader comes back to a dead connection on an unchanged network, where
     * nothing else would ever prompt a retry.
     */
    fun onForeground() {
        if (_connection.value is Connection.Disconnected) reconnect()
    }

    /** Rotates the instance id, which is a new Durable Object and a new thread. */
    fun newConversation() {
        viewModelScope.launch { startFreshConversation() }
    }

    private suspend fun startFreshConversation() {
        _conversationId.value = prefs.resetInstanceId()
        endpoint?.let { open(it, freshThread = true) } ?: run {
            finishStream()
            _messages.value = emptyList()
            _pendingImage.value = null
        }
    }

    /**
     * Switch to an existing conversation, from this phone or the web. The
     * agent sends its transcript (and reports its tools) once connected, so
     * nothing is fetched here beyond pointing the socket at it.
     */
    fun openConversation(id: String) {
        if (id == _conversationId.value) return
        viewModelScope.launch {
            if (!prefs.setInstanceId(id)) return@launch
            _conversationId.value = id
            endpoint?.let { open(it, freshThread = true) }
        }
    }

    /** Reload the list from the top. Called whenever the list is opened. */
    fun refreshHistory() = loadHistory(cursor = null)

    fun loadMoreHistory() {
        val state = _history.value
        if (!state.loading) state.nextCursor?.let { loadHistory(it) }
    }

    private fun loadHistory(cursor: String?) {
        val target = endpoint
        if (target == null || target.credentials.isEmpty) {
            _history.value = HistoryState(loaded = true, error = "Sign in to see your conversations.")
            return
        }
        historyJob?.cancel()
        _history.value = _history.value.copy(loading = true, error = null)
        historyJob = viewModelScope.launch {
            conversationsApi.list(target.workerUrl, target.credentials, cursor)
                .onSuccess { page ->
                    val items = if (cursor == null) page.conversations
                    else (_history.value.items + page.conversations).distinctBy { it.id }
                    _history.value = HistoryState(items = items, nextCursor = page.nextCursor, loaded = true)
                }
                .onFailure { failure ->
                    _history.value = _history.value.copy(
                        loading = false,
                        loaded = true,
                        error = failure.message,
                        unavailable = failure is ConversationsError.Unavailable
                    )
                }
        }
    }

    /**
     * "Delete all my data": every conversation this account owns, on every
     * device. Moves off the current thread first so the socket isn't attached
     * to a Durable Object being destroyed. [onResult] gets how many went.
     */
    fun deleteAllConversations(onResult: (Result<Int>) -> Unit) {
        val target = endpoint
        if (target == null || target.credentials.isEmpty) {
            onResult(Result.failure(ConversationsError.SignInRequired()))
            return
        }
        viewModelScope.launch {
            startFreshConversation()
            val result = conversationsApi.deleteAll(target.workerUrl, target.credentials)
            if (result.isSuccess) _history.value = HistoryState(loaded = true)
            onResult(result)
        }
    }

    /** Rename on the Worker, so the web app's list shows the new title too. */
    fun renameConversation(id: String, title: String, onResult: (Boolean) -> Unit = {}) {
        val target = endpoint ?: return onResult(false)
        viewModelScope.launch {
            conversationsApi.rename(target.workerUrl, target.credentials, id, title.trim())
                .onSuccess { updated ->
                    _history.value = _history.value.copy(
                        items = _history.value.items.map { if (it.id == id) updated else it },
                        error = null
                    )
                    onResult(true)
                }
                .onFailure { failure ->
                    _history.value = _history.value.copy(error = failure.message)
                    onResult(false)
                }
        }
    }

    /**
     * Delete a conversation and its messages on the Worker, for every client.
     * If it is the one open here, move to a fresh thread first: the socket
     * should not be attached to a Durable Object that is being destroyed.
     */
    fun deleteConversation(id: String) {
        val target = endpoint ?: return
        viewModelScope.launch {
            if (id == _conversationId.value) startFreshConversation()
            conversationsApi.delete(target.workerUrl, target.credentials, id)
                .onSuccess {
                    _history.value = _history.value.copy(
                        items = _history.value.items.filterNot { it.id == id },
                        error = null
                    )
                }
                .onFailure { failure ->
                    if (failure is ConversationsError.NotFound) {
                        _history.value = _history.value.copy(items = _history.value.items.filterNot { it.id == id })
                    } else {
                        _history.value = _history.value.copy(error = failure.message)
                    }
                }
        }
    }

    /**
     * (Re)open the agent socket for [target].
     *
     * A reconnect to the same endpoint and thread keeps the transcript on
     * screen: the agent re-sends the full history once connected anyway, and
     * clearing it first flashed the empty state over the whole conversation on
     * every network blip. Only a different endpoint or [freshThread] wipes it.
     */
    private fun open(target: Endpoint, freshThread: Boolean = false) {
        val sameThread = !freshThread && target.sameAccountAs(endpoint)
        endpoint = target
        session?.cancel()
        // Whatever was streaming is over: its socket is gone.
        interruptStream()
        cancelledRequestId = null

        if (!sameThread) {
            interruptedId = null
            _messages.value = emptyList()
            // Servers belong to the agent we were talking to; a new endpoint
            // reports its own set once connected.
            _mcpServers.value = emptyList()
            _accountTools.value = false
            _pendingImage.value = null
        }

        if (target.workerUrl.isBlank()) {
            _connection.value = Connection.Unconfigured
            return
        }

        // No point dialling out to be turned away: say what is needed instead.
        val credentials = target.credentials
        if (credentials.isEmpty) {
            _connection.value = Connection.SignInRequired(expired = false)
            return
        }
        if (credentials.hasSession &&
            AccessToken.parse(credentials.accessToken)?.isExpired(System.currentTimeMillis() / 1000) == true
        ) {
            _connection.value = Connection.SignInRequired(expired = true)
            return
        }

        session = viewModelScope.launch {
            var attempt = 0
            var backoff = INITIAL_RETRY_MS
            var lastError: String? = null
            var rejected = false

            while (isActive && attempt < MAX_RETRIES) {
                _connection.value = Connection.Connecting
                try {
                    val instanceId = prefs.ensureInstanceId()
                    _conversationId.value = instanceId
                    transport.connect(
                        workerUrl = target.workerUrl,
                        instanceId = instanceId,
                        credentials = credentials
                    ).collect { event ->
                        if (event is AgentWebSocket.Event.AuthRejected) {
                            rejected = true
                            return@collect
                        }
                        if (event is AgentWebSocket.Event.Open) {
                            attempt = 0
                            backoff = INITIAL_RETRY_MS
                            lastError = null
                        }
                        if (event is AgentWebSocket.Event.Failure) lastError = event.message
                        handle(event)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    lastError = failure.message ?: "Connection failed"
                }

                if (!isActive) return@launch
                // The socket dropped mid-stream; nothing more is coming for it.
                interruptStream()
                if (rejected) {
                    // A session that Access refuses has expired or been revoked;
                    // a service token that it refuses is wrong. Either way the
                    // next attempt would fail identically.
                    _connection.value = Connection.SignInRequired(expired = credentials.hasSession)
                    return@launch
                }
                attempt++
                if (attempt >= MAX_RETRIES) break
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(MAX_RETRY_MS)
            }
            _connection.value = Connection.Disconnected(lastError)
        }
    }

    private fun handle(event: AgentWebSocket.Event) {
        cancelledRequestId?.let { if (event.requestIdOrNull() == it) return }
        when (event) {
            is AgentWebSocket.Event.Open -> {
                _connection.value = Connection.Connected
                endpoint?.let { target ->
                    viewModelScope.launch {
                        workerApi.features(target.workerUrl, target.credentials)
                            ?.let { _accountTools.value = it.accountTools }
                    }
                }
                // Re-assert the saved lane: agent state lives in the Durable
                // Object and may have hibernated or been reset. Launched, not
                // awaited — this handler is the only reader of the socket's
                // frames, and suspending it on the RPC reply held up history
                // and stream frames for as long as the agent took to answer.
                viewModelScope.launch {
                    transport.setModelLane(prefs.settings.first().modelLane)
                }
            }

            // The retry loop is about to reconnect, so this is a blip rather
            // than an outage. Disconnected is reserved for when it gives up;
            // reporting it on every drop flashed an error over the chat.
            is AgentWebSocket.Event.Closed,
            is AgentWebSocket.Event.Failure -> _connection.value = Connection.Connecting

            is AgentWebSocket.Event.StreamStart -> {
                val placeholder = streamingId
                if (placeholder != null && provisionalStreamId) {
                    // Nothing has been published under the placeholder yet
                    // that the id change could strand: flushPending reads
                    // streamingId when it runs.
                    _messages.value = rekeyed(_messages.value, placeholder, event.messageId)
                    streamingId = event.messageId
                    provisionalStreamId = false
                } else {
                    startStream(event.messageId)
                }
            }
            is AgentWebSocket.Event.TextDelta -> {
                if (streamingId == null) startStream(event.requestId)
                appendToStream(event.delta)
                activityTracker.text()
                publishActivity()
            }

            is AgentWebSocket.Event.Thinking -> {
                activityTracker.reasoning()
                publishActivity()
            }

            is AgentWebSocket.Event.ToolCall -> {
                activityTracker.toolStarted(
                    event.toolCallId.ifBlank { event.toolName },
                    describeTool(event.toolName, _mcpServers.value)
                )
                publishActivity()
            }

            is AgentWebSocket.Event.ToolDone -> {
                activityTracker.toolEnded(event.toolCallId)
                publishActivity()
            }

            // A failed tool call is one step of the turn, not its end: the
            // model is told about the failure and carries on (retries, tries
            // another tool, or explains). Finishing the stream here dropped
            // the composer out of busy while the reply was still coming, and
            // the rest of it then landed in a second, separate bubble.
            is AgentWebSocket.Event.ToolFailed -> {
                if (streamingId == null) startStream(event.requestId)
                val label = describeTool(event.toolName, _mcpServers.value)
                appendNote("${label.text.removePrefix("Using ")} failed: ${event.error}")
                activityTracker.toolEnded(event.toolCallId.ifBlank { event.toolName })
                publishActivity()
            }

            is AgentWebSocket.Event.StreamError -> {
                if (streamingId == null) startStream(event.requestId)
                appendNote("Error: ${event.error}")
                erroredRequestId = event.requestId
                finishStream()
            }

            is AgentWebSocket.Event.StreamFinish -> {
                // Say why a turn ended early. Before this, a turn cut off at the
                // step or length limit looked exactly like a finished answer.
                if (event.finishReason != null && event.requestId != erroredRequestId) {
                    flushPending()
                    val streamed = streamingId?.let { id -> _messages.value.firstOrNull { it.id == id } }
                    val hadReply = streamed?.contentParts.orEmpty()
                        .any { it is ContentPart.Text && it.text.isNotBlank() }
                    finishNote(event.finishReason, hadReply)?.let { note ->
                        if (streamingId == null) startStream(event.requestId)
                        appendNote(note)
                    }
                }
                finishStream()
            }

            // The agent owns the history; only trust it between streams.
            is AgentWebSocket.Event.History ->
                if (streamingId == null && event.messages.isNotEmpty()) {
                    _messages.value = event.messages
                    // The agent's copy stands in for any partial left here.
                    interruptedId = null
                }

            is AgentWebSocket.Event.McpServers -> _mcpServers.value = event.servers

            // A reply that was in flight when the socket dropped is being
            // replayed. Re-enter the streaming state so the chunks land in a
            // message instead of arriving with nothing to append to.
            //
            // The replay starts at the reply's first chunk, so the partial
            // already on screen is replaced, not continued: appending a second
            // message showed the start of the answer twice and sent both
            // copies back to the agent with the next turn.
            is AgentWebSocket.Event.StreamResuming -> {
                val partial = interruptedId
                interruptedId = null
                if (streamingId == null) {
                    _messages.value = withoutInterrupted(_messages.value, partial)
                    // Keep the partial's id: it is the one the agent stored
                    // the reply under. Without one (the app was restarted
                    // mid-reply) the request id stands in until `start`.
                    startStream(partial ?: event.requestId)
                    provisionalStreamId = partial == null
                }
                // Stop addresses its cancel to this; left unset, stopping a
                // resumed reply cancelled nothing and its remaining chunks
                // opened a new bubble.
                activeRequestId = event.requestId
                _busy.value = true
                activityTracker.turnStarted()
                publishActivity()
            }

            is AgentWebSocket.Event.State,
            is AgentWebSocket.Event.RpcResult,
            // Handled by the retry loop in open(), before it reaches here.
            is AgentWebSocket.Event.AuthRejected -> Unit
        }
    }

    /**
     * Attach an MCP server. The agent pushes a fresh `cf_agent_mcp_servers`
     * frame once it has connected (or failed), so nothing is added optimistically
     * here — the list updates when the agent says so.
     */
    fun addServer(name: String, url: String, token: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            _serverBusy.value = true
            _serverError.value = null
            val result = transport.callRpc("addServer", listOf(name, url, token.ifBlank { null }))
            _serverError.value = result.exceptionOrNull()?.message
            _serverBusy.value = false
            onResult(result.isSuccess)
        }
    }

    /** Detach an MCP server by friendly name or id. */
    fun removeServer(nameOrId: String) {
        viewModelScope.launch {
            _serverBusy.value = true
            _serverError.value = null
            val result = transport.callRpc("removeServer", listOf(nameOrId))
            _serverError.value = result.exceptionOrNull()?.message
            _serverBusy.value = false
        }
    }

    private fun startStream(messageId: String) {
        if (streamingId != null) return
        streamingId = messageId
        provisionalStreamId = false
        pendingDelta.clear()
        flushJob = null
        _messages.value = _messages.value + ChatMessage(messageId, ChatRole.ASSISTANT, "", streaming = true)
    }

    /**
     * Queue [delta] for the streaming message.
     *
     * Tokens are coalesced and published at most once per [STREAM_FLUSH_MS]
     * rather than one state change each. Every publish rebuilds the transcript
     * list and re-parses the reply's Markdown, so per-token publishing did work
     * that grew with the reply on every token — enough to fall behind on a long
     * answer and make the screen stutter. Text arrives just as fast; it is only
     * drawn in batches no slower than the display refreshes them anyway.
     */
    private fun appendToStream(delta: String) {
        if (streamingId == null) return
        pendingDelta.append(delta)
        if (flushJob == null) {
            flushJob = viewModelScope.launch {
                delay(STREAM_FLUSH_MS)
                flushJob = null
                flushPending()
            }
        }
    }

    /**
     * Add a status line (a failed tool, an error, a stop) under the streaming
     * reply. It is shown on screen but kept out of [ChatMessage.contentParts],
     * which is what goes back to the Worker: sent back, the model read the
     * app's notes as things it had said itself.
     */
    private fun appendNote(note: String) {
        val id = streamingId ?: return
        flushPending()
        _messages.value = _messages.value.map {
            if (it.id == id) it.copy(text = it.text + "\n\n_[$note]_\n\n") else it
        }
    }

    /** Publish whatever [appendToStream] has queued. Safe to call when empty. */
    private fun flushPending() {
        flushJob?.cancel()
        flushJob = null
        val id = streamingId
        if (id == null || pendingDelta.isEmpty()) {
            pendingDelta.clear()
            return
        }
        val delta = pendingDelta.toString()
        pendingDelta.clear()
        _messages.value = _messages.value.map {
            if (it.id == id) {
                // contentParts is what goes on the wire, and the whole history
                // is replayed every turn. Growing `text` alone would send each
                // finished assistant turn back as an empty text part. Only the
                // model's own text goes there; notes stay in `text`.
                it.copy(text = it.text + delta, contentParts = withModelText(it.contentParts, delta))
            } else {
                it
            }
        }
    }

    /**
     * End the stream because its socket went away, remembering the reply so a
     * resume offer on the next connection can replace it. Repeated calls while
     * reconnecting keep the first reply remembered.
     */
    private fun interruptStream() {
        streamingId?.let {
            interruptedId = it
            // Replaced if the agent resumes the reply; otherwise it tells the
            // reader the answer above is incomplete rather than finished.
            appendNote("Connection lost before this reply finished")
        }
        finishStream()
    }

    private fun finishStream() {
        flushPending()
        val id = streamingId
        if (id != null) {
            val list = _messages.value
            val index = list.indexOfFirst { it.id == id }
            if (index >= 0) {
                _messages.value = list.toMutableList().also { it[index] = list[index].copy(streaming = false) }
            }
            streamingId = null
        }
        provisionalStreamId = false
        pendingDelta.clear()
        activeRequestId = null
        _busy.value = false
        activityTracker.turnEnded()
        publishActivity()
    }

    /** The turn a frame belongs to; null for connection, state and RPC frames. */
    private fun AgentWebSocket.Event.requestIdOrNull(): String? = when (this) {
        is AgentWebSocket.Event.StreamStart -> requestId
        is AgentWebSocket.Event.TextDelta -> requestId
        is AgentWebSocket.Event.ToolCall -> requestId
        is AgentWebSocket.Event.ToolDone -> requestId
        is AgentWebSocket.Event.Thinking -> requestId
        is AgentWebSocket.Event.ToolFailed -> requestId
        is AgentWebSocket.Event.StreamError -> requestId
        is AgentWebSocket.Event.StreamFinish -> requestId
        is AgentWebSocket.Event.StreamResuming -> requestId
        else -> null
    }

    @SuppressLint("EmptySuperCall")
    override fun onCleared() {
        runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
        session?.cancel()
        transport.disconnect()
        super.onCleared()
    }
}
