package com.audiostream.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlinx.coroutines.launch
import org.json.JSONObject

class ConversationsActivity : AppCompatActivity(), ChatSocketManager.Listener, WebRtcCallManager.StateListener {
    private val api = ChatApiClient()
    private val allConversations = mutableListOf<ConversationSummary>()
    private val visibleConversations = mutableListOf<ConversationSummary>()
    private lateinit var adapter: ConvAdapter
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var emptyView: View
    private lateinit var tvStatus: TextView
    private var filterQuery = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_conversations)

        swipeRefresh = findViewById(R.id.swipeRefresh)
        emptyView = findViewById(R.id.emptyInbox)
        tvStatus = findViewById(R.id.tvInboxStatus)
        val rv = findViewById<RecyclerView>(R.id.rvConversations)
        val etSearch = findViewById<EditText>(R.id.etInboxSearch)
        val btnMenu = findViewById<ImageButton>(R.id.btnInboxMenu)

        adapter = ConvAdapter(
            visibleConversations,
            onClick = { conv ->
                startActivity(Intent(this, ChatActivity::class.java).apply {
                    putExtra(ChatActivity.EXTRA_CLIENT_ID, conv.clientId)
                    putExtra(ChatActivity.EXTRA_TITLE, conv.displayName)
                    putExtra(ChatActivity.EXTRA_ONLINE, conv.isOnline)
                    putExtra(ChatActivity.EXTRA_LAST_SEEN, conv.lastSeenAt)
                })
            },
            onLongClick = { conv -> showConversationOptions(conv) }
        )

        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        swipeRefresh.setOnRefreshListener { loadConversations() }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterQuery = s?.toString()?.trim().orEmpty()
                applyFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnMenu.setOnClickListener { showAdminMenu(it) }
    }

    override fun onResume() {
        super.onResume()
        ChatSocketManager.setActiveChatClientId("")
        ChatSocketManager.addListener(this)
        WebRtcCallManager.init(this)
        WebRtcCallManager.setAppForeground(true)
        WebRtcCallManager.addListener(this)
        ChatKeepAliveService.start(this)
        updateConnBadge(ChatSocketManager.isConnected())
        loadConversations()
    }

    override fun onPause() {
        ChatSocketManager.removeListener(this)
        WebRtcCallManager.removeListener(this)
        WebRtcCallManager.setAppForeground(false)
        super.onPause()
    }

    override fun onCallStateChanged(state: CallState) {
        if (state.phase == CallUiPhase.INCOMING_RINGING) {
            startActivity(Intent(this, CallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            })
        }
    }

    override fun onConnectionChanged(connected: Boolean) {
        updateConnBadge(connected)
        if (connected) loadConversations()
    }

    override fun onEvent(type: String, json: JSONObject) {
        when (type) {
            "new_message", "message_deleted", "message_edited", "messages_read",
            "presence", "client_joined", "chat_cleared" -> loadConversations()
        }
    }

    private fun updateConnBadge(connected: Boolean) {
        tvStatus.visibility = if (connected) View.GONE else View.VISIBLE
    }

    private fun loadConversations() {
        lifecycleScope.launch {
            val res = api.getConversations(ChatPrefs.getServerUrl(this@ConversationsActivity), ChatPrefs.getToken(this@ConversationsActivity))
            swipeRefresh.isRefreshing = false
            if (res.ok && res.data != null) {
                allConversations.clear()
                allConversations.addAll(res.data)
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        visibleConversations.clear()
        val q = filterQuery.lowercase()
        val filtered = if (q.isEmpty()) allConversations else allConversations.filter {
            it.displayName.lowercase().contains(q) || it.lastMessageText.lowercase().contains(q)
        }
        visibleConversations.addAll(filtered)
        adapter.notifyDataSetChanged()
        emptyView.visibility = if (visibleConversations.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showConversationOptions(conv: ConversationSummary) {
        val pinLabel = if (conv.isPinned) "Unpin chat" else "Pin chat"
        val items = arrayOf(pinLabel, "Rename", "Clear history")
        AlertDialog.Builder(this)
            .setTitle(conv.displayName)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> lifecycleScope.launch {
                        api.updateConversation(
                            ChatPrefs.getServerUrl(this@ConversationsActivity),
                            ChatPrefs.getToken(this@ConversationsActivity),
                            conv.clientId,
                            isPinned = !conv.isPinned
                        )
                        loadConversations()
                    }
                    1 -> showRenameDialog(conv)
                    2 -> confirmClearChat(conv)
                }
            }
            .show()
    }

    private fun showRenameDialog(conv: ConversationSummary) {
        val input = EditText(this).apply {
            setText(conv.displayName)
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Rename client")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotBlank()) {
                    lifecycleScope.launch {
                        api.updateConversation(
                            ChatPrefs.getServerUrl(this@ConversationsActivity),
                            ChatPrefs.getToken(this@ConversationsActivity),
                            conv.clientId,
                            displayName = name
                        )
                        loadConversations()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmClearChat(conv: ConversationSummary) {
        AlertDialog.Builder(this)
            .setTitle("Clear chat?")
            .setMessage("Delete all messages with ${conv.displayName}?")
            .setPositiveButton("Clear") { _, _ ->
                lifecycleScope.launch {
                    api.clearChat(ChatPrefs.getServerUrl(this@ConversationsActivity), ChatPrefs.getToken(this@ConversationsActivity), conv.clientId)
                    ChatPrefs.clearCachedMessages(this@ConversationsActivity, conv.clientId)
                    loadConversations()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAdminMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, "Invite code")
        pm.menu.add(0, 2, 1, if (ChatPrefs.hasPin(this)) "Remove app PIN" else "Set app PIN")
        pm.menu.add(0, 3, 2, "Quick replies")
        pm.menu.add(0, 4, 3, "Sign out")
        pm.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showInviteCodeDialog()
                2 -> {
                    if (ChatPrefs.hasPin(this)) {
                        ChatPrefs.setPin(this, "")
                        Toast.makeText(this, "PIN lock removed", Toast.LENGTH_SHORT).show()
                    } else {
                        startActivity(Intent(this, LockActivity::class.java).apply {
                            putExtra(LockActivity.EXTRA_MODE, LockActivity.MODE_SET)
                        })
                    }
                }
                3 -> showQuickRepliesDialog()
                4 -> {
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

    private fun showInviteCodeDialog() {
        lifecycleScope.launch {
            val res = api.getInviteCode(ChatPrefs.getServerUrl(this@ConversationsActivity), ChatPrefs.getToken(this@ConversationsActivity))
            val code = res.data ?: "Error"
            AlertDialog.Builder(this@ConversationsActivity)
                .setTitle("Client Invite Code")
                .setMessage("Share this code with your client to pair their QuickChat app:\n\n$code")
                .setPositiveButton("Copy") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Invite Code", code))
                    Toast.makeText(this@ConversationsActivity, "Code copied", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("New code") { _, _ ->
                    lifecycleScope.launch {
                        val next = api.setInviteCode(ChatPrefs.getServerUrl(this@ConversationsActivity), ChatPrefs.getToken(this@ConversationsActivity))
                        Toast.makeText(this@ConversationsActivity, "New code: ${next.data}", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun showQuickRepliesDialog() {
        val current = ChatPrefs.getQuickReplies(this).joinToString("\n")
        val input = EditText(this).apply {
            setText(current)
            minLines = 4
            hint = "One quick reply per line"
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Quick Replies")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val list = input.text.toString().split("\n").map { it.trim() }.filter { it.isNotBlank() }
                ChatPrefs.setQuickReplies(this, list)
                Toast.makeText(this, "Saved ${list.size} quick replies", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private class ConvAdapter(
        private val items: List<ConversationSummary>,
        private val onClick: (ConversationSummary) -> Unit,
        private val onLongClick: (ConversationSummary) -> Unit
    ) : RecyclerView.Adapter<ConvAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvAvatar: TextView = v.findViewById(R.id.tvAvatar)
            val viewOnline: View = v.findViewById(R.id.viewOnlineDot)
            val tvName: TextView = v.findViewById(R.id.tvConvName)
            val ivPinned: ImageView = v.findViewById(R.id.ivPinned)
            val tvTime: TextView = v.findViewById(R.id.tvConvTime)
            val tvPreview: TextView = v.findViewById(R.id.tvConvPreview)
            val tvUnread: TextView = v.findViewById(R.id.tvUnreadBadge)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_conversation, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val c = items[pos]
            val initial = c.displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "C"
            h.tvAvatar.text = initial
            h.tvName.text = c.displayName
            h.viewOnline.visibility = if (c.isOnline) View.VISIBLE else View.GONE
            h.ivPinned.visibility = if (c.isPinned) View.VISIBLE else View.GONE
            h.tvTime.text = ChatTime.formatRelativeShort(c.lastMessageAt)

            val preview = when {
                c.lastMessageText.isBlank() -> "No messages yet"
                c.lastMessageDirection == "out" && !c.lastMessageDeleted -> "You: ${c.lastMessageText}"
                else -> c.lastMessageText
            }
            h.tvPreview.text = preview

            if (c.unreadCount > 0) {
                h.tvUnread.text = if (c.unreadCount > 99) "99+" else c.unreadCount.toString()
                h.tvUnread.visibility = View.VISIBLE
            } else {
                h.tvUnread.visibility = View.GONE
            }

            h.itemView.setOnClickListener { onClick(c) }
            h.itemView.setOnLongClickListener { onLongClick(c); true }
        }
    }
}
