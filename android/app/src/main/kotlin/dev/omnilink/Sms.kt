package dev.omnilink

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.util.Log
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.ErrorCode
import dev.omnilink.protocol.v1.SendSms
import dev.omnilink.protocol.v1.SmsSent
import dev.omnilink.protocol.v1.error
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Sending SMS for a computer (feature 5.3), allowed per computer on this phone and off by default.
 * Incoming calls need nothing here: the dialer's notification is forwarded like any other.
 */
class Sms(private val app: OmniLinkApp) {
    /** When this phone sent SMS for any computer, for [rateAllows]. */
    private val sent = ArrayDeque<Long>()

    fun permitted() = app.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    fun attach(deviceId: String, link: Link, scope: CoroutineScope) = link.on(Types.SEND_SMS) { envelope ->
        val sms = SendSms.parseFrom(envelope.payload)
        // Thrown here, a refusal goes back as Error{INVALID} with its message.
        val allowed = app.paired.value.any { it.id == deviceId && it.sendSms }
        refusal(allowed, permitted(), sms.number, sms.text)?.let { throw IllegalStateException(it) }
        val now = System.currentTimeMillis()
        synchronized(sent) {
            if (!rateAllows(sent, now)) throw IllegalStateException("Too many SMS in a minute; try again shortly.")
            sent.addLast(now)
        }
        scope.launch {
            val problem = runCatching { send(sms.number, sms.text) }.getOrElse { it.message ?: "It could not be sent." }
            runCatching {
                if (problem == null) link.send(Types.SMS_SENT, SmsSent.getDefaultInstance(), envelope.messageId)
                else link.send(Types.ERROR, error { code = ErrorCode.ERROR_CODE_INVALID; message = problem }, envelope.messageId)
            }.onFailure { Log.w("OmniLink", "could not report an SMS", it) }
        }
    }

    /** Sends through the default SIM; null once every part went out, else why not. */
    private suspend fun send(number: String, text: String): String? {
        @Suppress("DEPRECATION")
        val manager = if (Build.VERSION.SDK_INT >= 31) app.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
        val parts = manager.divideMessage(text)
        val action = "dev.omnilink.SMS_SENT." + UUID.randomUUID()
        val results = ArrayList<Int>()
        val done = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                synchronized(results) {
                    results += resultCode
                    if (results.size == parts.size) done.complete(Unit)
                }
            }
        }
        val flags = if (Build.VERSION.SDK_INT >= 33) Context.RECEIVER_NOT_EXPORTED else 0
        app.registerReceiver(receiver, IntentFilter(action), flags)
        try {
            val intents = ArrayList(parts.indices.map { i ->
                PendingIntent.getBroadcast(app, i, Intent(action).setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)
            })
            // Not the default SMS app, so Android files it under Sent in the messages app.
            manager.sendMultipartTextMessage(number, null, parts, intents, null)
            withTimeoutOrNull(30_000) { done.await() } ?: return "The phone's radio did not say whether it went out."
            return synchronized(results) { results.firstOrNull { it != Activity.RESULT_OK } }?.let { "Sending failed (error $it): is there signal and credit?" }
        } finally {
            app.unregisterReceiver(receiver)
        }
    }
}

/** Why an SMS for a computer is refused, or null. Matches the daemon's `sms::validate`. */
fun refusal(allowed: Boolean, permitted: Boolean, number: String, text: String): String? = when {
    !allowed -> "Sending SMS is not allowed for this computer: turn it on in the phone app (Plugins, SMS)."
    !permitted -> "The phone app may not send SMS: turn SMS on again in the phone app to grant it."
    !validNumber(number) -> "Not a phone number."
    text.isBlank() -> "The message is empty."
    text.length > MAX_SMS_TEXT -> "The message is over $MAX_SMS_TEXT characters."
    else -> null
}

const val MAX_SMS_TEXT = 1600

fun validNumber(number: String): Boolean {
    val digits = number.removePrefix("+")
    return number.length <= 32 && digits.any { it in '0'..'9' } && digits.all { it in '0'..'9' || it in " -.()" }
}

/** At most 5 SMS in any minute, from all computers together: a paired computer must not run up a bill. */
fun rateAllows(sent: ArrayDeque<Long>, now: Long): Boolean {
    while (sent.isNotEmpty() && now - sent.first() >= 60_000) sent.removeFirst()
    return sent.size < 5
}
