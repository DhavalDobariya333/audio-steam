package com.audiostream.chat

import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

sealed class ChatRow {
    data class DateDivider(val label: String) : ChatRow()
    data class Msg(val message: ChatMessage, val groupedWithNext: Boolean) : ChatRow()
}

class MessageAdapter(
    private val isAdmin: Boolean,
    private val onLongPress: (ChatMessage) -> Unit,
    private val onRetryClick: (ChatMessage) -> Unit,
    private val onCallBackClick: () -> Unit = {},
    private val onPlayRecordingClick: (ChatMessage) -> Unit = {},
    private val onSaveRecordingClick: (ChatMessage) -> Unit = {}
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TYPE_DATE = 0
        private const val TYPE_OUT = 1
        private const val TYPE_IN = 2
        private const val TYPE_CALL = 3
    }

    private val rows = mutableListOf<ChatRow>()
    private var highlightQuery = ""

    fun submitMessages(messages: List<ChatMessage>, searchQuery: String = "") {
        highlightQuery = searchQuery.trim().lowercase()
        rows.clear()
        var lastDay = ""
        for (i in messages.indices) {
            val m = messages[i]
            val day = ChatTime.formatDayKey(m.createdAt)
            if (day.isNotBlank() && day != lastDay) {
                rows.add(ChatRow.DateDivider(ChatTime.formatDayHeader(m.createdAt)))
                lastDay = day
            }
            val next = messages.getOrNull(i + 1)
            val grouped = next != null &&
                next.isMine(isAdmin) == m.isMine(isAdmin) &&
                ChatTime.formatDayKey(next.createdAt) == day
            rows.add(ChatRow.Msg(m, grouped))
        }
        notifyDataSetChanged()
    }

    fun getMessageAt(position: Int): ChatMessage? =
        (rows.getOrNull(position) as? ChatRow.Msg)?.message

    fun findMatchPositions(query: String): List<Int> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return rows.mapIndexedNotNull { idx, row ->
            if (row is ChatRow.Msg && !row.message.isDeleted && row.message.text.lowercase().contains(q)) idx else null
        }
    }

    override fun getItemViewType(position: Int): Int = when (val r = rows[position]) {
        is ChatRow.DateDivider -> TYPE_DATE
        is ChatRow.Msg -> when {
            r.message.isCall -> TYPE_CALL
            r.message.isMine(isAdmin) -> TYPE_OUT
            else -> TYPE_IN
        }
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_DATE -> DateVH(inf.inflate(R.layout.item_date_divider, parent, false))
            TYPE_CALL -> CallBubbleVH(inf.inflate(R.layout.item_call_bubble, parent, false))
            TYPE_OUT -> MsgVH(inf.inflate(R.layout.item_msg_out, parent, false), true)
            else -> MsgVH(inf.inflate(R.layout.item_msg_in, parent, false), false)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is ChatRow.DateDivider -> (holder as DateVH).tvDate.text = row.label
            is ChatRow.Msg -> {
                if (row.message.isCall) (holder as CallBubbleVH).bind(row.message)
                else (holder as MsgVH).bind(row.message, row.groupedWithNext)
            }
        }
    }

    private inner class CallBubbleVH(v: View) : RecyclerView.ViewHolder(v) {
        private val tvText: TextView = v.findViewById(R.id.tvCallBubbleText)
        private val tvTime: TextView = v.findViewById(R.id.tvCallBubbleTime)
        private val tvCallBack: TextView = v.findViewById(R.id.tvCallBackChip)
        private val tvPlay: TextView = v.findViewById(R.id.tvCallPlayChip)
        private val tvSave: TextView = v.findViewById(R.id.tvCallSaveChip)

        fun bind(m: ChatMessage) {
            tvText.text = m.text.ifBlank { "Voice call" }
            tvTime.text = ChatTime.formatClock(m.createdAt)
            val isMissed = m.callStatus == "missed" || m.callStatus == "unavailable" || m.callStatus == "declined"
            tvCallBack.visibility = if (isMissed) View.VISIBLE else View.GONE
            tvCallBack.setOnClickListener { onCallBackClick() }

            val canPlay = m.hasRecording && m.callId.isNotBlank()
            tvPlay.visibility = if (canPlay) View.VISIBLE else View.GONE
            tvSave.visibility = if (canPlay) View.VISIBLE else View.GONE
            tvPlay.setOnClickListener { onPlayRecordingClick(m) }
            tvSave.setOnClickListener { onSaveRecordingClick(m) }
        }
    }

    private class DateVH(v: View) : RecyclerView.ViewHolder(v) {
        val tvDate: TextView = v.findViewById(R.id.tvDateLabel)
    }

    private inner class MsgVH(v: View, private val isOut: Boolean) : RecyclerView.ViewHolder(v) {
        private val bubble: LinearLayout = v.findViewById(R.id.bubbleContainer)
        private val tvReply: TextView = v.findViewById(R.id.tvReplyPreview)
        private val tvText: TextView = v.findViewById(R.id.tvMessageText)
        private val tvEdited: TextView = v.findViewById(R.id.tvEdited)
        private val tvTime: TextView = v.findViewById(R.id.tvTime)
        private val tvTick: TextView? = v.findViewById(R.id.tvTick)
        private val tvReaction: TextView = v.findViewById(R.id.tvReaction)

        fun bind(m: ChatMessage, groupedWithNext: Boolean) {
            val ctx = itemView.context
            bubble.setBackgroundResource(
                if (isOut) {
                    if (groupedWithNext) R.drawable.bg_bubble_out_mid else R.drawable.bg_bubble_out
                } else {
                    if (groupedWithNext) R.drawable.bg_bubble_in_mid else R.drawable.bg_bubble_in
                }
            )

            if (m.replyPreview.isNotBlank() && !m.isDeleted) {
                tvReply.text = m.replyPreview
                tvReply.visibility = View.VISIBLE
            } else {
                tvReply.visibility = View.GONE
            }

            if (m.isDeleted) {
                tvText.text = ctx.getString(R.string.message_deleted)
                tvText.setTypeface(null, Typeface.ITALIC)
                tvText.alpha = 0.7f
            } else {
                tvText.setTypeface(null, Typeface.NORMAL)
                tvText.alpha = 1f
                if (highlightQuery.isNotEmpty() && m.text.lowercase().contains(highlightQuery)) {
                    val span = SpannableString(m.text)
                    val lower = m.text.lowercase()
                    val color = ContextCompat.getColor(ctx, R.color.chat_search_highlight)
                    var start = lower.indexOf(highlightQuery)
                    while (start >= 0) {
                        span.setSpan(
                            BackgroundColorSpan(color),
                            start,
                            start + highlightQuery.length,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        start = lower.indexOf(highlightQuery, start + highlightQuery.length)
                    }
                    tvText.text = span
                } else {
                    tvText.text = m.text
                }
            }

            tvEdited.visibility = if (m.isEdited) View.VISIBLE else View.GONE
            tvTime.text = ChatTime.formatClock(m.createdAt)

            if (tvTick != null) {
                when {
                    m.localState == "pending" -> {
                        tvTick.text = "◷"
                        tvTick.setTextColor(ContextCompat.getColor(ctx, R.color.chat_bubble_out_meta))
                    }
                    m.localState == "failed" -> {
                        tvTick.text = "!"
                        tvTick.setTextColor(Color.parseColor("#FCA5A5"))
                    }
                    m.readAt.isNotBlank() -> {
                        tvTick.text = "✓✓"
                        tvTick.setTextColor(ContextCompat.getColor(ctx, R.color.chat_read_tick))
                    }
                    m.deliveredAt.isNotBlank() -> {
                        tvTick.text = "✓✓"
                        tvTick.setTextColor(ContextCompat.getColor(ctx, R.color.chat_bubble_out_meta))
                    }
                    else -> {
                        tvTick.text = "✓"
                        tvTick.setTextColor(ContextCompat.getColor(ctx, R.color.chat_bubble_out_meta))
                    }
                }
            }

            val rx = m.reactionSummary()
            if (rx.isNotBlank() && !m.isDeleted) {
                tvReaction.text = rx
                tvReaction.visibility = View.VISIBLE
            } else {
                tvReaction.visibility = View.GONE
            }

            bubble.setOnClickListener {
                if (m.localState == "failed") onRetryClick(m)
            }
            bubble.setOnLongClickListener {
                if (!m.isDeleted) onLongPress(m)
                true
            }
        }
    }
}
