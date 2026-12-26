package com.audiostream.chat

import android.content.Intent
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class LockActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_UNLOCKED = "unlocked"
        const val MODE_UNLOCK = "unlock"
        const val MODE_SET = "set"
    }

    private val entered = StringBuilder()
    private var firstPin = ""
    private var mode = MODE_UNLOCK
    private lateinit var dots: List<View>
    private lateinit var tvTitle: TextView
    private lateinit var tvSub: TextView
    private lateinit var tvError: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_lock)

        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_UNLOCK
        tvTitle = findViewById(R.id.tvLockTitle)
        tvSub = findViewById(R.id.tvLockSubtitle)
        tvError = findViewById(R.id.tvLockError)
        dots = listOf(
            findViewById(R.id.dot1),
            findViewById(R.id.dot2),
            findViewById(R.id.dot3),
            findViewById(R.id.dot4)
        )

        val cancel = findViewById<TextView>(R.id.keyCancel)
        if (mode == MODE_SET) {
            tvTitle.text = "Set 4-digit PIN"
            tvSub.text = "Protects your messages on this phone"
            cancel.visibility = View.VISIBLE
            cancel.setOnClickListener { finish() }
        }

        val keyIds = listOf(
            R.id.key0 to "0", R.id.key1 to "1", R.id.key2 to "2",
            R.id.key3 to "3", R.id.key4 to "4", R.id.key5 to "5",
            R.id.key6 to "6", R.id.key7 to "7", R.id.key8 to "8",
            R.id.key9 to "9"
        )
        for ((id, digit) in keyIds) {
            findViewById<View>(id).setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                if (entered.length < 4) {
                    entered.append(digit)
                    tvError.text = ""
                    updateDots()
                    if (entered.length == 4) onPinComplete()
                }
            }
        }

        findViewById<ImageButton>(R.id.keyBackspace).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (entered.isNotEmpty()) {
                entered.deleteCharAt(entered.length - 1)
                updateDots()
            }
        }
    }

    private fun updateDots() {
        for (i in dots.indices) {
            dots[i].setBackgroundResource(
                if (i < entered.length) R.drawable.bg_pin_dot_filled else R.drawable.bg_pin_dot_empty
            )
        }
    }

    private fun onPinComplete() {
        val code = entered.toString()
        if (mode == MODE_UNLOCK) {
            if (ChatPrefs.verifyPin(this, code)) {
                val intent = Intent(this, AuthActivity::class.java).apply {
                    putExtra(EXTRA_UNLOCKED, true)
                }
                startActivity(intent)
                finish()
            } else {
                tvError.text = "Wrong PIN"
                entered.clear()
                updateDots()
            }
        } else {
            if (firstPin.isEmpty()) {
                firstPin = code
                entered.clear()
                updateDots()
                tvTitle.text = "Confirm PIN"
                tvSub.text = "Enter the same 4 digits again"
            } else if (firstPin == code) {
                ChatPrefs.setPin(this, code)
                Toast.makeText(this, "App lock enabled", Toast.LENGTH_SHORT).show()
                finish()
            } else {
                firstPin = ""
                entered.clear()
                updateDots()
                tvTitle.text = "Set 4-digit PIN"
                tvSub.text = "Protects your messages on this phone"
                tvError.text = "PINs did not match"
            }
        }
    }
}
