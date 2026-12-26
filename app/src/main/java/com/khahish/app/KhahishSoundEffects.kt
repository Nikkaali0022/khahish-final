package com.khahish.app

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper

/**
 * Short in-app event tones. Incoming notification tones remain owned by Android
 * notification channels so the app does not play the same alert twice.
 */
internal object KhahishSoundEffects {
    const val MESSAGE_SENT = "message_sent"
    const val MESSAGE_RECEIVED = "message_received"
    const val VOICE_START = "voice_start"
    const val VOICE_SEND = "voice_send"
    const val VOICE_CANCEL = "voice_cancel"
    const val GROUP_MESSAGE_RECEIVED = "group_message_received"
    const val MESSAGE_DELIVERED = "message_delivered"
    const val MESSAGE_READ = "message_read"
    const val GROUP_CALL_JOIN = "group_call_join"
    const val GROUP_CALL_LEAVE = "group_call_leave"
    const val FRIEND_ACCEPTED = "friend_accepted"
    const val UPLOAD_COMPLETE = "upload_complete"
    const val CALL_CONNECTED = "call_connected"
    const val CALL_ENDED = "call_ended"
    const val CALL_REJECTED = "call_rejected"
    const val CALL_MISSED = "call_missed"

    private const val PREFS = "khahish_alert_settings"
    private fun key(event: String) = "sound_event_$event"

    fun isEnabled(context: Context, event: String): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(key(event), true)

    fun setEnabled(context: Context, event: String, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(key(event), enabled).apply()
    }

    fun preview(context: Context, event: String) = play(context, event, ignorePreference = true)

    fun play(context: Context, event: String, ignorePreference: Boolean = false) {
        if (!ignorePreference && !isEnabled(context, event)) return
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (audio.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        val tone = when (event) {
            MESSAGE_SENT -> ToneGenerator.TONE_PROP_ACK
            MESSAGE_RECEIVED -> ToneGenerator.TONE_PROP_BEEP
            VOICE_START -> ToneGenerator.TONE_PROP_PROMPT
            VOICE_SEND -> ToneGenerator.TONE_PROP_ACK
            VOICE_CANCEL -> ToneGenerator.TONE_PROP_NACK
            GROUP_MESSAGE_RECEIVED -> ToneGenerator.TONE_PROP_BEEP
            MESSAGE_DELIVERED -> ToneGenerator.TONE_PROP_ACK
            MESSAGE_READ -> ToneGenerator.TONE_SUP_CONFIRM
            GROUP_CALL_JOIN -> ToneGenerator.TONE_PROP_PROMPT
            GROUP_CALL_LEAVE -> ToneGenerator.TONE_PROP_BEEP
            FRIEND_ACCEPTED -> ToneGenerator.TONE_SUP_CONFIRM
            UPLOAD_COMPLETE -> ToneGenerator.TONE_PROP_ACK
            CALL_CONNECTED -> ToneGenerator.TONE_SUP_CONFIRM
            CALL_ENDED -> ToneGenerator.TONE_PROP_BEEP
            CALL_REJECTED, CALL_MISSED -> ToneGenerator.TONE_SUP_ERROR
            else -> ToneGenerator.TONE_PROP_BEEP
        }
        val duration = if (event.startsWith("call_")) 180 else 90
        val generator = try { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 55) } catch (_: Exception) { return }
        try {
            generator.startTone(tone, duration)
            Handler(Looper.getMainLooper()).postDelayed({ try { generator.release() } catch (_: Exception) { } }, (duration + 100L))
        } catch (_: Exception) {
            try { generator.release() } catch (_: Exception) { }
        }
    }
}
