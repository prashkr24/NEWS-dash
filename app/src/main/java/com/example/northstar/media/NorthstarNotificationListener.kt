package com.example.northstar.media

import android.app.Notification
import android.app.Person
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telecom.TelecomManager
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat

/**
 * Two jobs:
 *  1. Its mere existence + being enabled grants [MediaInfoProvider] access to MediaSessionManager
 *     (Android gates getActiveSessions() behind an enabled notification listener component).
 *  2. It watches incoming cellular & VoIP (WhatsApp, WhatsApp Business, Telegram, Signal, etc.)
 *     call notifications and pushes the caller name + source to [CallInfoProvider] so the dash
 *     can display an incoming-call alert banner without telephony permissions.
 */
class NorthstarNotificationListener : NotificationListenerService() {

    internal enum class CallState { INCOMING, ONGOING_OR_OUTGOING, ENDED_OR_MISSED }

    internal companion object {
        const val TAG = "NsNotifListener"

        val VOIP_CALL_PACKAGES = mapOf(
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp",
            "org.telegram.messenger" to "Telegram",
            "org.thoughtcrime.securesms" to "Signal",
            "com.instagram.android" to "Instagram",
            "com.facebook.orca" to "Messenger",
            "com.microsoft.teams" to "Teams",
            "com.skype.raider" to "Skype",
            "com.google.android.apps.tachyon" to "Meet",
            "com.discord" to "Discord",
        )

        val MESSAGING_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.telegram.messenger",
            "com.google.android.apps.messaging",
            "org.thoughtcrime.securesms",
            "com.instagram.android",
        )

        private val CALL_TIMER_REGEX = Regex("\\b\\d{1,2}:\\d{2}\\b")

        private val GENERIC_NON_CALLER_STRINGS = setOf(
            "whatsapp",
            "whatsapp business",
            "whatsapp audio",
            "whatsapp video",
            "whatsapp call",
            "whatsapp voice call",
            "whatsapp video call",
            "incoming call",
            "incoming voice call",
            "incoming video call",
            "incoming group voice call",
            "incoming group video call",
            "voice call",
            "video call",
            "audio call",
            "ringing",
            "ringing…",
            "ringing...",
            "end-to-end encrypted",
            "contents hidden",
            "content hidden",
            "sensitive notification content hidden",
            "new notification",
            "1 new notification",
            "decline",
            "answer",
            "accept",
            "reject",
            "ignore",
            "hang up",
            "end",
            "mute",
            "speaker",
            "message",
            "reply",
        )

        /**
         * Classify a call notification's lifecycle state across:
         *  - Android 12+ [Notification.CallStyle] (`EXTRA_CALL_TYPE`),
         *  - Custom VoIP / WhatsApp `RemoteViews` cards (`callTypeExtra == 0`, `actions == empty`),
         *  - Newer WhatsApp subtitles (`"Voice call"` / `"Video call"` without `"Incoming"`), and
         *  - Android 15/16 lockscreen sensitive-notification redaction (`"Contents hidden"` / blank
         *    extras with `CATEGORY_CALL` + `FLAG_ONGOING_EVENT` while locked in the rider's pocket).
         */
        fun classifyCallState(
            callTypeExtra: Int,
            combinedTextLower: String,
            actionTitlesLower: List<String>,
            hasFullScreenIntent: Boolean,
            flags: Int,
            isCategoryCall: Boolean,
            isKnownVoipPkg: Boolean = false,
            audioMode: Int = AudioManager.MODE_NORMAL,
            ringtonePlaybackActive: Boolean = false,
        ): CallState {
            // 1. Missed-call summary cards must never trigger a ringing banner.
            if (combinedTextLower.contains("missed") && !hasFullScreenIntent) {
                return CallState.ENDED_OR_MISSED
            }

            // 2. Explicit Android 12+ CallStyle type when present:
            //    1 = INCOMING, 2 = ONGOING, 3 = OUTGOING, 4 = SCREENING
            when (callTypeExtra) {
                1 -> return CallState.INCOMING
                2, 3 -> return CallState.ONGOING_OR_OUTGOING
                4 -> return CallState.ENDED_OR_MISSED
            }

            // 3. Fallback heuristics for custom VoIP / WhatsApp / redacted lockscreen notifications:
            val nonBlankActions = actionTitlesLower.filter { it.isNotBlank() }
            val hasAnswerBtn = nonBlankActions.any {
                it.contains("answer") || it.contains("accept") || it.contains("join") || it.contains("pick up")
            }
            val hasDeclineOrEndBtn = nonBlankActions.any {
                it.contains("decline") || it.contains("reject") || it.contains("hang") ||
                    it.contains("end") || it.contains("leave") || it.contains("cancel") ||
                    it.contains("disconnect") || it.contains("ignore")
            }
            val looksExplicitIncoming = combinedTextLower.contains("incoming") ||
                combinedTextLower.contains("is calling") ||
                combinedTextLower.contains("invited you to")
            val looksOngoingOrOutgoing = combinedTextLower.contains("ongoing") ||
                combinedTextLower.contains("in progress") ||
                combinedTextLower.contains("tap to return") ||
                combinedTextLower.contains("calling…") ||
                combinedTextLower.contains("calling...") ||
                combinedTextLower.contains("dialing") ||
                combinedTextLower.contains("connecting") ||
                combinedTextLower.contains("reconnecting") ||
                combinedTextLower.contains("on hold") ||
                CALL_TIMER_REGEX.containsMatchIn(combinedTextLower)

            if (looksExplicitIncoming || hasAnswerBtn) return CallState.INCOMING

            val inActiveCallAudio = audioMode == AudioManager.MODE_IN_COMMUNICATION ||
                audioMode == AudioManager.MODE_IN_CALL
            if (looksOngoingOrOutgoing ||
                (hasDeclineOrEndBtn && actionTitlesLower.size == 1) ||
                inActiveCallAudio
            ) {
                return CallState.ONGOING_OR_OUTGOING
            }

            val isOngoingFlag = (flags and Notification.FLAG_ONGOING_EVENT) != 0
            val isRingingNow = audioMode == AudioManager.MODE_RINGTONE || ringtonePlaybackActive
            if (hasFullScreenIntent || (flags and Notification.FLAG_INSISTENT) != 0) {
                return CallState.INCOMING
            }

            // Newer WhatsApp versions label ringing cards simply "Voice call" / "Video call" /
            // "WhatsApp audio" / "Ringing" (with custom RemoteViews buttons and no CallStyle).
            val looksGenericCallCard = combinedTextLower.contains("voice call") ||
                combinedTextLower.contains("video call") ||
                combinedTextLower.contains("audio call") ||
                combinedTextLower.contains("whatsapp video") ||
                combinedTextLower.contains("whatsapp audio") ||
                combinedTextLower.contains("ringing")
            if (looksGenericCallCard && (isOngoingFlag || isCategoryCall || isRingingNow)) {
                return CallState.INCOMING
            }

            // Android 15/16 lockscreen redaction: an ongoing CATEGORY_CALL notification (or ongoing
            // VoIP notification while the phone is actively ringing) that is neither answered nor
            // outgoing is an incoming ringing call even if its text/actions were masked while locked!
            if (isOngoingFlag && (isCategoryCall || (isKnownVoipPkg && isRingingNow))) {
                return CallState.INCOMING
            }

            return CallState.ENDED_OR_MISSED
        }
    }

    @Volatile private var lastCallKey: String? = null
    @Volatile private var lastCallPkg: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var audioModeListener: AudioManager.OnModeChangedListener? = null
    private var audioPlaybackCb: AudioManager.AudioPlaybackCallback? = null

    override fun onListenerConnected() {
        com.example.northstar.data.RideDiagnostics.log("media", "notification listener CONNECTED")
        registerAudioRingingWatchers()
        runCatching {
            com.example.northstar.dash.FastReconnectManager.sync(applicationContext)
            if (!com.example.northstar.dash.FastReconnectManager.isConnectedToValidatedInternetWifi(applicationContext)) {
                com.example.northstar.dash.FastReconnectManager.checkActiveWifiAndAutoConnect(applicationContext)
            }
        }
        // Pick up any call that is already ringing when the listener binds.
        rescanActiveCallNotifications()
    }

    override fun onListenerDisconnected() {
        unregisterAudioRingingWatchers()
        com.example.northstar.data.RideDiagnostics.log("media", "notification listener DISCONNECTED")
    }

    override fun onDestroy() {
        unregisterAudioRingingWatchers()
        super.onDestroy()
    }

    private fun registerAudioRingingWatchers() {
        val am = getSystemService(AudioManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && audioModeListener == null) {
            val l = AudioManager.OnModeChangedListener { mode ->
                if (mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL) {
                    // Rider answered the cellular/WhatsApp call → dismiss ringing banner immediately!
                    if (lastCallKey != null || lastCallPkg != null) {
                        lastCallKey = null
                        lastCallPkg = null
                        CallInfoProvider.update(null)
                    }
                } else if (mode == AudioManager.MODE_RINGTONE) {
                    rescanActiveCallNotifications()
                    mainHandler.postDelayed({ rescanActiveCallNotifications() }, 350L)
                } else if (mode == AudioManager.MODE_NORMAL && lastCallPkg != null) {
                    mainHandler.postDelayed({ rescanActiveCallNotifications(clearIfNoneRinging = true) }, 300L)
                }
            }
            runCatching {
                am.addOnModeChangedListener(ContextCompat.getMainExecutor(applicationContext), l)
                audioModeListener = l
            }
        }
        if (audioPlaybackCb == null) {
            val cb = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                    val hasRingtone = configs?.any {
                        it.audioAttributes?.usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE
                    } == true
                    if (hasRingtone) {
                        rescanActiveCallNotifications()
                    }
                }
            }
            runCatching {
                am.registerAudioPlaybackCallback(cb, mainHandler)
                audioPlaybackCb = cb
            }
        }
    }

    private fun unregisterAudioRingingWatchers() {
        val am = getSystemService(AudioManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioModeListener?.let { runCatching { am.removeOnModeChangedListener(it) } }
            audioModeListener = null
        }
        audioPlaybackCb?.let { runCatching { am.unregisterAudioPlaybackCallback(it) } }
        audioPlaybackCb = null
    }

    private fun isRingtonePlaying(am: AudioManager?): Boolean = runCatching {
        am?.activePlaybackConfigurations?.any {
            it.audioAttributes?.usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE
        } == true
    }.getOrDefault(false)

    private fun rescanActiveCallNotifications(clearIfNoneRinging: Boolean = false) {
        runCatching {
            val active = activeNotifications ?: return
            var foundIncoming = false
            for (sbn in active) {
                if (handlePosted(sbn, allowMessageAlert = false)) {
                    foundIncoming = true
                }
            }
            if (clearIfNoneRinging && !foundIncoming && (lastCallKey != null || lastCallPkg != null)) {
                lastCallKey = null
                lastCallPkg = null
                CallInfoProvider.update(null)
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) handlePosted(sbn, allowMessageAlert = true)
    }

    /** @return true if [sbn] is a currently-ringing incoming call. */
    private fun handlePosted(sbn: StatusBarNotification, allowMessageAlert: Boolean): Boolean {
        val n = sbn.notification ?: return false
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return false

        val remoteTexts = extractRemoteViewsTexts(n)
        val combinedText = buildCombinedText(n, remoteTexts)
        val combinedLower = combinedText.lowercase()
        val am = getSystemService(AudioManager::class.java)
        val audioMode = runCatching { am?.mode ?: AudioManager.MODE_NORMAL }.getOrDefault(AudioManager.MODE_NORMAL)
        val ringtoneActive = isRingtonePlaying(am)

        if (!isCallNotification(sbn, n, combinedLower, audioMode, ringtoneActive)) {
            if (allowMessageAlert) maybePostMessageAlert(sbn, n, combinedLower)
            return false
        }

        val callType = if (Build.VERSION.SDK_INT >= 31) {
            n.extras?.getInt(Notification.EXTRA_CALL_TYPE, 0) ?: 0
        } else 0
        val actionTitles = n.actions?.map { it.title?.toString()?.lowercase().orEmpty() }.orEmpty()

        val state = classifyCallState(
            callTypeExtra = callType,
            combinedTextLower = combinedLower,
            actionTitlesLower = actionTitles,
            hasFullScreenIntent = n.fullScreenIntent != null,
            flags = n.flags,
            isCategoryCall = n.category == Notification.CATEGORY_CALL,
            isKnownVoipPkg = sbn.packageName in VOIP_CALL_PACKAGES,
            audioMode = audioMode,
            ringtonePlaybackActive = ringtoneActive,
        )

        if (state != CallState.INCOMING) {
            // Same call transitioned from ringing → answered/ended, so dismiss the dash banner immediately.
            if (sbn.key == lastCallKey || sbn.packageName == lastCallPkg) {
                lastCallKey = null
                lastCallPkg = null
                CallInfoProvider.update(null)
            }
            return false
        }

        val baseSource = resolveCallSource(sbn.packageName)
        val isVideo = combinedLower.contains("video call") || combinedLower.contains("whatsapp video")
        val sourceLabel = when {
            baseSource.isNotBlank() && isVideo && !baseSource.contains("video", ignoreCase = true) ->
                "$baseSource Video"
            else -> baseSource
        }
        val caller = extractCallerName(n, baseSource, remoteTexts).ifBlank {
            if (baseSource.isNotBlank()) "$baseSource Call" else "Incoming call"
        }

        lastCallKey = sbn.key
        lastCallPkg = sbn.packageName
        com.example.northstar.data.RideDiagnostics.log(
            "media",
            "INCOMING ${sourceLabel.ifBlank { "phone" }} call: '$caller' (type=$callType mode=$audioMode ring=$ringtoneActive fsi=${n.fullScreenIntent != null} acts=${actionTitles.size})",
        )
        CallInfoProvider.update(
            IncomingCall(
                caller = caller,
                incoming = true,
                source = sourceLabel,
                displayOnly = true,
            )
        )
        Log.d(TAG, "call(INCOMING, src=${sourceLabel.ifBlank { "phone" }}): $caller")
        return true
    }

    /**
     * Recognizes standard [Notification.CATEGORY_CALL] cards, missed-call cards (so they never leak
     * into chat bubbles), and VoIP/WhatsApp call notifications across custom channels, `RemoteViews`,
     * and Android 15/16 lockscreen redaction.
     */
    private fun isCallNotification(
        sbn: StatusBarNotification,
        n: Notification,
        combinedLower: String,
        audioMode: Int,
        ringtoneActive: Boolean,
    ): Boolean {
        if (n.category == Notification.CATEGORY_CALL || n.category == Notification.CATEGORY_MISSED_CALL) {
            return true
        }
        if (sbn.packageName !in VOIP_CALL_PACKAGES) return false
        val ch = n.channelId?.lowercase().orEmpty()
        if (ch.contains("call") || ch.contains("voip") || ch.contains("ring")) return true
        if (n.fullScreenIntent != null || (n.flags and Notification.FLAG_INSISTENT) != 0) return true
        if (combinedLower.contains("voice call") ||
            combinedLower.contains("video call") ||
            combinedLower.contains("audio call") ||
            combinedLower.contains("whatsapp call") ||
            combinedLower.contains("whatsapp video") ||
            combinedLower.contains("whatsapp audio") ||
            combinedLower.contains("incoming call") ||
            combinedLower.contains("group call") ||
            combinedLower.contains("is calling") ||
            combinedLower.contains("missed call")
        ) return true

        // Redacted lockscreen VoIP call fallback: ongoing non-media notification from WhatsApp/VoIP
        // while the device is actively in MODE_RINGTONE / playing a ringtone.
        val hasMediaSession = n.extras?.containsKey(Notification.EXTRA_MEDIA_SESSION) == true
        val looksBackgroundTask = combinedLower.contains("backup") ||
            combinedLower.contains("sending") ||
            combinedLower.contains("downloading") ||
            combinedLower.contains("restoring") ||
            combinedLower.contains("whatsapp web") ||
            combinedLower.contains("linked device")
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) != 0 &&
            !hasMediaSession &&
            !looksBackgroundTask &&
            (audioMode == AudioManager.MODE_RINGTONE || ringtoneActive)
        ) {
            return true
        }
        return false
    }

    /** Returns "" for cellular dialer notifications, or a clean app name ("WhatsApp", etc.) for VoIP. */
    private fun resolveCallSource(pkg: String): String {
        VOIP_CALL_PACKAGES[pkg]?.let { return it }
        val defaultDialer = runCatching {
            getSystemService(TelecomManager::class.java)?.defaultDialerPackage
        }.getOrNull()
        val p = pkg.lowercase()
        val isSystemDialer = pkg == defaultDialer ||
            p.contains("dialer") || p.contains("incallui") || p.contains("telecom") || p == "com.android.phone"
        return if (isSystemDialer) "" else appLabel(pkg)
    }

    /** Safely walks any custom `RemoteViews` (`headsUpContentView`/`bigContentView`/`contentView`) to read visible labels. */
    @Suppress("DEPRECATION")
    private fun extractRemoteViewsTexts(n: Notification): List<String> {
        val views = listOfNotNull(n.headsUpContentView, n.bigContentView, n.contentView)
        if (views.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        fun collectText(v: View?) {
            if (v == null) return
            if (v is TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.isNotBlank()) out.add(t)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) collectText(v.getChildAt(i))
            }
        }
        for (rv in views) {
            runCatching {
                val container = FrameLayout(applicationContext)
                val inflated = rv.apply(applicationContext, container)
                collectText(inflated)
            }
        }
        return out.toList()
    }

    private fun buildCombinedText(n: Notification, remoteTexts: List<String> = emptyList()): String {
        val e = n.extras
        val pub = n.publicVersion?.extras
        return buildList {
            if (e != null) {
                add(e.getCharSequence(Notification.EXTRA_TITLE)?.toString())
                add(e.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString())
                add(e.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString())
                add(e.getCharSequence(Notification.EXTRA_TEXT)?.toString())
                add(e.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString())
                add(e.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString())
                add(e.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString())
                add(e.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString())
            }
            if (pub != null) {
                add(pub.getCharSequence(Notification.EXTRA_TITLE)?.toString())
                add(pub.getCharSequence(Notification.EXTRA_TEXT)?.toString())
            }
            add(n.tickerText?.toString())
            addAll(remoteTexts)
        }.filterNotNull().filter { it.isNotBlank() }.joinToString(" ")
    }

    /**
     * Extracts the human caller name across CallStyle (`EXTRA_CALL_PERSON`), standard extras, and
     * custom VoIP `RemoteViews` — skipping generic app titles and Android 15 lockscreen redaction
     * placeholders (`"Contents hidden"`, `"Voice call"`, etc.).
     */
    private fun extractCallerName(
        n: Notification,
        sourceApp: String,
        remoteTexts: List<String> = emptyList(),
    ): String {
        fun isUsableCallerName(s: String): Boolean {
            val clean = s.trim()
            if (clean.isEmpty()) return false
            val lower = clean.lowercase()
            if (sourceApp.isNotBlank() && lower == sourceApp.lowercase()) return false
            if (lower in GENERIC_NON_CALLER_STRINGS) return false
            if (lower.startsWith("incoming ") || lower.startsWith("ongoing ") || lower.startsWith("missed ")) return false
            if (Regex("^\\d+ new notifications?$").matches(lower)) return false
            if (CALL_TIMER_REGEX.matches(lower)) return false
            return true
        }

        val e = n.extras
        if (e != null && Build.VERSION.SDK_INT >= 31) {
            val person = runCatching {
                BundleCompat.getParcelable(e, Notification.EXTRA_CALL_PERSON, Person::class.java)
            }.getOrNull()
            val pName = person?.name?.toString()?.trim().orEmpty()
            if (isUsableCallerName(pName)) return pName
        }

        if (e != null) {
            val people = runCatching {
                BundleCompat.getParcelableArrayList(e, Notification.EXTRA_PEOPLE_LIST, Person::class.java)
            }.getOrNull().orEmpty()
            people.firstNotNullOfOrNull { it.name?.toString()?.trim()?.takeIf(::isUsableCallerName) }
                ?.let { return it }

            for (key in listOf(
                Notification.EXTRA_CONVERSATION_TITLE,
                Notification.EXTRA_TITLE,
                Notification.EXTRA_TITLE_BIG,
            )) {
                val cand = e.getCharSequence(key)?.toString()?.trim().orEmpty()
                if (isUsableCallerName(cand)) return cand
            }

            val text = e.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            if (text.isNotBlank()) {
                val fromIdx = text.lowercase().indexOf(" from ")
                if (fromIdx >= 0 && fromIdx + 6 < text.length) {
                    val afterFrom = text.substring(fromIdx + 6).trim()
                    if (isUsableCallerName(afterFrom)) return afterFrom
                }
                if (isUsableCallerName(text)) return text
            }
        }

        remoteTexts.firstOrNull(::isUsableCallerName)?.let { return it }
        return ""
    }

    /**
     * Messaging notifications → dash alert card (opt-in via AlertPrefs). Trusts either
     * the msg category or a known messaging package; skips group summaries, call/missed-call
     * cards, and lockscreen-redacted placeholders.
     */
    private fun maybePostMessageAlert(
        sbn: StatusBarNotification,
        n: Notification,
        combinedLower: String,
    ) {
        if (!com.example.northstar.data.AlertPrefs.messagesOnDash(applicationContext)) return
        if (n.category == Notification.CATEGORY_CALL || n.category == Notification.CATEGORY_MISSED_CALL) return
        if (combinedLower.contains("missed voice call") || combinedLower.contains("missed video call")) return
        val isMsgCategory = n.category == Notification.CATEGORY_MESSAGE ||
            n.category == Notification.CATEGORY_EMAIL
        val isMsgApp = sbn.packageName in MESSAGING_PACKAGES
        if (!isMsgCategory && !isMsgApp) return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = n.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        if (text.trim().lowercase() in setOf("contents hidden", "sensitive notification content hidden")) return
        com.example.northstar.dash.DashAlertBus.post(
            title.ifBlank { appLabel(sbn.packageName) },
            text,
        )
        Log.d(TAG, "message alert: $title")
    }

    private fun appLabel(pkg: String): String = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault("Call")

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.key == lastCallKey || sbn.packageName == lastCallPkg ||
            (lastCallKey == null && sbn.notification?.category == Notification.CATEGORY_CALL)
        ) {
            lastCallKey = null
            lastCallPkg = null
            CallInfoProvider.update(null)
        }
    }
}
