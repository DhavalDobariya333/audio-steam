package com.audiostream.chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.launch

class AuthActivity : AppCompatActivity() {
    private val api = ChatApiClient()

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { routeNext() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (ChatPrefs.isLoggedIn(this)) {
            if (ChatPrefs.hasPin(this) && !intent.getBooleanExtra(LockActivity.EXTRA_UNLOCKED, false)) {
                val lockIntent = Intent(this, LockActivity::class.java).apply {
                    putExtra(LockActivity.EXTRA_MODE, LockActivity.MODE_UNLOCK)
                }
                startActivity(lockIntent)
                finish()
                return
            }
            ChatKeepAliveService.start(this)
            routeNext()
            return
        }

        setContentView(R.layout.activity_auth)

        val groupClient = findViewById<View>(R.id.groupClientFields)
        val groupAdmin = findViewById<View>(R.id.groupAdminFields)
        val etName = findViewById<TextInputEditText>(R.id.etName)
        val etInvite = findViewById<TextInputEditText>(R.id.etInviteCode)
        val etPassword = findViewById<TextInputEditText>(R.id.etPassword)
        val tvToggleServer = findViewById<TextView>(R.id.tvToggleServer)
        val tilServerUrl = findViewById<TextInputLayout>(R.id.tilServerUrl)
        val etServerUrl = findViewById<TextInputEditText>(R.id.etServerUrl)
        val tvError = findViewById<TextView>(R.id.tvAuthError)
        val btnContinue = findViewById<MaterialButton>(R.id.btnContinue)
        val progress = findViewById<ProgressBar>(R.id.progressAuth)

        if (BuildConfig.IS_ADMIN) {
            groupClient.visibility = View.GONE
            groupAdmin.visibility = View.VISIBLE
        } else {
            groupClient.visibility = View.VISIBLE
            groupAdmin.visibility = View.GONE
        }

        etServerUrl.setText(ChatPrefs.getServerUrl(this))
        tvToggleServer.setOnClickListener {
            tilServerUrl.visibility = if (tilServerUrl.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        btnContinue.setOnClickListener {
            tvError.visibility = View.GONE
            val serverUrl = etServerUrl.text?.toString()?.trim().orEmpty()
                .ifBlank { BuildConfig.DEFAULT_SERVER_URL }
                .trimEnd('/')
            ChatPrefs.setServerUrl(this, serverUrl)

            if (BuildConfig.IS_ADMIN) {
                val pwd = etPassword.text?.toString().orEmpty()
                if (pwd.isBlank()) {
                    showError(tvError, "Please enter password")
                    return@setOnClickListener
                }
                setLoading(true, btnContinue, progress)
                lifecycleScope.launch {
                    val res = api.adminLogin(serverUrl, pwd)
                    setLoading(false, btnContinue, progress)
                    if (res.ok && !res.data.isNullOrBlank()) {
                        ChatPrefs.saveSession(this@AuthActivity, res.data, "", "Support")
                        ChatKeepAliveService.start(this@AuthActivity)
                        requestNotifThenRoute()
                    } else {
                        showError(tvError, res.error.ifBlank { "Login failed" })
                    }
                }
            } else {
                val name = etName.text?.toString()?.trim().orEmpty()
                val code = etInvite.text?.toString()?.trim().orEmpty()
                if (name.isBlank()) {
                    showError(tvError, "Please enter your name")
                    return@setOnClickListener
                }
                if (code.isBlank()) {
                    showError(tvError, "Please enter invite code")
                    return@setOnClickListener
                }
                setLoading(true, btnContinue, progress)
                lifecycleScope.launch {
                    val res = api.pairClient(serverUrl, name, code)
                    setLoading(false, btnContinue, progress)
                    val data = res.data
                    if (res.ok && data != null) {
                        ChatPrefs.saveSession(this@AuthActivity, data.token, data.clientId, data.displayName)
                        ChatKeepAliveService.start(this@AuthActivity)
                        requestNotifThenRoute()
                    } else {
                        showError(tvError, res.error.ifBlank { "Pairing failed" })
                    }
                }
            }
        }
    }

    private fun requestNotifThenRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            routeNext()
        }
    }

    private fun routeNext() {
        val next = if (BuildConfig.IS_ADMIN) {
            Intent(this, ConversationsActivity::class.java)
        } else {
            Intent(this, ChatActivity::class.java).apply {
                putExtra(ChatActivity.EXTRA_CLIENT_ID, ChatPrefs.getClientId(this@AuthActivity))
                putExtra(ChatActivity.EXTRA_TITLE, getString(R.string.support_name))
            }
        }
        startActivity(next)
        finish()
    }

    private fun setLoading(loading: Boolean, btn: MaterialButton, progress: ProgressBar) {
        btn.isEnabled = !loading
        progress.visibility = if (loading) View.VISIBLE else View.GONE
    }

    private fun showError(tv: TextView, msg: String) {
        tv.text = msg
        tv.visibility = View.VISIBLE
    }
}
