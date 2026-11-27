// Adapted from the dTelecom React Native SDK under the Apache License, Version 2.0.
package org.dtelecom.rtc.calls

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.dtelecom.rtc.R

/** Shown directly by an immutable notification intent, including on the lock screen. */
class SystemCallActivity : Activity() {
    private val callId get() = intent.getStringExtra("callId").orEmpty()
    private val changed: () -> Unit = {
        if (!isFinishing) {
            val call = SystemCalls.currentCall(this)
            when {
                call?.id?.toString() != callId -> finish()
                call.phase != CallPhase.RINGING -> openApp()
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        val call = SystemCalls.state(this)
        if (call == null || call.optString("id") != callId) {
            finish()
            return
        }
        if (call.optString("phase") != "ringing") {
            openApp()
            return
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        content.addView(TextView(this).apply { text = call.getString("name"); textSize = 24f })
        content.addView(Button(this).apply {
            setText(R.string.dtelecom_call_answer)
            setOnClickListener { answer() }
        })
        content.addView(Button(this).apply {
            setText(R.string.dtelecom_call_decline)
            setOnClickListener {
                SystemCalls.decline(this@SystemCallActivity, callId)
                finish()
            }
        })
        setContentView(content)
        SystemCalls.listeners.add(changed)
    }

    override fun onPostResume() {
        super.onPostResume()
        if (!isFinishing && intent.action == "answer") {
            intent.action = null
            answer()
        }
    }

    private fun answer() {
        if (SystemCalls.answerFromNotification(this, callId)) openApp() else finish()
    }

    private fun openApp() {
        packageManager.getLaunchIntentForPackage(packageName)?.also {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(it)
        }
        finish()
    }

    override fun onDestroy() {
        SystemCalls.listeners.remove(changed)
        super.onDestroy()
    }
}

class SystemCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("callId") ?: return
        SystemCalls.applyNotificationAction(context, id, intent.action)
    }
}
