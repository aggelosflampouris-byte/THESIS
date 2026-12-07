package com.example.thesis.repository

import android.util.Log
import com.example.thesis.call.CallHistoryPolicy
import com.example.thesis.call.CallSignalingPolicy
import com.example.thesis.call.ChatCallEvent
import com.example.thesis.call.DecodedCallSignalRecord
import com.example.thesis.identity.InMemoryNicknameStorage
import com.example.thesis.identity.NicknamePolicy
import com.example.thesis.identity.NicknameStorage
import com.example.thesis.notifications.InMemorySeenMessageStorage
import com.example.thesis.notifications.SeenMessageStorage
import com.example.thesis.util.CryptoUtils
import com.example.thesis.xmtp.CallSignal
import com.example.thesis.xmtp.CallSignalCodec
import com.example.thesis.xmtp.ContentTypeCallSignal
import com.example.thesis.xmtp.ContentTypeMediaAttachment
import com.example.thesis.xmtp.ContentTypeProfileNickname
import com.example.thesis.xmtp.ContentTypeVoiceNote
import com.example.thesis.xmtp.MediaAttachment
import com.example.thesis.xmtp.MediaAttachmentCodec
import com.example.thesis.xmtp.ProfileNickname
import com.example.thesis.xmtp.VoiceNote
import com.example.thesis.xmtp.VoiceNoteCodec
import com.example.thesis.xmtp.XmtpEngine
import com.example.thesis.xmtp.XmtpEngineState
import org.xmtp.android.library.codecs.Attachment
import org.xmtp.android.library.codecs.AttachmentCodec
import org.xmtp.android.library.codecs.ContentTypeAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.withContext
import org.xmtp.android.library.Client
import org.xmtp.android.library.ConsentState
import org.xmtp.android.library.Conversation
import org.xmtp.android.library.Dm
import org.xmtp.android.library.SendOptions
import org.xmtp.android.library.codecs.ContentTypeReadReceipt
import org.xmtp.android.library.codecs.ContentTypeText
import org.xmtp.android.library.codecs.ReadReceipt
import org.xmtp.android.library.libxmtp.DecodedMessage
import org.xmtp.proto.mls.message.contents.TranscriptMessages.GroupUpdated
import org.xmtp.android.library.libxmtp.PublicIdentity
import org.xmtp.android.library.libxmtp.IdentityKind
import org.xmtp.android.library.libxmtp.GroupPermissionPreconfiguration
import org.xmtp.android.library.libxmtp.PermissionLevel
import com.example.thesis.xmtp.cachedGroupName
import java.util.Collections
import java.util.LinkedHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class PolledMessagesBatch(
    val conversations: List<Conversation>,
    val newMessages: List<DecodedMessage>
)

data class IncomingCallSignal(
    val messageId: String,
    val conversationId: String,
    val senderInboxId: String,
    val sentAtMs: Long,
    val signal: CallSignal
)

data class ConversationPreview(
    val text: String,
    val timestampMs: Long,
    val isFromMe: Boolean,
    val senderInboxId: String = ""
)

/**
 * Production reactive repository orchestrating MLS 1-on-1 and Group conversations, bridging [XmtpEngine]
 * to presentation layers using Unidirectional Data Flow (UDF), structured concurrency, and backpressure safety.
 *
 * ## Architectural Guarantees
 * 1. **Structured Concurrency & gRPC Teardown**: Pipelines are cold channel flows configured with
 *    [buffer] (`capacity = Channel.BUFFERED, onBufferOverflow = BufferOverflow.DROP_OLDEST`) and shared via
 *    [SharingStarted.WhileSubscribed] (5-second stop timeout). When UI collectors leave the composition
 *    (`onStop`/`onDestroy`), upstream gRPC push streams and background loops cancel cleanly.
 * 2. **Backpressure Protection**: Implements [BufferOverflow.DROP_OLDEST] buffer policy preventing UI render
 *    jank from stalling native message processing. Bounded LRU deduplication prevents in-memory OOM.
 * 3. **Hot Multicast Sharing**: Eliminates multi-subscription storms by sharing a single upstream gRPC
 *    stream across concurrent UI subscribers.
 * 4. **Two-Phase Optimistic Persistence**: Optimistically commits outgoing messages to local encrypted
 *    storage with [MessageDeliveryStatus.LOCAL_PENDING] prior to network dispatch, transitioning to
 *    [MessageDeliveryStatus.PUBLISHED] upon node confirmation.
 *
 * @param xmtpEngine   The active lifecycle manager for the XMTP v4 client.
 * @param ioDispatcher Injectable coroutine dispatcher for IO-bound work (defaults to [Dispatchers.IO]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationRepository(
    val engine: XmtpEngine,
    private val repositoryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val syncIntervalMs: Long = 5_000L,
    private val seenMessageStorage: SeenMessageStorage = InMemorySeenMessageStorage(),
    private val nicknameStorage: NicknameStorage = InMemoryNicknameStorage()
) : AutoCloseable {

    val xmtpEngine: XmtpEngine get() = engine

    constructor(
        xmtpEngine: XmtpEngine,
        ioDispatcher: CoroutineDispatcher
    ) : this(
        engine = xmtpEngine,
        repositoryScope = CoroutineScope(SupervisorJob() + ioDispatcher),
        ioDispatcher = ioDispatcher,
        syncIntervalMs = 5_000L
    )

    constructor(
        xmtpEngine: XmtpEngine,
        ioDispatcher: CoroutineDispatcher,
        syncIntervalMs: Long
    ) : this(
        engine = xmtpEngine,
        repositoryScope = CoroutineScope(SupervisorJob() + ioDispatcher),
        ioDispatcher = ioDispatcher,
        syncIntervalMs = syncIntervalMs
    )

    private val repositoryJob = SupervisorJob(repositoryScope.coroutineContext[Job])
    private val internalScope = CoroutineScope(repositoryScope.coroutineContext + repositoryJob + ioDispatcher)

    /**
     * Internal event bus for optimistic and published outgoing messages.
     * Backpressure-protected with [BufferOverflow.DROP_OLDEST] buffer policy.
     */
    private val outgoingMessageEvents = MutableSharedFlow<Message>(
        extraBufferCapacity = CHANNEL_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * Internal trigger notifying conversation list observers when local mutations occur.
     */
    private val conversationRefreshTrigger = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * Internal trigger notifying message stream observers when a new message is sent or synced locally.
     */
    private val messageRefreshTrigger = MutableSharedFlow<String>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    // Bus compartido para despachar notificaciones de prioridad de mensajes nuevos sin acoplar UI a gRPC.
    private val _incomingMessages = MutableSharedFlow<DecodedMessage>(
        extraBufferCapacity = CHANNEL_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingMessages: SharedFlow<DecodedMessage> = _incomingMessages.asSharedFlow()

    // Cargamos los identificadores ya notificados para que un despertar en frio detecte deltas reales sin repetir alertas.
    private val seenMessageIds = BoundedIdDeduplicator(maxSize = MAX_DEDUPLICATOR_CAPACITY).apply {
        addAll(seenMessageStorage.loadSeenIds())
    }

    // Bus separado para tramas efimeras de senalizacion WebRTC sin mezclarlas con notificaciones de texto.
    private val _incomingCallSignals = MutableSharedFlow<IncomingCallSignal>(
        extraBufferCapacity = CHANNEL_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingCallSignals: SharedFlow<IncomingCallSignal> = _incomingCallSignals.asSharedFlow()

    private val processedCallSignalIds = BoundedIdDeduplicator(maxSize = MAX_DEDUPLICATOR_CAPACITY)
    private val callSignalRecordsByConv = ConcurrentHashMap<String, LinkedHashMap<String, DecodedCallSignalRecord>>()
    private val _callEventsByConversation = MutableStateFlow<Map<String, List<ChatCallEvent>>>(emptyMap())
    internal val callEventsByConversation: StateFlow<Map<String, List<ChatCallEvent>>> = _callEventsByConversation.asStateFlow()

    private val _peerReadTimestamps = MutableStateFlow<Map<String, Long>>(emptyMap())
    val peerReadTimestamps: StateFlow<Map<String, Long>> = _peerReadTimestamps.asStateFlow()

    private val _localReadTimestamps = MutableStateFlow<Map<String, Long>>(emptyMap())
    val localReadTimestamps: StateFlow<Map<String, Long>> = _localReadTimestamps.asStateFlow()

    private val _conversationPreviews = MutableStateFlow<Map<String, ConversationPreview>>(emptyMap())
    val conversationPreviews: StateFlow<Map<String, ConversationPreview>> = _conversationPreviews.asStateFlow()

    // Cacheamos IDs con consentimiento DENIED para bloquear reapariciones en flujos o alertas locales.
    private val deniedConversationIds = Collections.synchronizedSet(HashSet<String>())

    @Volatile
    private var hasSeededMessageBaseline: Boolean = seenMessageStorage.isBaselineEstablished()

    /**
     * Cache of active hot message streams per conversation ID to prevent duplicate gRPC network streams.
     */
    private val messageFlows = ConcurrentHashMap<String, SharedFlow<Message>>()

    /**
     * Directly observes the active [Client] instance when the engine enters [XmtpEngineState.Ready].
     */
    val readyClientFlow: Flow<Client> = engine.state
        .filterIsInstance<XmtpEngineState.Ready>()
        .map { it.client }
        .distinctUntilChanged()

    init {
        if (syncIntervalMs > 0L) {
            internalScope.launch {
                readyClientFlow.collectLatest { client ->
                    while (isActive) {
                        try {
                            client.conversations.streamAllMessages().collect { msg ->
                                if (isConversationDenied(client, msg.conversationId)) return@collect
                                // Extraemos acuses de lectura y apodos antes de descartar tramas no textuales.
                                processControlMessages(msg.conversationId, listOf(msg), emitLiveCallSignals = true)
                                if (!msg.isDisplayableUserMessage()) return@collect
                                updatePreviewFromMessage(msg, client.inboxId)
                                if (recordSeenId(msg.id)) {
                                    _incomingMessages.tryEmit(msg)
                                }
                                messageRefreshTrigger.emit(msg.conversationId)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "streamAllMessages disconnected: ${e::class.java.simpleName}. Reconnecting in 2s...")
                            delay(2_000L)
                        }
                    }
                }
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Reactive Data Streams (Cold Channel Flows & Multicast Sharing)
    // ────────────────────────────────────────────────────────────────────────

    /**
     * Shared multicast flow of conversations to prevent duplicate network syncs and gRPC streams.
     */
    private val sharedConversationsFlow: SharedFlow<List<Conversation>> by lazy {
        readyClientFlow
            .flatMapLatest { client ->
                createConversationsPipeline(client)
            }
            .shareIn(
                scope = internalScope,
                started = SharingStarted.WhileSubscribed(
                    stopTimeoutMillis = STOP_TIMEOUT_MILLIS,
                    replayExpirationMillis = 0L
                ),
                replay = 1
            )
    }

    /**
     * Observes the full list of active conversations (DMs and Groups).
     *
     * Shared hot stream: multiple UI collectors share a single underlying gRPC stream.
     * When all collectors unsubscribe, upstream network streaming pauses after [STOP_TIMEOUT_MILLIS].
     *
     * @return [Flow] emitting sorted lists of active [Conversation] entities.
     */
    fun observeConversations(): Flow<List<Conversation>> = sharedConversationsFlow

    private suspend fun isConversationDenied(client: Client, conversationId: String): Boolean {
        if (conversationId.isBlank()) return false
        if (conversationId in deniedConversationIds) return true
        val conv = runCatching { client.conversations.findConversation(conversationId) }.getOrNull() ?: return false
        val state = runCatching { conv.consentState() }.getOrNull()
        if (state == ConsentState.DENIED) {
            deniedConversationIds.add(conversationId)
            return true
        }
        return false
    }

    private suspend fun isDeniedConversation(conv: Conversation): Boolean {
        if (conv.id in deniedConversationIds) return true
        val state = runCatching { conv.consentState() }.getOrNull()
        if (state == ConsentState.DENIED) {
            deniedConversationIds.add(conv.id)
            return true
        }
        return false
    }

    private suspend fun fetchConversationsWithConsent(client: Client): List<Conversation> {
        val allowedConsentStates = listOf(ConsentState.ALLOWED, ConsentState.UNKNOWN)
        try {
            client.conversations.sync()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Conversations sync (welcomes) failed: ${e.message}")
        }
        var syncAllSucceeded = true
        try {
            client.conversations.syncAllConversations(consentStates = allowedConsentStates)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            syncAllSucceeded = false
            Log.w(TAG, "Conversations syncAllConversations failed: ${e.message}")
        }
        val rawList = try {
            client.conversations.list(consentStates = allowedConsentStates)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            client.conversations.list()
        }
        val list = rawList.filterNot { isDeniedConversation(it) }
        list.forEach { conv ->
            if (!syncAllSucceeded) {
                // Si la sincronizacion global falla, sincronizamos cada conversacion individualmente para no perder mensajes nuevos.
                try {
                    conv.sync()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Fallback per-conversation sync failed: ${e::class.java.simpleName}")
                }
            }
            try {
                if (conv.consentState() == ConsentState.UNKNOWN) {
                    conv.updateConsentState(ConsentState.ALLOWED)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Non-fatal consent update error: ${e::class.java.simpleName}")
            }
        }
        return list
    }

    private fun createConversationsPipeline(client: Client): Flow<List<Conversation>> = channelFlow {
        // 1. Instantly emit local cached conversations from SQLCipher (0ms latency, eliminates cold-start delay)
        val initialCached = try {
            val rawCached = try {
                client.conversations.list(consentStates = listOf(ConsentState.ALLOWED, ConsentState.UNKNOWN))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                client.conversations.list()
            }
            rawCached.filterNot { isDeniedConversation(it) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
        val currentList = initialCached.toMutableList()
        if (currentList.isNotEmpty()) {
            send(currentList.toList())
            launch(ioDispatcher) { refreshConversationPreviews(currentList.toList(), client.inboxId) }
        }

        // 2. Initial sync with network ledger discovering both ALLOWED and UNKNOWN incoming invites
        val syncedList = fetchConversationsWithConsent(client)
        if (currentList.isEmpty() || syncedList != currentList) {
            currentList.clear()
            currentList.addAll(syncedList)
            send(currentList.toList())
            launch(ioDispatcher) { refreshConversationPreviews(currentList.toList(), client.inboxId) }
        } else if (syncedList.isNotEmpty()) {
            launch(ioDispatcher) { refreshConversationPreviews(syncedList, client.inboxId) }
        }

        // Real-time network stream with resilient reconnection backoff
        val networkStream: Flow<Conversation?> = client.conversations.stream()
            .retryWhen { cause, attempt ->
                if (cause is CancellationException) return@retryWhen false
                if (CryptoUtils.isNetworkThrowable(cause) && attempt < MAX_RECONNECT_ATTEMPTS) {
                    val backoffMs = calculateExponentialBackoff(attempt)
                    Log.w(TAG, "Conversation stream interrupted. Reconnecting in ${backoffMs}ms (attempt $attempt)...")
                    delay(backoffMs)
                    true
                } else {
                    false
                }
            }

        // Merge network notifications with local creation triggers
        val refreshStream: Flow<Conversation?> = conversationRefreshTrigger.map { null }

        val collectorJob = launch {
            merge(networkStream, refreshStream).collect { newConv ->
                if (newConv != null) {
                    val state = runCatching { newConv.consentState() }.getOrNull()
                    if (state == ConsentState.DENIED || newConv.id in deniedConversationIds) {
                        deniedConversationIds.add(newConv.id)
                        val removed = currentList.removeAll { it.id == newConv.id }
                        if (removed) {
                            send(currentList.toList())
                        }
                        return@collect
                    }
                    try {
                        if (state == ConsentState.UNKNOWN) {
                            newConv.updateConsentState(ConsentState.ALLOWED)
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.w(TAG, "Non-fatal streamed consent update error: ${e::class.java.simpleName}")
                    }
                    val existingIndex = currentList.indexOfFirst { it.id == newConv.id }
                    if (existingIndex >= 0) {
                        currentList[existingIndex] = newConv
                    } else {
                        currentList.add(0, newConv)
                        launch { emitLatestDisplayableMessage(newConv) }
                    }
                } else {
                    val refreshed = fetchConversationsWithConsent(client)
                    currentList.clear()
                    currentList.addAll(refreshed)
                }
                send(currentList.toList())
            }
        }

        // Periodic fallback network pull to discover peer invites if gRPC stream misses a frame
        val autoPollJob = if (syncIntervalMs > 0L) {
            launch(ioDispatcher) {
                while (isActive) {
                    delay(maxOf(syncIntervalMs * 2L, 10_000L))
                    try {
                        val refreshed = fetchConversationsWithConsent(client)
                        if (refreshed.size != currentList.size || refreshed.map { it.id } != currentList.map { it.id }) {
                            val existingIds = currentList.map { it.id }.toSet()
                            currentList.clear()
                            currentList.addAll(refreshed)
                            send(currentList.toList())
                            val newlyDiscovered = refreshed.filter { it.id !in existingIds }
                            if (newlyDiscovered.isNotEmpty()) {
                                launch {
                                    newlyDiscovered.forEach { emitLatestDisplayableMessage(it) }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Non-fatal periodic poll error
                    }
                }
            }
        } else null

        awaitClose {
            collectorJob.cancel()
            autoPollJob?.cancel()
        }
    }.buffer(
        capacity = Channel.BUFFERED,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    ).flowOn(ioDispatcher)

    /**
     * Observes the real-time stream of incoming messages for a specific conversation.
     *
     * Shared hot stream: multiple UI collectors for the same [conversationId] share a single
     * underlying gRPC stream. Protected against OOM via a bounded LRU deduplicator and against
     * backpressure drops via [BufferOverflow.DROP_OLDEST] buffer policy.
     *
     * @param conversationId Unique identifier of target XMTP conversation.
     * @return [Flow] of individual [Message] entities ordered chronologically.
     */
    fun observeMessages(conversationId: String): Flow<Message> {
        return messageFlows.computeIfAbsent(conversationId) { id ->
            xmtpEngine.state
                .filterIsInstance<XmtpEngineState.Ready>()
                .flatMapLatest { readyState ->
                    createMessagesPipeline(readyState.client, id)
                }
                .shareIn(
                    scope = internalScope,
                    started = SharingStarted.WhileSubscribed(
                        stopTimeoutMillis = STOP_TIMEOUT_MILLIS,
                        replayExpirationMillis = 0L
                    ),
                    replay = 0
                )
        }
    }

    private fun createMessagesPipeline(client: Client, conversationId: String): Flow<Message> = channelFlow {
        val conversation = resolveConversation(client, conversationId)
        val historicalMessages = loadHistoricalMessagesSafe(conversation, conversationId)

        // Bounded LRU cache to prevent heap memory exhaustion on long-running streams
        val deduplicator = BoundedIdDeduplicator(maxSize = MAX_DEDUPLICATOR_CAPACITY)
        for (msg in historicalMessages) {
            deduplicator.add(msg.id)
            send(msg)
        }

        // 2. Real-time network stream
        val networkStream: Flow<Message> = conversation.streamMessages()
            .filter { it.isDisplayableUserMessage() }
            .map { it.toDomainMessage() }
            .retryWhen { cause, attempt ->
                if (cause is CancellationException) return@retryWhen false
                if (CryptoUtils.isNetworkThrowable(cause) && attempt < MAX_RECONNECT_ATTEMPTS) {
                    val backoffMs = calculateExponentialBackoff(attempt)
                    Log.w(TAG, "Message stream interrupted [conversation=REDACTED]. Reconnecting in ${backoffMs}ms...")
                    delay(backoffMs)
                    true
                } else {
                    false
                }
            }

        // 3. Local optimistic dispatch events
        val localStream: Flow<Message> = outgoingMessageEvents
            .filter { it.conversationId == conversationId }

        // 4. Merge network and local streams with backpressure safety
        val collectorJob = launch {
            merge(networkStream, localStream).collect { msg ->
                if (msg.deliveryStatus == MessageDeliveryStatus.LOCAL_PENDING ||
                    msg.deliveryStatus == MessageDeliveryStatus.FAILED ||
                    deduplicator.add(msg.id)
                ) {
                    send(msg)
                }
            }
        }

        awaitClose {
            collectorJob.cancel()
        }
    }.buffer(
        capacity = Channel.BUFFERED,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    ).flowOn(ioDispatcher)

    // ────────────────────────────────────────────────────────────────────────
    //  MLS Group Operations
    // ────────────────────────────────────────────────────────────────────────

    /**
     * Creates or retrieves a 1-on-1 MLS group conversation with the specified peer.
     *
     * Validates that [peerAddress] conforms to standard Ethereum hex address format
     * before delegating to libxmtp MLS ratchet group creation.
     *
     * @param peerAddress Target peer Ethereum address (e.g., `0x1234...`).
     * @return [Result.success] containing the resolved [Conversation], or [Result.failure].
     */
    /**
     * Creates or retrieves a local MLS Group conversation for loopback testing and benchmarking.
     *
     * In XMTP v4 MLS, 1-on-1 direct messages cannot be opened with oneself (enforcing
     * "Recipient is sender" safety). Loopback testing is achieved via an MLS Group
     * where the current user is the sole member/admin.
     */
    suspend fun createLoopbackConversation(): Result<Conversation> = withContext(ioDispatcher) {
        val client = xmtpEngine.client
            ?: return@withContext Result.failure(
                IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
            )
        try {
            Log.i(TAG, "Creating MLS Loopback Group for self-benchmarking")
            val group = client.conversations.newGroup(
                inboxIds = emptyList<String>(),
                groupName = "MLS Research Loopback"
            )
            val conversation = Conversation.Group(group)
            conversationRefreshTrigger.emit(Unit)
            Result.success(conversation)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create MLS loopback session: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Creates or retrieves an MLS conversation with the specified peer Ethereum address.
     *
     * Validates that [peerAddress] conforms to standard Ethereum hex address format
     * before delegating to libxmtp PublicIdentity resolution.
     */
    suspend fun createConversation(peerIdentifier: String): Result<Conversation> = withContext(ioDispatcher) {
        val client = xmtpEngine.client
            ?: return@withContext Result.failure(
                IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
            )

        val trimmed = peerIdentifier.trim()
        val sanitisedEthAddress = CryptoUtils.sanitiseEthereumAddress(trimmed)
        val sanitisedInboxId = CryptoUtils.sanitiseInboxId(trimmed)

        if (sanitisedEthAddress == null && sanitisedInboxId == null) {
            return@withContext Result.failure(
                IllegalArgumentException("Invalid peer format: Provide a valid Ethereum address (0x...) or XMTP Inbox ID (64-hex)")
            )
        }

        try {
            val dm: Dm = if (sanitisedInboxId != null) {
                if (sanitisedInboxId.equals(client.inboxId, ignoreCase = true)) {
                    return@withContext Result.failure(
                        IllegalArgumentException("Δεν μπορείτε να ανοίξετε 1-on-1 DM με το δικό σας Inbox ID. Χρησιμοποιήστε το Loopback.")
                    )
                }
                Log.i(TAG, "Resolving MLS conversation via findOrCreateDm [peer=REDACTED]")
                client.conversations.findOrCreateDm(sanitisedInboxId)
            } else {
                val ethAddress = sanitisedEthAddress
                    ?: return@withContext Result.failure(
                        IllegalArgumentException("Invalid Ethereum address format")
                    )
                val identity = PublicIdentity(IdentityKind.ETHEREUM, ethAddress)

                val canMessageMap = try {
                    client.canMessage(listOf(identity))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "canMessage check error: ${e.message}")
                    emptyMap()
                }

                val isRegistered = canMessageMap[ethAddress]
                    ?: canMessageMap[identity.identifier]
                    ?: canMessageMap[ethAddress.lowercase()]
                    ?: true

                if (!isRegistered) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            "Ο χρήστης $ethAddress δεν διαθέτει ενεργά κλειδιά MLS στο δίκτυο XMTP (${client.environment.name})."
                        )
                    )
                }

                Log.i(TAG, "Resolving MLS conversation via PublicIdentity(ETHEREUM) [peer=REDACTED]")
                client.conversations.findOrCreateDmWithIdentity(identity)
            }

            try {
                dm.updateConsentState(ConsentState.ALLOWED)
                deniedConversationIds.remove(dm.id)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Could not update DM consent state: ${e.message}")
            }

            try {
                dm.sync()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }

            val conversation = Conversation.Dm(dm)
            conversationRefreshTrigger.emit(Unit)
            Result.success(conversation)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create MLS conversation [peer=REDACTED]: ${e::class.java.simpleName}")
            Result.failure(e)
        }
    }

    // Resolvemos una direccion Ethereum o Inbox ID al identificador canonico de XMTP verificando soporte MLS.
    private suspend fun resolvePeerInboxId(client: Client, parsed: ParsedPeerIdentifier): String {
        return when (parsed) {
            is ParsedPeerIdentifier.InboxId -> parsed.inboxId
            is ParsedPeerIdentifier.EthereumAddress -> {
                val identity = PublicIdentity(IdentityKind.ETHEREUM, parsed.address)
                val canMessageMap = try {
                    client.canMessage(listOf(identity))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "canMessage check error: ${e.message}")
                    emptyMap()
                }
                val isRegistered = canMessageMap[parsed.address]
                    ?: canMessageMap[identity.identifier]
                    ?: canMessageMap[parsed.address.lowercase(Locale.ROOT)]
                    ?: true
                if (!isRegistered) {
                    throw IllegalStateException(
                        "Ο χρήστης ${parsed.address} δεν διαθέτει ενεργά κλειδιά MLS στο δίκτυο XMTP (${client.environment.name})."
                    )
                }
                val resolvedInbox = client.inboxIdFromIdentity(identity)?.trim().orEmpty()
                if (resolvedInbox.isEmpty()) {
                    throw IllegalStateException(
                        "Δεν βρέθηκε Inbox ID στο δίκτυο XMTP για τη διεύθυνση ${parsed.address}."
                    )
                }
                resolvedInbox.lowercase(Locale.ROOT)
            }
        }
    }

    // Creamos un grupo MLS con permisos de administracion restringidos al creador tras validar y deduplicar miembros.
    suspend fun createGroupConversation(
        groupName: String,
        rawPeerIdentifiers: List<String>,
        groupDescription: String = ""
    ): Result<Conversation> = withContext(ioDispatcher) {
        val client = xmtpEngine.client
            ?: return@withContext Result.failure(
                IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
            )

        val cleanName = GroupManagementPolicy.sanitizeGroupName(groupName)
            ?: return@withContext Result.failure(
                IllegalArgumentException("Εισάγετε ένα έγκυρο όνομα ομάδας.")
            )
        if (GroupManagementPolicy.isLoopbackGroupName(cleanName)) {
            return@withContext Result.failure(
                IllegalArgumentException("Αυτό το όνομα ομάδας προορίζεται μόνο για εσωτερικές δοκιμές.")
            )
        }

        val parsedPeers = GroupManagementPolicy.deduplicatePeerIdentifiers(
            rawList = rawPeerIdentifiers,
            localInboxId = client.inboxId,
            localEthAddress = runCatching { client.publicIdentity.identifier }.getOrNull()
        )
        if (parsedPeers.isEmpty()) {
            return@withContext Result.failure(
                IllegalArgumentException("Προσθέστε τουλάχιστον ένα έγκυρο μέλος στην ομάδα.")
            )
        }

        try {
            val resolvedInboxIds = LinkedHashSet<String>()
            for (peer in parsedPeers) {
                val resolved = resolvePeerInboxId(client, peer)
                if (!resolved.equals(client.inboxId, ignoreCase = true)) {
                    resolvedInboxIds.add(resolved)
                }
            }
            if (resolvedInboxIds.isEmpty()) {
                return@withContext Result.failure(
                    IllegalArgumentException("Προσθέστε τουλάχιστον ένα έγκυρο μέλος στην ομάδα.")
                )
            }

            val group = client.conversations.newGroup(
                inboxIds = resolvedInboxIds.toList(),
                permissions = GroupPermissionPreconfiguration.ADMIN_ONLY,
                groupName = cleanName,
                groupDescription = GroupManagementPolicy.sanitizeGroupDescription(groupDescription)
            )
            try {
                group.updateConsentState(ConsentState.ALLOWED)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Could not update group consent state: ${e.message}")
            }
            try {
                group.sync()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
            conversationRefreshTrigger.emit(Unit)
            Result.success(Conversation.Group(group))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create MLS group: ${e::class.java.simpleName}")
            Result.failure(e)
        }
    }

    // Consultamos metadatos, lista de miembros y privilegios locales actualizados del grupo MLS.
    suspend fun loadGroupDetails(group: org.xmtp.android.library.Group): Result<GroupDetailsSnapshot> =
        withContext(ioDispatcher) {
            val client = xmtpEngine.client
                ?: return@withContext Result.failure(
                    IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
                )
            try {
                try {
                    group.sync()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "Group sync before details load failed: ${e::class.java.simpleName}")
                }

                val isActive = runCatching { group.isActive() }.getOrDefault(true)
                val name = runCatching { group.name() }.getOrNull().orEmpty()
                    .ifBlank { group.cachedGroupName() }
                val description = runCatching { group.description() }.getOrDefault("")
                val isSuperAdmin = runCatching { group.isSuperAdmin(client.inboxId) }.getOrDefault(false)
                val isAdmin = isSuperAdmin || runCatching { group.isAdmin(client.inboxId) }.getOrDefault(false)

                val mappedMembers = group.members().map { member ->
                    val ethAddr = member.identities.firstOrNull { it.kind == IdentityKind.ETHEREUM }?.identifier
                    GroupMemberInfo(
                        inboxId = member.inboxId,
                        ethAddress = ethAddr,
                        permissionLevel = member.permissionLevel,
                        isLocalUser = member.inboxId.equals(client.inboxId, ignoreCase = true)
                    )
                }.sortedWith(
                    compareBy<GroupMemberInfo>(
                        { !it.isLocalUser },
                        {
                            when (it.permissionLevel) {
                                PermissionLevel.SUPER_ADMIN -> 0
                                PermissionLevel.ADMIN -> 1
                                PermissionLevel.MEMBER -> 2
                            }
                        },
                        { it.inboxId.lowercase(Locale.ROOT) }
                    )
                )

                Result.success(
                    GroupDetailsSnapshot(
                        conversationId = group.id,
                        name = name,
                        description = description,
                        members = mappedMembers,
                        isLocalAdmin = isAdmin,
                        isLocalSuperAdmin = isSuperAdmin,
                        isActive = isActive
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load group details: ${e::class.java.simpleName}")
                Result.failure(e)
            }
        }

    // Agregamos un participante al grupo verificando formato, existencia en XMTP y ausencia previa.
    suspend fun addGroupMember(
        group: org.xmtp.android.library.Group,
        rawPeerIdentifier: String
    ): Result<GroupDetailsSnapshot> = withContext(ioDispatcher) {
        val client = xmtpEngine.client
            ?: return@withContext Result.failure(
                IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
            )
        val parsed = GroupManagementPolicy.parsePeerIdentifier(rawPeerIdentifier)
            ?: return@withContext Result.failure(
                IllegalArgumentException("Μη έγκυρη διεύθυνση (0x...) ή Inbox ID.")
            )
        try {
            val resolvedInbox = resolvePeerInboxId(client, parsed)
            if (resolvedInbox.equals(client.inboxId, ignoreCase = true)) {
                return@withContext Result.failure(
                    IllegalArgumentException("Είστε ήδη μέλος αυτής της ομάδας.")
                )
            }
            val currentMembers = group.members()
            if (currentMembers.any { it.inboxId.equals(resolvedInbox, ignoreCase = true) }) {
                return@withContext Result.failure(
                    IllegalStateException("Το μέλος βρίσκεται ήδη στην ομάδα.")
                )
            }
            group.addMembers(listOf(resolvedInbox))
            try {
                group.sync()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
            conversationRefreshTrigger.emit(Unit)
            loadGroupDetails(group)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add group member: ${e::class.java.simpleName}")
            Result.failure(e)
        }
    }

    suspend fun removeGroupMember(
        group: org.xmtp.android.library.Group,
        targetInboxId: String
    ): Result<GroupDetailsSnapshot> = withContext(ioDispatcher) {
        val client = xmtpEngine.client
            ?: return@withContext Result.failure(
                IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
            )
        val cleanTarget = targetInboxId.trim()
        if (cleanTarget.isEmpty() || cleanTarget.equals(client.inboxId, ignoreCase = true)) {
            return@withContext Result.failure(
                IllegalArgumentException("Μη έγκυρο μέλος προς αφαίρεση.")
            )
        }
        try {
            group.removeMembers(listOf(cleanTarget))
            try {
                group.sync()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
            conversationRefreshTrigger.emit(Unit)
            loadGroupDetails(group)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to remove group member: ${e::class.java.simpleName}")
            Result.failure(e)
        }
    }

    suspend fun updateGroupName(
        group: org.xmtp.android.library.Group,
        rawName: String
    ): Result<GroupDetailsSnapshot> = withContext(ioDispatcher) {
        val cleanName = GroupManagementPolicy.sanitizeGroupName(rawName)
            ?: return@withContext Result.failure(
                IllegalArgumentException("Εισάγετε ένα έγκυρο όνομα ομάδας.")
            )
        if (GroupManagementPolicy.isLoopbackGroupName(cleanName)) {
            return@withContext Result.failure(
                IllegalArgumentException("Αυτό το όνομα ομάδας προορίζεται μόνο για εσωτερικές δοκιμές.")
            )
        }
        try {
            group.updateName(cleanName)
            try {
                group.sync()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
            conversationRefreshTrigger.emit(Unit)
            loadGroupDetails(group)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update group name: ${e::class.java.simpleName}")
            Result.failure(e)
        }
    }

    suspend fun leaveGroup(group: org.xmtp.android.library.Group): Result<Unit> = withContext(ioDispatcher) {
        try {
            group.leaveGroup()
            try {
                group.sync()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
            // Marcamos el consentimiento como DENIED tras salir para que el grupo no reaparezca en la bandeja.
            try {
                group.updateConsentState(ConsentState.DENIED)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
            deniedConversationIds.add(group.id)
            _conversationPreviews.update { it - group.id }
            conversationRefreshTrigger.emit(Unit)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to leave group: ${e::class.java.simpleName}")
            Result.failure(e)
        }
    }

    // Denegamos el consentimiento del DM en XMTP y limpiamos alias, vistas previas y flujos del contacto.
    suspend fun deleteContact(conversation: Conversation.Dm): Result<Unit> = withContext(ioDispatcher) {
        val client = xmtpEngine.client
            ?: return@withContext Result.failure(
                IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
            )
        try {
            conversation.updateConsentState(ConsentState.DENIED)
            try {
                client.preferences.sync()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Non-fatal consent sync after contact deletion: ${e::class.java.simpleName}")
            }

            val convId = conversation.id
            val peerInboxId = conversation.dm.peerInboxId
            deniedConversationIds.add(convId)
            nicknameStorage.setLocalContactNickname(peerInboxId, null)
            nicknameStorage.setLocalContactNickname(convId, null)
            nicknameStorage.setSharedPeerNickname(peerInboxId, null)

            _conversationPreviews.update { it - convId }
            _peerReadTimestamps.update { it - convId }
            _localReadTimestamps.update { it - convId }
            callSignalRecordsByConv.remove(convId)
            _callEventsByConversation.update { it - convId }
            messageFlows.remove(convId)

            conversationRefreshTrigger.emit(Unit)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete contact [conv=REDACTED]: ${e::class.java.simpleName}")
            Result.failure(e)
        }
    }

    suspend fun pollIncomingMessages(seedOnly: Boolean = false): Result<Int> =
        pollIncomingMessagesAndCollect(seedOnly).map { it.newMessages.size }

    suspend fun pollIncomingMessagesAndCollect(seedOnly: Boolean = false): Result<PolledMessagesBatch> =
        withContext(ioDispatcher) {
            val client = xmtpEngine.client
                ?: return@withContext Result.failure(
                    IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
                )
            runCatching {
                val conversations = fetchConversationsWithConsent(client)
                val newMessages = mutableListOf<DecodedMessage>()
                var hasConversationUpdates = false
                var hasSeenIdUpdates = false
                val shouldSeed = seedOnly || !hasSeededMessageBaseline

                for (conv in conversations) {
                    val rawMsgs = fetchMessagesSafely(conv)
                    processControlMessages(conv.id, rawMsgs, emitLiveCallSignals = !shouldSeed)
                    val msgs = rawMsgs
                        .filter { it.isDisplayableUserMessage() }
                        .sortedBy { it.resolvedTimestampMs() }

                    if (shouldSeed) {
                        val seedIds = msgs.mapNotNull { it.id.takeIf(String::isNotBlank) }
                        if (seenMessageIds.addAll(seedIds)) {
                            hasSeenIdUpdates = true
                        }
                    } else {
                        var convHasNew = false
                        msgs.forEach { msg ->
                            if (msg.id.isNotBlank() && seenMessageIds.add(msg.id)) {
                                _incomingMessages.tryEmit(msg)
                                newMessages.add(msg)
                                convHasNew = true
                                hasSeenIdUpdates = true
                            }
                        }
                        if (convHasNew) {
                            messageRefreshTrigger.tryEmit(conv.id)
                            hasConversationUpdates = true
                        }
                    }
                }

                if (shouldSeed) {
                    hasSeededMessageBaseline = true
                    if (hasSeenIdUpdates || !seenMessageStorage.isBaselineEstablished()) {
                        seenMessageStorage.saveSeenIds(seenMessageIds.snapshot())
                        seenMessageStorage.setBaselineEstablished(true)
                    }
                } else {
                    if (hasSeenIdUpdates) {
                        seenMessageStorage.saveSeenIds(seenMessageIds.snapshot())
                    }
                    if (hasConversationUpdates) {
                        conversationRefreshTrigger.tryEmit(Unit)
                    }
                }
                PolledMessagesBatch(conversations = conversations, newMessages = newMessages)
            }
        }

    fun resetNotificationBaseline() {
        hasSeededMessageBaseline = false
        seenMessageIds.clear()
        processedCallSignalIds.clear()
        callSignalRecordsByConv.clear()
        _callEventsByConversation.value = emptyMap()
        seenMessageStorage.clear()
        _peerReadTimestamps.value = emptyMap()
        _localReadTimestamps.value = emptyMap()
        _conversationPreviews.value = emptyMap()
        deniedConversationIds.clear()
    }

    // Recargamos la linea base desde almacenamiento tras restaurar mensajes vistos en una migracion.
    fun reloadNotificationBaselineFromStorage() {
        seenMessageIds.clear()
        seenMessageIds.addAll(seenMessageStorage.loadSeenIds())
        hasSeededMessageBaseline = seenMessageStorage.isBaselineEstablished()
    }

    private fun formatMessagePreviewText(msg: DecodedMessage): String {
        if (msg.isVoiceNoteMessage()) return "Φωνητικό μήνυμα"
        msg.extractMediaAttachment()?.let { att ->
            return if (MediaAttachmentCodec.isImageMimeType(att.mimeType)) {
                "Φωτογραφία"
            } else {
                "Αρχείο: ${att.fileName}"
            }
        }
        return msg.body.trim().replace(Regex("\\s+"), " ")
    }

    private suspend fun refreshConversationPreviews(conversations: List<Conversation>, localInboxId: String) {
        if (conversations.isEmpty()) return
        val nextMap = LinkedHashMap<String, ConversationPreview>(_conversationPreviews.value)
        for (conv in conversations) {
            val latest = runCatching {
                conv.messages(limit = 15)
                    .filter { it.isDisplayableUserMessage() }
                    .maxByOrNull { it.resolvedTimestampMs() }
            }.getOrNull() ?: continue
            val ts = latest.resolvedTimestampMs()
            val text = formatMessagePreviewText(latest)
            if (text.isNotBlank()) {
                val isFromMe = localInboxId.isNotBlank() && latest.senderInboxId.equals(localInboxId, ignoreCase = true)
                val prev = nextMap[conv.id]
                if (prev == null || ts >= prev.timestampMs) {
                    nextMap[conv.id] = ConversationPreview(
                        text = text,
                        timestampMs = ts,
                        isFromMe = isFromMe,
                        senderInboxId = latest.senderInboxId
                    )
                }
            }
        }
        _conversationPreviews.value = nextMap
    }

    private fun updatePreviewFromMessage(msg: DecodedMessage, localInboxId: String) {
        val convId = msg.conversationId
        if (convId.isBlank()) return
        val text = formatMessagePreviewText(msg)
        if (text.isBlank()) return
        val ts = msg.resolvedTimestampMs().takeIf { it > 0L } ?: System.currentTimeMillis()
        val isFromMe = localInboxId.isNotBlank() && msg.senderInboxId.equals(localInboxId, ignoreCase = true)
        _conversationPreviews.update { current ->
            val existing = current[convId]
            if (existing != null && ts < existing.timestampMs) {
                current
            } else {
                current + (
                    convId to ConversationPreview(
                        text = text,
                        timestampMs = ts,
                        isFromMe = isFromMe,
                        senderInboxId = msg.senderInboxId
                    )
                )
            }
        }
    }

    private fun updateOwnPreview(conversationId: String, text: String, timestampMs: Long) {
        if (conversationId.isBlank() || text.isBlank()) return
        _conversationPreviews.update { current ->
            current + (conversationId to ConversationPreview(text = text, timestampMs = timestampMs, isFromMe = true))
        }
    }

    suspend fun syncConversation(conversation: Conversation): Result<Unit> = withContext(ioDispatcher) {
        runCatching {
            conversation.sync()
            messageRefreshTrigger.emit(conversation.id)
        }
    }

    /**
     * Triggers an explicit network sync of MLS conversations from the XMTP ledger.
     */
    suspend fun syncConversations(): Result<Unit> = withContext(ioDispatcher) {
        val client = xmtpEngine.client
            ?: return@withContext Result.failure(
                IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
            )
        runCatching {
            fetchConversationsWithConsent(client)
            conversationRefreshTrigger.emit(Unit)
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Message Dispatch (Two-Phase Optimistic Persistence)
    // ────────────────────────────────────────────────────────────────────────

    /**
     * Observes a deduplicated, chronologically sorted live message stream for [conversation].
     */
    fun observeMessages(conversation: Conversation): Flow<List<DecryptedMessage>> = callbackFlow {
        val mapLock = Any()
        val messageMap = LinkedHashMap<String, DecryptedMessage>()
        val syncChannel = Channel<Unit>(Channel.CONFLATED)

        fun getSortedListLocked(): List<DecryptedMessage> {
            return messageMap.values.sortedWith(
                compareBy<DecryptedMessage> { it.sentAt?.time ?: (it.sentAtNs / 1_000_000L) }
                    .thenBy { it.id }
            )
        }

        // 1. Instantly load local cached messages from SQLite to eliminate initial UI latency (0ms wait)
        val initialCached = fetchMessagesSafely(conversation)
        // Permitimos que senales de llamada recientes ya sincronizadas en cache sigan llegando a WebRTC al abrir el chat.
        val freshSignalCutoffMs = System.currentTimeMillis() - CallSignalingPolicy.LIVE_SIGNAL_CACHE_WINDOW_MS
        processControlMessages(
            conversationId = conversation.id,
            rawMessages = initialCached,
            emitLiveCallSignals = true,
            minLiveSignalTimestampMs = freshSignalCutoffMs
        )
        val initialCachedIds = mutableListOf<String>()
        val initialSnapshot = synchronized(mapLock) {
            initialCached.filter { it.isDisplayableUserMessage() }.forEach { msg ->
                if (msg.id.isNotBlank()) {
                    initialCachedIds.add(msg.id)
                }
                messageMap[msg.id] = msg
            }
            getSortedListLocked()
        }
        recordSeenIdsBatch(initialCachedIds)
        trySend(initialSnapshot)

        // 2. Dedicated single-flight sync processor consuming from CONFLATED channel
        val syncProcessorJob = launch(ioDispatcher) {
            for (signal in syncChannel) {
                try {
                    conversation.sync()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "observeMessages: conversation.sync failed: ${e::class.java.simpleName}")
                }

                val latest = fetchMessagesSafely(conversation)
                processControlMessages(conversation.id, latest, emitLiveCallSignals = true)

                val filteredLatest = latest.filter { it.isDisplayableUserMessage() }
                val newlySyncedMessages = mutableListOf<DecodedMessage>()
                val updatedSnapshot = synchronized(mapLock) {
                    var hasChanges = filteredLatest.size != messageMap.size
                    filteredLatest.forEach { msg ->
                        val prev = messageMap[msg.id]
                        if (prev == null) {
                            newlySyncedMessages.add(msg)
                        }
                        if (prev != msg) {
                            messageMap[msg.id] = msg
                            hasChanges = true
                        }
                    }
                    if (hasChanges) getSortedListLocked() else null
                }
                newlySyncedMessages.forEach { msg ->
                    if (recordSeenId(msg.id)) {
                        _incomingMessages.tryEmit(msg)
                    }
                }
                if (updatedSnapshot != null) {
                    trySend(updatedSnapshot)
                }
            }
        }

        // Trigger immediate background network sync upon entering
        syncChannel.trySend(Unit)

        // 3. Real-time gRPC stream for incoming push messages
        val streamJob = launch(ioDispatcher) {
            while (isActive) {
                try {
                    conversation.streamMessages().collect { incoming ->
                        processControlMessages(conversation.id, listOf(incoming), emitLiveCallSignals = true)
                        if (!incoming.isDisplayableUserMessage()) return@collect
                        if (recordSeenId(incoming.id)) {
                            _incomingMessages.tryEmit(incoming)
                        }
                        Log.i(TAG, "RX COMMITTED [conversation=REDACTED]")
                        val streamSnapshot = synchronized(mapLock) {
                            messageMap[incoming.id] = incoming
                            getSortedListLocked()
                        }
                        trySend(streamSnapshot)
                        syncChannel.trySend(Unit)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "streamMessages disconnected [conversation=REDACTED]: ${e::class.java.simpleName}. Reconnecting in 1s...")
                    delay(1000L)
                }
            }
        }

        // 4. Periodic fallback sync ticker when live gRPC stream is idle
        val pollJob = if (syncIntervalMs > 0L) {
            launch(ioDispatcher) {
                while (isActive) {
                    delay(maxOf(syncIntervalMs, 3_000L))
                    syncChannel.trySend(Unit)
                }
            }
        } else null

        // 5. Instant reload upon local message dispatch, network push, or explicit sync
        val refreshJob = launch(ioDispatcher) {
            messageRefreshTrigger.collect { triggerId ->
                if (triggerId.isBlank() ||
                    triggerId.equals(conversation.id, ignoreCase = true) ||
                    triggerId.equals(conversation.topic, ignoreCase = true)
                ) {
                    syncChannel.trySend(Unit)
                }
            }
        }

        awaitClose {
            streamJob.cancel()
            pollJob?.cancel()
            refreshJob.cancel()
            syncProcessorJob.cancel()
            syncChannel.close()
        }
    }
    .buffer(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    .flowOn(ioDispatcher)

    /**
     * Direct message dispatch on a [Conversation] reference with instant local preparation (optimistic UI).
     */
    suspend fun sendMessage(conversation: Conversation, text: String): Result<String> = withContext(ioDispatcher) {
        runCatching {
            val prepId = try {
                conversation.prepareMessage(text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "prepareMessage fallback: ${e.message}")
                null
            }

            // Instantly emit to local flow so user sees the message in 0ms (UNPUBLISHED)
            messageRefreshTrigger.emit(conversation.id)

            val msgId = if (prepId != null && prepId.isNotBlank()) {
                try {
                    conversation.publishMessages()
                    prepId
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "publishMessages failed, falling back to send: ${e.message}")
                    conversation.send(text)
                }
            } else {
                conversation.send(text)
            }

            try {
                conversation.sync()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Post-send sync failed: ${e::class.java.simpleName}")
            }

            // Trigger flow update to transition message to PUBLISHED state with server timestamp
            updateOwnPreview(conversation.id, text.trim(), System.currentTimeMillis())
            messageRefreshTrigger.emit(conversation.id)
            Log.i(TAG, "TX COMMITTED [conversation=REDACTED]")
            msgId
        }
    }

    suspend fun sendReadReceipt(conversation: Conversation): Result<String> = withContext(ioDispatcher) {
        runCatching {
            val msgId = conversation.send(
                ReadReceipt,
                SendOptions(contentType = ContentTypeReadReceipt)
            )
            val nowMs = System.currentTimeMillis()
            _localReadTimestamps.update { current ->
                val prev = current[conversation.id] ?: 0L
                if (nowMs > prev) current + (conversation.id to nowMs) else current
            }
            try {
                conversation.sync()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
            msgId
        }
    }

    suspend fun sendProfileNickname(conversation: Conversation, nickname: String): Result<String> =
        withContext(ioDispatcher) {
            val clean = NicknamePolicy.sanitize(nickname)
                ?: return@withContext Result.failure(IllegalArgumentException("Nickname cannot be blank"))
            runCatching {
                val msgId = conversation.send(
                    ProfileNickname(clean),
                    SendOptions(contentType = ContentTypeProfileNickname)
                )
                try {
                    conversation.sync()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
                msgId
            }
        }

    // Enviamos la nota de voz codificada directamente sobre el canal cifrado MLS sin subir audio a servidores externos.
    suspend fun sendVoiceNote(conversation: Conversation, voiceNote: VoiceNote): Result<String> =
        withContext(ioDispatcher) {
            runCatching {
                val msgId = conversation.send(
                    voiceNote,
                    SendOptions(contentType = ContentTypeVoiceNote)
                )
                try {
                    conversation.sync()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
                updateOwnPreview(conversation.id, "Φωνητικό μήνυμα", System.currentTimeMillis())
                messageRefreshTrigger.emit(conversation.id)
                msgId
            }
        }

    // Enviamos imagenes o documentos cifrados E2EE dentro de MLS sin almacenarlos en servidores externos.
    suspend fun sendMediaAttachment(conversation: Conversation, attachment: MediaAttachment): Result<String> =
        withContext(ioDispatcher) {
            runCatching {
                val msgId = conversation.send(
                    attachment,
                    SendOptions(contentType = ContentTypeMediaAttachment)
                )
                try {
                    conversation.sync()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
                val previewLabel = if (MediaAttachmentCodec.isImageMimeType(attachment.mimeType)) {
                    "Φωτογραφία"
                } else {
                    "Αρχείο: ${attachment.fileName}"
                }
                updateOwnPreview(conversation.id, previewLabel, System.currentTimeMillis())
                messageRefreshTrigger.emit(conversation.id)
                msgId
            }
        }

    // Sincronizamos activamente una conversacion durante una llamada para recuperar ANSWER/ICE fuera de la pantalla del chat.
    suspend fun syncCallSignals(conversationId: String): Result<Unit> = withContext(ioDispatcher) {
        if (conversationId.isBlank() || conversationId in deniedConversationIds) {
            return@withContext Result.success(Unit)
        }
        val client = xmtpEngine.client
            ?: return@withContext Result.failure(
                IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
            )
        runCatching {
            val conversation = client.conversations.findConversation(conversationId) ?: return@runCatching
            if (isDeniedConversation(conversation)) return@runCatching
            try {
                conversation.sync()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "syncCallSignals sync warning: ${e::class.java.simpleName}")
            }
            val recent = try {
                conversation.messages(limit = 30)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fetchMessagesSafely(conversation)
            }
            processControlMessages(conversationId, recent, emitLiveCallSignals = true)
        }
    }

    suspend fun sendCallSignal(conversationId: String, signal: CallSignal): Result<String> =
        withContext(ioDispatcher) {
            val client = xmtpEngine.client
                ?: return@withContext Result.failure(
                    IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
                )
            // Buscamos la conversacion dentro de runCatching para que un fallo de red no escape a la corrutina de llamada.
            runCatching {
                val conversation = client.conversations.findConversation(conversationId)
                    ?: throw NoSuchElementException("Conversation not found for ID: $conversationId")

                var lastError: Throwable? = null
                var msgId = ""
                // Reintentamos con sync previo ante contencion transitoria de commits MLS simultaneos.
                for (attempt in 1..3) {
                    try {
                        msgId = conversation.send(
                            signal,
                            SendOptions(contentType = ContentTypeCallSignal)
                        )
                        lastError = null
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                        if (attempt < 3) {
                            try {
                                conversation.sync()
                            } catch (syncEx: Exception) {
                                if (syncEx is CancellationException) throw syncEx
                            }
                            delay(200L * attempt)
                        }
                    }
                }
                if (lastError != null) throw lastError

                recordCallSignalAndRefreshHistory(
                    conversationId = conversationId,
                    record = DecodedCallSignalRecord(
                        messageId = msgId.ifBlank { UUID.randomUUID().toString() },
                        conversationId = conversationId,
                        senderInboxId = client.inboxId,
                        timestampMs = signal.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                        signal = signal
                    ),
                    localInboxId = client.inboxId
                )
                try {
                    conversation.sync()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
                // Procesamos tramas nuevas tras el sync aunque el chat no este abierto en pantalla.
                val recent = try {
                    conversation.messages(limit = 30)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                if (recent.isNotEmpty()) {
                    processControlMessages(conversationId, recent, emitLiveCallSignals = true)
                }
                messageRefreshTrigger.tryEmit(conversationId)
                msgId
            }
        }

    suspend fun sendMessage(conversationId: String, content: String): Result<Unit> = withContext(ioDispatcher) {
        if (content.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Message content cannot be blank"))
        }

        val client = xmtpEngine.client
            ?: return@withContext Result.failure(
                IllegalStateException("XMTP engine is not ready (current state: ${xmtpEngine.state.value})")
            )

        val conversation = client.conversations.findConversation(conversationId)
            ?: return@withContext Result.failure(
                NoSuchElementException("Conversation not found for ID: $conversationId")
            )

        val fallbackId = "opt_" + UUID.randomUUID().toString()
        val senderAddress = client.publicIdentity.identifier

        val (preparedMessageId, pendingMessage) = preparePendingMessage(
            conversation = conversation,
            conversationId = conversationId,
            senderAddress = senderAddress,
            content = content,
            fallbackId = fallbackId
        )

        outgoingMessageEvents.emit(pendingMessage)

        publishAndCommitMessage(
            conversation = conversation,
            pendingMessage = pendingMessage,
            preparedMessageId = preparedMessageId,
            fallbackId = fallbackId,
            content = content
        )
    }

    // ────────────────────────────────────────────────────────────────────────
    //  Internal Utilities & Error Classification
    // ────────────────────────────────────────────────────────────────────────

    private suspend fun resolveConversation(client: Client, conversationId: String): Conversation {
        var conversation = client.conversations.findConversation(conversationId)
        if (conversation == null) {
            try {
                client.conversations.sync()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            }
            conversation = client.conversations.findConversation(conversationId)
        }
        return conversation ?: throw NoSuchElementException("Conversation not found for ID: $conversationId")
    }

    private suspend fun emitLatestDisplayableMessage(conversation: Conversation) {
        val latest = fetchMessagesSafely(conversation)
            .filter { it.isDisplayableUserMessage() }
            .maxByOrNull { it.sentAt?.time ?: (it.sentAtNs / 1_000_000L) }
        if (latest != null && recordSeenId(latest.id)) {
            _incomingMessages.tryEmit(latest)
        }
    }

    private suspend fun fetchMessagesSafely(conversation: Conversation): List<DecodedMessage> {
        return try {
            conversation.messages()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            try {
                conversation.messages()
            } catch (retryEx: CancellationException) {
                throw retryEx
            } catch (retryEx: Exception) {
                Log.w(TAG, "Failed to query cached messages: ${retryEx::class.java.simpleName}")
                emptyList()
            }
        }
    }

    private suspend fun loadHistoricalMessagesSafe(conversation: Conversation, conversationId: String): List<Message> {
        return try {
            conversation.messages()
                .filter { it.isDisplayableUserMessage() }
                .map { it.toDomainMessage() }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "Failed to load message history [conversation=REDACTED]: ${e::class.java.simpleName}")
            emptyList()
        }
    }

    private suspend fun preparePendingMessage(
        conversation: Conversation,
        conversationId: String,
        senderAddress: String,
        content: String,
        fallbackId: String
    ): Pair<String, Message> {
        val preparedMessageId: String = try {
            val prepId = conversation.prepareMessage(content)
            if (prepId.isNotBlank()) prepId else fallbackId
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            fallbackId
        }

        val pendingMessage = Message(
            id = preparedMessageId,
            conversationId = conversationId,
            senderAddress = senderAddress,
            body = content,
            sentAt = System.currentTimeMillis(),
            deliveryStatus = MessageDeliveryStatus.LOCAL_PENDING
        )
        return Pair(preparedMessageId, pendingMessage)
    }

    private suspend fun publishAndCommitMessage(
        conversation: Conversation,
        pendingMessage: Message,
        preparedMessageId: String,
        fallbackId: String,
        content: String
    ): Result<Unit> {
        return try {
            val publishedId = if (preparedMessageId != fallbackId) {
                conversation.publishMessages()
                preparedMessageId
            } else {
                conversation.send(content)
            }

            val publishedMessage = pendingMessage.copy(
                id = publishedId,
                deliveryStatus = MessageDeliveryStatus.PUBLISHED
            )
            Log.i(TAG, "TX COMMITTED [conversation=REDACTED]")
            outgoingMessageEvents.emit(publishedMessage)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to dispatch message [conversation=REDACTED]: ${e::class.java.simpleName}")
            val failedMessage = pendingMessage.copy(
                deliveryStatus = MessageDeliveryStatus.FAILED
            )
            outgoingMessageEvents.emit(failedMessage)
            Result.failure(e)
        }
    }

    private fun calculateExponentialBackoff(attempt: Long): Long {
        val exponent = attempt.coerceAtMost(MAX_BACKOFF_EXPONENT.toLong()).toInt()
        val backoff = INITIAL_BACKOFF_MS * (1L shl exponent)
        return backoff.coerceAtMost(MAX_BACKOFF_MS)
    }

    /**
     * Cancels underlying repository coroutine scope and clears cached reactive flows.
     */
    private fun recordSeenId(id: String): Boolean {
        if (id.isBlank()) return false
        val added = seenMessageIds.add(id)
        if (added) {
            seenMessageStorage.saveSeenIds(seenMessageIds.snapshot())
        }
        return added
    }

    private fun processControlMessages(
        conversationId: String,
        rawMessages: List<DecodedMessage>,
        emitLiveCallSignals: Boolean = false,
        minLiveSignalTimestampMs: Long? = null
    ) {
        if (conversationId.isBlank() || rawMessages.isEmpty()) return
        val localInboxId = xmtpEngine.client?.inboxId.orEmpty()

        val peerReadTs = ReadReceiptPolicy.computePeerLastReadTimestampMs(rawMessages, localInboxId)
        if (peerReadTs != null) {
            _peerReadTimestamps.update { current ->
                val prev = current[conversationId] ?: 0L
                if (peerReadTs > prev) current + (conversationId to peerReadTs) else current
            }
        }

        val localReadTs = ReadReceiptPolicy.computeLocalLastReadTimestampMs(rawMessages, localInboxId)
        if (localReadTs != null) {
            _localReadTimestamps.update { current ->
                val prev = current[conversationId] ?: 0L
                if (localReadTs > prev) current + (conversationId to localReadTs) else current
            }
        }

        val peerNicknameUpdates = rawMessages
            .asSequence()
            .filter { msg ->
                val sender = msg.senderInboxId
                sender.isNotBlank() &&
                    (localInboxId.isBlank() || !sender.equals(localInboxId, ignoreCase = true)) &&
                    msg.isProfileNicknameMessage()
            }
            .sortedBy { it.resolvedTimestampMs() }

        for (msg in peerNicknameUpdates) {
            val nickname = msg.extractProfileNickname()
            if (nickname != null) {
                nicknameStorage.setSharedPeerNickname(msg.senderInboxId, nickname)
            }
        }

        val allCallSignalMessages = rawMessages
            .asSequence()
            .filter { it.isCallSignalMessage() }
            .sortedWith(
                compareBy<DecodedMessage> { it.resolvedTimestampMs() }
                    .thenBy { msg ->
                        msg.extractCallSignal()?.type?.let(CallSignalingPolicy::signalPhaseOrder) ?: Int.MAX_VALUE
                    }
            )
            .toList()

        if (allCallSignalMessages.isNotEmpty()) {
            val convMap = callSignalRecordsByConv.getOrPut(conversationId) { LinkedHashMap() }
            var changed = false
            synchronized(convMap) {
                for (msg in allCallSignalMessages) {
                    val parsed = msg.extractCallSignal() ?: continue
                    val key = msg.id.ifBlank { "${parsed.callId}_${parsed.type.name}_${parsed.timestampMs}" }
                    val ts = msg.resolvedTimestampMs().takeIf { it > 0L } ?: parsed.timestampMs
                    val rec = DecodedCallSignalRecord(
                        messageId = key,
                        conversationId = conversationId,
                        senderInboxId = msg.senderInboxId,
                        timestampMs = ts,
                        signal = parsed
                    )
                    if (convMap.put(key, rec) != rec) {
                        changed = true
                    }
                }
                if (changed) {
                    val events = CallHistoryPolicy.buildCallEvents(convMap.values, localInboxId)
                    _callEventsByConversation.update { current -> current + (conversationId to events) }
                }
            }
        }

        if (!emitLiveCallSignals) {
            // Marcamos como ya vistas las senales historicas cargadas de cache para no reemitirlas como llamadas nuevas.
            for (msg in allCallSignalMessages) {
                if (msg.id.isNotBlank()) {
                    processedCallSignalIds.add(msg.id)
                }
            }
            return
        }

        // Descartamos ofertas que ya tienen respuesta o fin en el historial (incluyendo REJECT/HANGUP propios).
        val resolvedCallIds = HashSet<String>()
        var latestPeerOfferCallId: String? = null
        val knownRecords = callSignalRecordsByConv[conversationId]?.let { map ->
            synchronized(map) { map.values.toList() }
        }.orEmpty()
        for (rec in knownRecords) {
            val parsed = rec.signal
            if (parsed.type != com.example.thesis.xmtp.CallSignalType.OFFER) {
                if (parsed.type != com.example.thesis.xmtp.CallSignalType.ICE_BATCH) {
                    resolvedCallIds.add(parsed.callId)
                }
            } else {
                val sender = rec.senderInboxId
                val isFromPeer = sender.isNotBlank() &&
                    (localInboxId.isBlank() || !sender.equals(localInboxId, ignoreCase = true))
                if (isFromPeer) {
                    latestPeerOfferCallId = parsed.callId
                } else {
                    resolvedCallIds.add(parsed.callId)
                }
            }
        }

        for (msg in allCallSignalMessages) {
            val msgId = msg.id
            val sender = msg.senderInboxId
            val isFromPeer = sender.isNotBlank() &&
                (localInboxId.isBlank() || !sender.equals(localInboxId, ignoreCase = true))
            if (!isFromPeer) continue

            val parsed = msg.extractCallSignal() ?: continue
            val signalTs = msg.resolvedTimestampMs().takeIf { it > 0L } ?: parsed.timestampMs
            // Descartamos senales historicas de sesiones pasadas para no reabrir llamadas viejas al entrar al chat.
            if (minLiveSignalTimestampMs != null && signalTs < minLiveSignalTimestampMs) {
                if (msgId.isNotBlank()) {
                    processedCallSignalIds.add(msgId)
                }
                continue
            }

            // Evitamos reemitir la misma senal entre el stream global, el stream del chat y el worker.
            val shouldEmit = if (msgId.isNotBlank()) processedCallSignalIds.add(msgId) else true
            if (!shouldEmit) continue

            if (parsed.type == com.example.thesis.xmtp.CallSignalType.OFFER) {
                if (parsed.callId in resolvedCallIds) continue
                if (latestPeerOfferCallId != null && parsed.callId != latestPeerOfferCallId) continue
            }
            _incomingCallSignals.tryEmit(
                IncomingCallSignal(
                    messageId = msgId,
                    conversationId = conversationId,
                    senderInboxId = sender,
                    sentAtMs = signalTs,
                    signal = parsed
                )
            )
        }
    }

    private fun recordCallSignalAndRefreshHistory(
        conversationId: String,
        record: DecodedCallSignalRecord,
        localInboxId: String
    ) {
        if (conversationId.isBlank()) return
        val convMap = callSignalRecordsByConv.getOrPut(conversationId) { LinkedHashMap() }
        synchronized(convMap) {
            convMap[record.messageId] = record
            val events = CallHistoryPolicy.buildCallEvents(convMap.values, localInboxId)
            _callEventsByConversation.update { current -> current + (conversationId to events) }
        }
    }

    private fun recordSeenIdsBatch(ids: Collection<String>) {
        if (seenMessageIds.addAll(ids)) {
            seenMessageStorage.saveSeenIds(seenMessageIds.snapshot())
        }
    }

    override fun close() {
        // Conservamos el estado persistido en disco entre cierres de ciclo; solo resetNotificationBaseline() lo borra en GDPR Shred.
        hasSeededMessageBaseline = false
        seenMessageIds.clear()
        processedCallSignalIds.clear()
        repositoryJob.cancel()
        messageFlows.clear()
    }

    companion object {
        private const val TAG = "ConversationRepository"
        private const val CHANNEL_BUFFER_CAPACITY = 64
        private const val INITIAL_BACKOFF_MS = 500L
        private const val MAX_BACKOFF_MS = 10_000L
        private const val MAX_BACKOFF_EXPONENT = 5
        private const val MAX_RECONNECT_ATTEMPTS = 5L
        private const val STOP_TIMEOUT_MILLIS = 5_000L
        private const val MAX_DEDUPLICATOR_CAPACITY = 512
    }
}

// ────────────────────────────────────────────────────────────────────────────
//  Bounded LRU Deduplicator (Prevents OOM)
// ────────────────────────────────────────────────────────────────────────────

/**
 * Thread-safe bounded LRU deduplicator preventing in-memory heap leaks over long-running streams.
 */
private class BoundedIdDeduplicator(private val maxSize: Int) {
    private val set: MutableSet<String> = Collections.synchronizedSet(
        Collections.newSetFromMap(
            object : LinkedHashMap<String, Boolean>(maxSize, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean {
                    return size > maxSize
                }
            }
        )
    )

    fun add(id: String): Boolean = set.add(id)

    fun addAll(ids: Collection<String>): Boolean {
        if (ids.isEmpty()) return false
        var addedAny = false
        synchronized(set) {
            ids.forEach { id ->
                if (id.isNotBlank() && set.add(id)) {
                    addedAny = true
                }
            }
        }
        return addedAny
    }

    fun snapshot(): List<String> = synchronized(set) { set.toList() }

    fun clear() = set.clear()
}

// ────────────────────────────────────────────────────────────────────────────
//  Domain Models (Clean Architecture)
// ────────────────────────────────────────────────────────────────────────────

/**
 * Domain representation of a chat message for Jetpack Compose UI rendering.
 * Decouples presentation components from libxmtp native C/Rust internals.
 */
data class Message(
    val id: String,
    val conversationId: String,
    val senderAddress: String,
    val body: String,
    val sentAt: Long,
    val deliveryStatus: MessageDeliveryStatus = MessageDeliveryStatus.PUBLISHED
)

/**
 * Delivery status for optimistic message dispatch and UI state rendering.
 */
enum class MessageDeliveryStatus {
    /** Stored locally; in flight across MLS ratchet and network transport. */
    LOCAL_PENDING,

    /** Successfully confirmed and committed to the XMTP ledger. */
    PUBLISHED,

    /** Network failure or native MLS ratchet encryption error. */
    FAILED
}

/**
 * Maps a libxmtp [DecodedMessage] into a clean domain [Message].
 */
fun DecodedMessage.toDomainMessage(): Message {
    val voicePreview = extractVoiceNote()?.let { VoiceNoteCodec.formatFallbackPreview(it.durationMs) }
    val mediaPreview = extractMediaAttachment()?.let { MediaAttachmentCodec.formatFallbackPreview(it) }
    return Message(
        id = id ?: "",
        conversationId = conversationId ?: "",
        senderAddress = senderInboxId ?: "",
        body = voicePreview ?: mediaPreview ?: body ?: "",
        sentAt = sentAt?.time ?: (sentAtNs / 1_000_000L),
        deliveryStatus = when (deliveryStatus) {
            DecodedMessage.MessageDeliveryStatus.PUBLISHED -> MessageDeliveryStatus.PUBLISHED
            DecodedMessage.MessageDeliveryStatus.UNPUBLISHED -> MessageDeliveryStatus.LOCAL_PENDING
            DecodedMessage.MessageDeliveryStatus.FAILED -> MessageDeliveryStatus.FAILED
            DecodedMessage.MessageDeliveryStatus.ALL -> MessageDeliveryStatus.PUBLISHED
        }
    )
}


/**
 * Typealias providing backwards-compatibility for callers referring to [DecodedMessage].
 */
typealias DecryptedMessage = DecodedMessage

/**
 * Returns true only for user-authored displayable text messages, excluding XMTP v4
 * MLS protocol/transcript control messages such as `xmtp.org/group_updated:1.0`.
 */
internal fun DecodedMessage.isDisplayableUserMessage(): Boolean {
    if (isVoiceNoteMessage() || isMediaAttachmentMessage()) return true
    val contentType = runCatching { encodedContent.type }.getOrNull()
    if (contentType != null) {
        val typeId = runCatching { contentType.typeId }.getOrNull().orEmpty()
        val authorityId = runCatching { contentType.authorityId }.getOrNull().orEmpty()
        if (typeId.isNotEmpty() &&
            !(authorityId == ContentTypeText.authorityId && typeId == ContentTypeText.typeId)
        ) {
            return false
        }
    }
    val decoded = runCatching { content<Any>() }.getOrNull()
    if (decoded is GroupUpdated || decoded is ReadReceipt || decoded is ProfileNickname || decoded is CallSignal) {
        return false
    }
    val text = runCatching { body }.getOrNull()
    return !text.isNullOrBlank()
}

internal fun DecodedMessage.resolvedTimestampMs(): Long {
    val dateMs = runCatching { sentAt?.time }.getOrNull()
    if (dateMs != null && dateMs > 0L) return dateMs
    val ns = runCatching { sentAtNs }.getOrDefault(0L)
    return if (ns > 0L) ns / 1_000_000L else 0L
}

internal fun DecodedMessage.isReadReceiptMessage(): Boolean {
    val ct = runCatching { encodedContent.type }.getOrNull()
    val authority = ct?.let { runCatching { it.authorityId }.getOrNull() }.orEmpty()
    val typeId = ct?.let { runCatching { it.typeId }.getOrNull() }.orEmpty()
    if (authority == ContentTypeReadReceipt.authorityId && typeId == ContentTypeReadReceipt.typeId) {
        return true
    }
    return runCatching { content<Any>() }.getOrNull() is ReadReceipt
}

internal fun DecodedMessage.isProfileNicknameMessage(): Boolean {
    val ct = runCatching { encodedContent.type }.getOrNull()
    val authority = ct?.let { runCatching { it.authorityId }.getOrNull() }.orEmpty()
    val typeId = ct?.let { runCatching { it.typeId }.getOrNull() }.orEmpty()
    if (authority == ContentTypeProfileNickname.authorityId && typeId == ContentTypeProfileNickname.typeId) {
        return true
    }
    return runCatching { content<Any>() }.getOrNull() is ProfileNickname
}

internal fun DecodedMessage.extractProfileNickname(): String? {
    if (!isProfileNicknameMessage()) return null
    val decoded = runCatching { content<Any>() }.getOrNull() as? ProfileNickname
    if (decoded != null) {
        return NicknamePolicy.sanitize(decoded.nickname)
    }
    val rawUtf8 = runCatching { encodedContent.content.toStringUtf8() }.getOrNull()
    return NicknamePolicy.sanitize(rawUtf8)
}

internal fun DecodedMessage.isCallSignalMessage(): Boolean {
    val ct = runCatching { encodedContent.type }.getOrNull()
    val authority = ct?.let { runCatching { it.authorityId }.getOrNull() }.orEmpty()
    val typeId = ct?.let { runCatching { it.typeId }.getOrNull() }.orEmpty()
    if (authority == ContentTypeCallSignal.authorityId && typeId == ContentTypeCallSignal.typeId) {
        return true
    }
    return runCatching { content<Any>() }.getOrNull() is CallSignal
}

internal fun DecodedMessage.extractCallSignal(): CallSignal? {
    if (!isCallSignalMessage()) return null
    val decoded = runCatching { content<Any>() }.getOrNull() as? CallSignal
    if (decoded != null) return decoded
    val rawBytes = runCatching { encodedContent.content.toByteArray() }.getOrNull() ?: return null
    return runCatching { CallSignalCodec.decodeBytes(rawBytes) }.getOrNull()
}

internal fun DecodedMessage.isVoiceNoteMessage(): Boolean {
    val ct = runCatching { encodedContent.type }.getOrNull()
    val authority = ct?.let { runCatching { it.authorityId }.getOrNull() }.orEmpty()
    val typeId = ct?.let { runCatching { it.typeId }.getOrNull() }.orEmpty()
    if (authority == ContentTypeVoiceNote.authorityId && typeId == ContentTypeVoiceNote.typeId) {
        return true
    }
    return runCatching { content<Any>() }.getOrNull() is VoiceNote
}

internal fun DecodedMessage.extractVoiceNote(): VoiceNote? {
    if (!isVoiceNoteMessage()) return null
    val decoded = runCatching { content<Any>() }.getOrNull() as? VoiceNote
    if (decoded != null) return decoded
    val rawBytes = runCatching { encodedContent.content.toByteArray() }.getOrNull() ?: return null
    return runCatching { VoiceNoteCodec.decodeBytes(rawBytes) }.getOrNull()
}

internal fun DecodedMessage.isMediaAttachmentMessage(): Boolean {
    val ct = runCatching { encodedContent.type }.getOrNull()
    val authority = ct?.let { runCatching { it.authorityId }.getOrNull() }.orEmpty()
    val typeId = ct?.let { runCatching { it.typeId }.getOrNull() }.orEmpty()
    if ((authority == ContentTypeMediaAttachment.authorityId && typeId == ContentTypeMediaAttachment.typeId) ||
        (authority == ContentTypeAttachment.authorityId && typeId == ContentTypeAttachment.typeId)
    ) {
        return true
    }
    val decoded = runCatching { content<Any>() }.getOrNull()
    return decoded is MediaAttachment || decoded is Attachment
}

internal fun DecodedMessage.extractMediaAttachment(): MediaAttachment? {
    if (!isMediaAttachmentMessage()) return null
    val decoded = runCatching { content<Any>() }.getOrNull()
    if (decoded is MediaAttachment) return decoded
    if (decoded is Attachment) {
        val raw = decoded.data.toByteArray()
        if (raw.isEmpty() || raw.size > MediaAttachmentCodec.MAX_MEDIA_BYTES) return null
        return MediaAttachment(
            fileName = MediaAttachmentCodec.sanitizeFileName(decoded.filename),
            mimeType = decoded.mimeType.ifBlank { "application/octet-stream" },
            sha256Hex = CryptoUtils.sha256Hex(raw),
            dataBytes = raw
        )
    }
    val ct = runCatching { encodedContent.type }.getOrNull()
    val authority = ct?.let { runCatching { it.authorityId }.getOrNull() }.orEmpty()
    val typeId = ct?.let { runCatching { it.typeId }.getOrNull() }.orEmpty()
    if (authority == ContentTypeAttachment.authorityId && typeId == ContentTypeAttachment.typeId) {
        val decodedStd = runCatching { AttachmentCodec().decode(encodedContent) }.getOrNull() ?: return null
        val raw = decodedStd.data.toByteArray()
        if (raw.isEmpty() || raw.size > MediaAttachmentCodec.MAX_MEDIA_BYTES) return null
        return MediaAttachment(
            fileName = MediaAttachmentCodec.sanitizeFileName(decodedStd.filename),
            mimeType = decodedStd.mimeType.ifBlank { "application/octet-stream" },
            sha256Hex = CryptoUtils.sha256Hex(raw),
            dataBytes = raw
        )
    }
    val rawBytes = runCatching { encodedContent.content.toByteArray() }.getOrNull() ?: return null
    return runCatching { MediaAttachmentCodec.decodeBytes(rawBytes) }.getOrNull()
}

val DecodedMessage.senderAddress: String
    get() = senderInboxId
