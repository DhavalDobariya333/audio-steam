package com.audiostream.chat

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

class ChatActivity : AppCompatActivity(), ChatSocketManager.Listener, WebRtcCallManager.StateListener {
    companion object {
        const val EXTRA_CLIENT_ID = "client_id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ONLINE = "online"
        const val EXTRA_LAST_SEEN = "last_seen"
    }

    private val api = ChatApiClient()
    private val handler = Handler(Looper.getMainLooper())
    private val messages = mutableListOf<ChatMessage>()
    private lateinit var adapter: MessageAdapter
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var rv: RecyclerView
    private lateinit var etMessage: EditText
    private lateinit var tvSubtitle: TextView
    private lateinit var viewOnline: View
    private lateinit var tvConnPill: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var barContext: View
    private lateinit var tvContextTitle: TextView
    private lateinit var tvContextPreview: TextView
    private lateinit var headerNormal: View
    private lateinit var headerSearch: View
    private lateinit var etSearch: EditText
    private lateinit var tvSearchCount: TextView
    private lateinit var scrollQuickReplies: View
    private lateinit var layoutQuickReplies: LinearLayout
    private lateinit var barCallBanner: View
    private lateinit var tvCallBannerText: TextView
    private lateinit var btnBannerAccept: View
    private lateinit var btnBannerDecline: View

    private var pendingCallAction: (() -> Unit)? = null
    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingCallAction?.invoke()
        } else {
            Toast.makeText(this, "Microphone permission is required for calls", Toast.LENGTH_SHORT).show()
        }
        pendingCallAction = null
    }

    private var clientId = ""
    private var peerTitle = ""
    private var peerOnline = false
    private var peerLastSeen = ""
    private var peerTyping = false
    private var hasMore = false
    private var loadingMore = false
    private var replyingTo: ChatMessage? = null
    private var editingMsg: ChatMessage? = null
    private var searchQuery = ""
    private var lastTypingSentAt = 0L

    private val clearPeerTyping = Runnable {
        peerTyping = false
        updateHeaderSubtitle()
    }
    private val stopMyTyping = Runnable {
        ChatSocketManager.sendTyping(clientId, false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)

        clientId = intent.getStringExtra(EXTRA_CLIENT_ID).orEmpty().ifBlank { ChatPrefs.getClientId(this) }
        peerTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
            .ifBlank { if (BuildConfig.IS_ADMIN) "Client" else getString(R.string.support_name) }
        peerOnline = intent.getBooleanExtra(EXTRA_ONLINE, false)
        peerLastSeen = intent.getStringExtra(EXTRA_LAST_SEEN).orEmpty()

        val btnBack = findViewById<ImageButton>(R.id.btnBack)
        val tvAvatar = findViewById<TextView>(R.id.tvHeaderAvatar)
        val tvTitle = findViewById<TextView>(R.id.tvHeaderTitle)
        tvSubtitle = findViewById(R.id.tvHeaderSubtitle)
        viewOnline = findViewById(R.id.viewHeaderOnline)
        tvConnPill = findViewById(R.id.tvConnPill)
        tvEmpty = findViewById(R.id.tvEmptyChat)
        rv = findViewById(R.id.rvMessages)
        etMessage = findViewById(R.id.etMessage)
        barContext = findViewById(R.id.barContext)
        tvContextTitle = findViewById(R.id.tvContextTitle)
        tvContextPreview = findViewById(R.id.tvContextPreview)
        headerNormal = findViewById(R.id.headerNormal)
        headerSearch = findViewById(R.id.headerSearch)
        etSearch = findViewById(R.id.etSearch)
        tvSearchCount = findViewById(R.id.tvSearchCount)
        scrollQuickReplies = findViewById(R.id.scrollQuickReplies)
        layoutQuickReplies = findViewById(R.id.layoutQuickReplies)
        barCallBanner = findViewById(R.id.barCallBanner)
        tvCallBannerText = findViewById(R.id.tvCallBannerText)
        btnBannerAccept = findViewById(R.id.btnBannerAccept)
        btnBannerDecline = findViewById(R.id.btnBannerDecline)

        val btnCall = findViewById<ImageButton>(R.id.btnCall)
        val btnQuick = findViewById<ImageButton>(R.id.btnQuickReplies)
        val btnSend = findViewById<ImageButton>(R.id.btnSend)

        WebRtcCallManager.init(this)
        btnCall.setOnClickListener { initiateVoiceCall() }
        barCallBanner.setOnClickListener {
            if (WebRtcCallManager.hasActiveCall()) {
                startActivity(Intent(this, CallActivity::class.java))
            }
        }
        btnBannerAccept.setOnClickListener {
            ensureMicThen {
                WebRtcCallManager.acceptIncomingCall(this)
                startActivity(Intent(this, CallActivity::class.java))
            }
        }
        btnBannerDecline.setOnClickListener {
            WebRtcCallManager.declineIncomingCall(this, "")
        }

        btnBack.visibility = if (BuildConfig.IS_ADMIN) View.VISIBLE else View.GONE
        btnBack.setOnClickListener { finish() }

        tvTitle.text = peerTitle
        tvAvatar.text = peerTitle.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "S"
        updateHeaderSubtitle()

        adapter = MessageAdapter(
            isAdmin = BuildConfig.IS_ADMIN,
            onLongPress = { showMessageActions(it) },
            onRetryClick = { retryFailedMessage(it) },
            onCallBackClick = { initiateVoiceCall() },
            onPlayRecordingClick = { playCallRecording(it) },
            onSaveRecordingClick = { saveCallRecording(it) }
        )
        layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        rv.layoutManager = layoutManager
        rv.adapter = adapter
        attachSwipeToReply()
        attachPagination()

        // Load cached messages immediately for instant zero-lag startup
        val cached = ChatPrefs.getCachedMessages(this, clientId)
        if (cached.isNotEmpty()) {
            messages.addAll(cached)
            refreshList(scrollToBottom = true)
        }

        // Context bar close (cancel reply/edit)
        findViewById<ImageButton>(R.id.btnContextClose).setOnClickListener { clearContextBar() }

        // Search toggle
        findViewById<ImageButton>(R.id.btnSearch).setOnClickListener {
            headerNormal.visibility = View.GONE
            headerSearch.visibility = View.VISIBLE
            etSearch.requestFocus()
        }
        findViewById<ImageButton>(R.id.btnSearchClose).setOnClickListener {
            searchQuery = ""
            etSearch.setText("")
            tvSearchCount.text = ""
            headerSearch.visibility = View.GONE
            headerNormal.visibility = View.VISIBLE
            refreshList(scrollToBottom = false)
        }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                refreshList(scrollToBottom = false)
                val matches = adapter.findMatchPositions(searchQuery)
                tvSearchCount.text = if (searchQuery.isBlank()) "" else "${matches.size}"
                matches.lastOrNull()?.let { rv.scrollToPosition(it) }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        // Overflow menu
        findViewById<ImageButton>(R.id.btnMenu).setOnClickListener { showChatMenu(it) }

        // Admin quick replies toggle
        if (BuildConfig.IS_ADMIN) {
            btnQuick.visibility = View.VISIBLE
            btnQuick.setOnClickListener {
                if (scrollQuickReplies.visibility == View.VISIBLE) {
                    scrollQuickReplies.visibility = View.GONE
                } else {
                    populateQuickReplies()
                    scrollQuickReplies.visibility = View.VISIBLE
                }
            }
        }

        // Typing emitter
        etMessage.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val hasText = !s.isNullOrBlank()
                if (hasText && editingMsg == null) {
                    val now = System.currentTimeMillis()
                    if (now - lastTypingSentAt > 1800L) {
                        lastTypingSentAt = now
                        ChatSocketManager.sendTyping(clientId, true)
                    }
                    handler.removeCallbacks(stopMyTyping)
                    handler.postDelayed(stopMyTyping, 2500L)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        // Send button with subtle scale bounce + haptic feedback
        btnSend.setOnClickListener { v ->
            val text = etMessage.text?.toString()?.trim().orEmpty()
            if (text.isEmpty()) return@setOnClickListener
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            v.animate().scaleX(0.88f).scaleY(0.88f).setDuration(70).withEndAction {
                v.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
            }.start()

            val editTarget = editingMsg
            if (editTarget != null) {
                submitEdit(editTarget, text)
            } else {
                submitNewMessage(text)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ChatSocketManager.setActiveChatClientId(clientId)
        ChatSocketManager.addListener(this)
        WebRtcCallManager.setAppForeground(true)
        WebRtcCallManager.addListener(this)
        ChatKeepAliveService.start(this)
        ChatNotificationHelper.clearConversation(this, clientId)
        updateConnPill(ChatSocketManager.isConnected())
        if (!BuildConfig.IS_ADMIN) {
            peerOnline = ChatSocketManager.isAdminOnline()
            peerLastSeen = ChatSocketManager.getAdminLastSeenAt()
            updateHeaderSubtitle()
        }
        loadLatestMessages()
    }

    override fun onPause() {
        ChatSocketManager.sendTyping(clientId, false)
        if (ChatSocketManager.getActiveChatClientId() == clientId) {
            ChatSocketManager.setActiveChatClientId("")
        }
        ChatSocketManager.removeListener(this)
        WebRtcCallManager.removeListener(this)
        WebRtcCallManager.setAppForeground(false)
        super.onPause()
    }

    private fun ensureMicThen(action: () -> Unit) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingCallAction = action
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun initiateVoiceCall() {
        if (WebRtcCallManager.hasActiveCall()) {
            startActivity(Intent(this, CallActivity::class.java))
            return
        }
        if (!peerOnline) {
            Toast.makeText(this, "$peerTitle is offline — send a message instead", Toast.LENGTH_SHORT).show()
            return
        }
        ensureMicThen {
            if (WebRtcCallManager.startOutgoingCall(this, clientId, peerTitle)) {
                startActivity(Intent(this, CallActivity::class.java))
            }
        }
    }

    override fun onCallStateChanged(state: CallState) {
        when (state.phase) {
            CallUiPhase.INCOMING_RINGING -> {
                barCallBanner.visibility = View.VISIBLE
                tvCallBannerText.text = "Incoming voice · ${state.peerName}"
                btnBannerAccept.visibility = View.VISIBLE
                btnBannerDecline.visibility = View.VISIBLE
            }
            CallUiPhase.OUTGOING_RINGING,
            CallUiPhase.CONNECTING,
            CallUiPhase.RECONNECTING,
            CallUiPhase.ACTIVE -> {
                barCallBanner.visibility = View.VISIBLE
                val recTag = if (state.isRecording || state.peerRecording) " · ● REC" else ""
                tvCallBannerText.text = if (state.phase == CallUiPhase.ACTIVE) {
                    "Voice active$recTag · ${state.qualityLabel} · Tap to open"
                } else {
                    "${state.qualityLabel}$recTag · Tap to open"
                }
                btnBannerAccept.visibility = View.GONE
                btnBannerDecline.visibility = View.GONE
            }
            else -> {
                barCallBanner.visibility = View.GONE
            }
        }
    }

    override fun onConnectionChanged(connected: Boolean) {
        updateConnPill(connected)
        if (connected) {
            loadLatestMessages()
        }
    }

    override fun onEvent(type: String, json: JSONObject) {
        when (type) {
            "hello" -> {
                if (BuildConfig.IS_ADMIN) {
                    peerOnline = ChatSocketManager.isClientOnline(clientId)
                } else {
                    peerOnline = json.optBoolean("admin_online", peerOnline)
                    peerLastSeen = json.optString("admin_last_seen_at", peerLastSeen)
                }
                updateHeaderSubtitle()
            }
            "presence" -> {
                if (BuildConfig.IS_ADMIN && json.optString("client_id") == clientId) {
                    peerOnline = json.optBoolean("online", false)
                    peerLastSeen = json.optString("last_seen_at", peerLastSeen)
                    updateHeaderSubtitle()
                }
            }
            "admin_presence" -> {
                if (!BuildConfig.IS_ADMIN) {
                    peerOnline = json.optBoolean("online", false)
                    peerLastSeen = json.optString("last_seen_at", peerLastSeen)
                    updateHeaderSubtitle()
                }
            }
            "typing" -> {
                val from = json.optString("from", "")
                val cid = json.optString("client_id", "")
                val matches = if (BuildConfig.IS_ADMIN) (from == "client" && cid == clientId) else (from == "admin")
                if (matches) {
                    peerTyping = json.optBoolean("is_typing", false)
                    handler.removeCallbacks(clearPeerTyping)
                    if (peerTyping) handler.postDelayed(clearPeerTyping, 4000L)
                    updateHeaderSubtitle()
                }
            }
            "new_message", "message_ack" -> {
                val msgObj = json.optJSONObject("message") ?: return
                val incoming = ChatMessage.fromJson(msgObj)
                if (incoming.clientId != clientId) return
                val tempId = json.optString("temp_id", "")
                upsertMessage(incoming, tempId)
                if (!incoming.isMine(BuildConfig.IS_ADMIN)) {
                    markReadNow()
                }
            }
            "messages_delivered" -> {
                if (json.optString("client_id") != clientId) return
                val ts = json.optString("delivered_at", ChatTime.nowIso())
                var changed = false
                for (i in messages.indices) {
                    val m = messages[i]
                    if (m.isMine(BuildConfig.IS_ADMIN) && m.deliveredAt.isBlank()) {
                        messages[i] = m.copy(deliveredAt = ts)
                        changed = true
                    }
                }
                if (changed) refreshList(scrollToBottom = false)
            }
            "messages_read" -> {
                if (json.optString("client_id") != clientId) return
                val by = json.optString("by", "")
                val peerReadMine = if (BuildConfig.IS_ADMIN) by == "client" else by == "admin"
                if (peerReadMine) {
                    val ts = json.optString("read_at", ChatTime.nowIso())
                    for (i in messages.indices) {
                        val m = messages[i]
                        if (m.isMine(BuildConfig.IS_ADMIN) && m.readAt.isBlank()) {
                            messages[i] = m.copy(readAt = ts, deliveredAt = m.deliveredAt.ifBlank { ts })
                        }
                    }
                    refreshList(scrollToBottom = false)
                }
            }
            "message_edited", "message_reaction" -> {
                val msgObj = json.optJSONObject("message") ?: return
                val updated = ChatMessage.fromJson(msgObj)
                if (updated.clientId != clientId) return
                upsertMessage(updated, "")
            }
            "message_deleted" -> {
                if (json.optString("client_id") != clientId) return
                val id = json.optString("message_id", "")
                val delAt = json.optString("deleted_at", ChatTime.nowIso())
                val idx = messages.indexOfFirst { it.messageId == id }
                if (idx >= 0) {
                    messages[idx] = messages[idx].copy(text = "", deletedAt = delAt, reactions = emptyMap())
                    refreshList(scrollToBottom = false)
                }
            }
            "chat_cleared" -> {
                if (json.optString("client_id") == clientId) {
                    messages.clear()
                    ChatPrefs.clearCachedMessages(this, clientId)
                    refreshList(scrollToBottom = false)
                }
            }
        }
    }

    private fun updateConnPill(connected: Boolean) {
        tvConnPill.visibility = if (connected) View.GONE else View.VISIBLE
        if (!connected) tvConnPill.text = getString(R.string.connecting)
    }

    private fun updateHeaderSubtitle() {
        viewOnline.visibility = if (peerOnline) View.VISIBLE else View.GONE
        tvSubtitle.text = when {
            peerTyping -> getString(R.string.typing)
            peerOnline -> getString(R.string.online)
            peerLastSeen.isNotBlank() -> ChatTime.formatLastSeen(peerLastSeen)
            else -> "Offline"
        }
        val colorRes = when {
            peerTyping || peerOnline -> R.color.chat_online
            else -> R.color.chat_text_secondary
        }
        tvSubtitle.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun loadLatestMessages() {
        lifecycleScope.launch {
            val res = api.getMessages(ChatPrefs.getServerUrl(this@ChatActivity), ChatPrefs.getToken(this@ChatActivity), clientId, limit = 60)
            val page = res.data
            if (res.ok && page != null) {
                hasMore = page.hasMore
                peerOnline = page.peerOnline
                peerLastSeen = page.peerLastSeenAt
                updateHeaderSubtitle()

                // Keep any unsent local pending items on top of synced history
                val pending = messages.filter { it.localState == "pending" || it.localState == "failed" }
                messages.clear()
                messages.addAll(page.messages)
                for (p in pending) {
                    if (messages.none { it.tempId == p.tempId && p.tempId.isNotBlank() }) {
                        messages.add(p)
                    }
                }
                refreshList(scrollToBottom = true)
                markReadNow()
            }
        }
    }

    private fun loadOlderMessages() {
        if (!hasMore || loadingMore) return
        val firstId = messages.firstOrNull { it.id > 0L }?.id ?: return
        loadingMore = true
        lifecycleScope.launch {
            val res = api.getMessages(
                ChatPrefs.getServerUrl(this@ChatActivity),
                ChatPrefs.getToken(this@ChatActivity),
                clientId,
                limit = 50,
                beforeId = firstId
            )
            loadingMore = false
            val page = res.data
            if (res.ok && page != null) {
                hasMore = page.hasMore
                if (page.messages.isNotEmpty()) {
                    val prevFirst = layoutManager.findFirstVisibleItemPosition()
                    val existingIds = messages.map { it.messageId }.toSet()
                    val prepend = page.messages.filter { it.messageId !in existingIds }
                    messages.addAll(0, prepend)
                    refreshList(scrollToBottom = false)
                    rv.scrollToPosition((prevFirst + prepend.size).coerceAtLeast(0))
                }
            }
        }
    }

    private fun markReadNow() {
        ChatSocketManager.sendMarkRead(clientId)
        lifecycleScope.launch {
            api.markRead(ChatPrefs.getServerUrl(this@ChatActivity), ChatPrefs.getToken(this@ChatActivity), clientId)
        }
    }

    private fun submitNewMessage(text: String) {
        val tempId = "tmp_${UUID.randomUUID()}"
        val reply = replyingTo
        val direction = if (BuildConfig.IS_ADMIN) "out" else "in"
        val sender = if (BuildConfig.IS_ADMIN) "Support" else ChatPrefs.getDisplayName(this)
        val optimistic = ChatMessage(
            messageId = tempId,
            clientId = clientId,
            direction = direction,
            sender = sender,
            text = text,
            createdAt = ChatTime.nowIso(),
            replyToId = reply?.messageId.orEmpty(),
            replyPreview = reply?.text?.take(120).orEmpty(),
            tempId = tempId,
            localState = "pending"
        )
        messages.add(optimistic)
        etMessage.setText("")
        clearContextBar()
        ChatSocketManager.sendTyping(clientId, false)
        refreshList(scrollToBottom = true)

        ChatPrefs.enqueueOutbox(
            this,
            PendingOutboxItem(
                tempId = tempId,
                clientId = clientId,
                text = text,
                replyToId = optimistic.replyToId,
                replyPreview = optimistic.replyPreview,
                createdAt = optimistic.createdAt
            )
        )

        val sentWs = ChatSocketManager.sendMessage(clientId, text, tempId, optimistic.replyToId)
        if (!sentWs) {
            lifecycleScope.launch {
                val res = api.sendMessage(
                    ChatPrefs.getServerUrl(this@ChatActivity),
                    ChatPrefs.getToken(this@ChatActivity),
                    clientId,
                    text,
                    tempId,
                    optimistic.replyToId
                )
                if (res.ok && res.data != null) {
                    ChatPrefs.removeOutbox(this@ChatActivity, tempId)
                    upsertMessage(res.data, tempId)
                } else {
                    val idx = messages.indexOfFirst { it.tempId == tempId }
                    if (idx >= 0) {
                        messages[idx] = messages[idx].copy(localState = "failed")
                        refreshList(scrollToBottom = false)
                    }
                }
            }
        }
    }

    private fun retryFailedMessage(m: ChatMessage) {
        val idx = messages.indexOfFirst { it.tempId == m.tempId && m.tempId.isNotBlank() }
        if (idx >= 0) {
            messages[idx] = m.copy(localState = "pending")
            refreshList(scrollToBottom = false)
        }
        val sentWs = ChatSocketManager.sendMessage(clientId, m.text, m.tempId, m.replyToId)
        if (!sentWs) {
            lifecycleScope.launch {
                val res = api.sendMessage(
                    ChatPrefs.getServerUrl(this@ChatActivity),
                    ChatPrefs.getToken(this@ChatActivity),
                    clientId,
                    m.text,
                    m.tempId,
                    m.replyToId
                )
                if (res.ok && res.data != null) {
                    ChatPrefs.removeOutbox(this@ChatActivity, m.tempId)
                    upsertMessage(res.data, m.tempId)
                } else if (idx >= 0 && idx < messages.size) {
                    messages[idx] = messages[idx].copy(localState = "failed")
                    refreshList(scrollToBottom = false)
                }
            }
        }
    }

    private fun submitEdit(target: ChatMessage, newText: String) {
        etMessage.setText("")
        clearContextBar()
        val sentWs = ChatSocketManager.sendEdit(target.messageId, newText)
        if (!sentWs) {
            lifecycleScope.launch {
                val res = api.editMessage(ChatPrefs.getServerUrl(this@ChatActivity), ChatPrefs.getToken(this@ChatActivity), target.messageId, newText)
                if (res.ok && res.data != null) upsertMessage(res.data, "")
            }
        }
    }

    private fun upsertMessage(incoming: ChatMessage, tempId: String) {
        val matchIdx = messages.indexOfFirst {
            (incoming.messageId.isNotBlank() && it.messageId == incoming.messageId) ||
                (tempId.isNotBlank() && it.tempId == tempId)
        }
        val wasNearBottom = layoutManager.findLastVisibleItemPosition() >= adapter.itemCount - 3
        if (matchIdx >= 0) {
            messages[matchIdx] = incoming.copy(localState = "")
        } else {
            messages.add(incoming.copy(localState = ""))
        }
        refreshList(scrollToBottom = wasNearBottom || incoming.isMine(BuildConfig.IS_ADMIN))
    }

    private fun refreshList(scrollToBottom: Boolean) {
        adapter.submitMessages(messages, searchQuery)
        tvEmpty.visibility = if (messages.isEmpty()) View.VISIBLE else View.GONE
        ChatPrefs.saveCachedMessages(this, clientId, messages.filter { it.localState.isBlank() })
        if (scrollToBottom && adapter.itemCount > 0) {
            rv.post { rv.scrollToPosition(adapter.itemCount - 1) }
        }
    }

    private fun attachSwipeToReply() {
        val touch = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.RIGHT) {
            override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) = false
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val pos = vh.bindingAdapterPosition
                val m = adapter.getMessageAt(pos)
                if (m != null && !m.isDeleted) {
                    vh.itemView.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    startReply(m)
                }
                adapter.notifyItemChanged(pos)
            }
        })
        touch.attachToRecyclerView(rv)
    }

    private fun attachPagination() {
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy < 0 && layoutManager.findFirstVisibleItemPosition() <= 3) {
                    loadOlderMessages()
                }
            }
        })
    }

    private fun startReply(m: ChatMessage) {
        editingMsg = null
        replyingTo = m
        tvContextTitle.text = if (m.isMine(BuildConfig.IS_ADMIN)) "Replying to yourself" else "Replying to $peerTitle"
        tvContextPreview.text = m.text
        barContext.visibility = View.VISIBLE
        etMessage.requestFocus()
    }

    private fun startEdit(m: ChatMessage) {
        replyingTo = null
        editingMsg = m
        tvContextTitle.text = "Editing message"
        tvContextPreview.text = m.text
        barContext.visibility = View.VISIBLE
        etMessage.setText(m.text)
        etMessage.setSelection(m.text.length)
        etMessage.requestFocus()
    }

    private fun clearContextBar() {
        replyingTo = null
        editingMsg = null
        barContext.visibility = View.GONE
    }

    private fun showMessageActions(m: ChatMessage) {
        val sheet = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.bottom_sheet_message_actions, null)
        sheet.setContentView(view)

        val reactClick = { emoji: String ->
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (!ChatSocketManager.sendReaction(m.messageId, emoji)) {
                lifecycleScope.launch {
                    val res = api.toggleReaction(ChatPrefs.getServerUrl(this@ChatActivity), ChatPrefs.getToken(this@ChatActivity), m.messageId, emoji)
                    if (res.ok && res.data != null) upsertMessage(res.data, "")
                }
            }
            sheet.dismiss()
        }

        view.findViewById<View>(R.id.rxThumbs).setOnClickListener { reactClick("👍") }
        view.findViewById<View>(R.id.rxHeart).setOnClickListener { reactClick("❤️") }
        view.findViewById<View>(R.id.rxLaugh).setOnClickListener { reactClick("😂") }
        view.findViewById<View>(R.id.rxWow).setOnClickListener { reactClick("😮") }
        view.findViewById<View>(R.id.rxPray).setOnClickListener { reactClick("🙏") }

        view.findViewById<View>(R.id.actionReply).setOnClickListener {
            sheet.dismiss()
            startReply(m)
        }
        view.findViewById<View>(R.id.actionCopy).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Message", m.text))
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
            sheet.dismiss()
        }
        val actionEdit = view.findViewById<View>(R.id.actionEdit)
        val actionDelete = view.findViewById<View>(R.id.actionDelete)
        val isMine = m.isMine(BuildConfig.IS_ADMIN)
        actionEdit.visibility = if (isMine && m.localState.isBlank()) View.VISIBLE else View.GONE
        actionDelete.visibility = if ((isMine || BuildConfig.IS_ADMIN) && m.localState.isBlank()) View.VISIBLE else View.GONE

        actionEdit.setOnClickListener {
            sheet.dismiss()
            startEdit(m)
        }
        actionDelete.setOnClickListener {
            sheet.dismiss()
            if (!ChatSocketManager.sendDelete(m.messageId)) {
                lifecycleScope.launch {
                    api.deleteMessage(ChatPrefs.getServerUrl(this@ChatActivity), ChatPrefs.getToken(this@ChatActivity), m.messageId)
                }
            }
        }
        sheet.show()
    }

    private fun playCallRecording(m: ChatMessage) {
        val temp = java.io.File(cacheDir, "${m.callId}.m4a")
        Toast.makeText(this, "Loading recording…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = api.downloadCallRecording(
                ChatPrefs.getServerUrl(this@ChatActivity),
                ChatPrefs.getToken(this@ChatActivity),
                m.callId,
                temp
            )
            if (!res.ok || res.data == null) {
                Toast.makeText(this@ChatActivity, res.error.ifBlank { "Unable to load recording" }, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val player = MediaPlayer()
            try {
                player.setDataSource(res.data.absolutePath)
                player.prepare()
                player.start()
            } catch (e: Exception) {
                try { player.release() } catch (_: Exception) {}
                Toast.makeText(this@ChatActivity, "Playback failed", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val dlg = AlertDialog.Builder(this@ChatActivity)
                .setTitle(m.text.ifBlank { "Call recording" })
                .setMessage("Playing recording…")
                .setPositiveButton("Close") { _, _ -> }
                .apply {
                    if (BuildConfig.IS_ADMIN) {
                        setNeutralButton("Delete") { _, _ ->
                            lifecycleScope.launch {
                                api.deleteCallRecording(
                                    ChatPrefs.getServerUrl(this@ChatActivity),
                                    ChatPrefs.getToken(this@ChatActivity),
                                    m.callId
                                )
                                loadLatestMessages()
                            }
                        }
                    }
                }
                .setOnDismissListener {
                    try { player.stop() } catch (_: Exception) {}
                    try { player.release() } catch (_: Exception) {}
                }
                .create()
            player.setOnCompletionListener { if (dlg.isShowing) dlg.dismiss() }
            dlg.show()
        }
    }

    private fun saveCallRecording(m: ChatMessage) {
        val dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: filesDir
        val dest = java.io.File(dir, "call_${m.callId}.m4a")
        Toast.makeText(this, "Saving recording…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = api.downloadCallRecording(
                ChatPrefs.getServerUrl(this@ChatActivity),
                ChatPrefs.getToken(this@ChatActivity),
                m.callId,
                dest
            )
            if (res.ok && res.data != null) {
                Toast.makeText(this@ChatActivity, "Saved: ${res.data.name}", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@ChatActivity, res.error.ifBlank { "Save failed" }, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun populateQuickReplies() {
        layoutQuickReplies.removeAllViews()
        for (chipText in ChatPrefs.getQuickReplies(this)) {
            val tv = TextView(this).apply {
                text = chipText
                setBackgroundResource(R.drawable.bg_quick_chip)
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.chat_chip_text))
                textSize = 13f
                setPadding(32, 16, 32, 16)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 16 }
                layoutParams = lp
                setOnClickListener {
                    submitNewMessage(chipText)
                    scrollQuickReplies.visibility = View.GONE
                }
            }
            layoutQuickReplies.addView(tv)
        }
    }

    private fun showChatMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, if (ChatPrefs.hasPin(this)) "Remove app PIN" else "Set app PIN")
        if (BuildConfig.IS_ADMIN) {
            pm.menu.add(0, 2, 1, "Clear chat")
        }
        pm.menu.add(0, 3, 2, "Sign out")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    if (ChatPrefs.hasPin(this)) {
                        ChatPrefs.setPin(this, "")
                        Toast.makeText(this, "PIN lock removed", Toast.LENGTH_SHORT).show()
                    } else {
                        startActivity(Intent(this, LockActivity::class.java).apply {
                            putExtra(LockActivity.EXTRA_MODE, LockActivity.MODE_SET)
                        })
                    }
                }
                2 -> AlertDialog.Builder(this)
                    .setTitle("Clear chat?")
                    .setMessage("Remove all messages in this chat for everyone?")
                    .setPositiveButton("Clear") { _, _ ->
                        lifecycleScope.launch {
                            api.clearChat(ChatPrefs.getServerUrl(this@ChatActivity), ChatPrefs.getToken(this@ChatActivity), clientId)
                            messages.clear()
                            ChatPrefs.clearCachedMessages(this@ChatActivity, clientId)
                            refreshList(scrollToBottom = false)
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
                3 -> {
                    ChatKeepAliveService.stop(this)
                    ChatSocketManager.stop()
                    ChatPrefs.clearSession(this)
                    startActivity(Intent(this, AuthActivity::class.java))
                    finish()
                }
            }
            true
        }
        pm.show()
    }
}
