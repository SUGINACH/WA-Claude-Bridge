package com.moti.waclaude

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import java.util.Locale

class BridgeService : AccessibilityService(), TextToSpeech.OnInitListener {

    companion object {
        const val WA = "com.whatsapp"
        const val CLAUDE = "com.anthropic.claude"
        const val PROMPT_HEAD = "נסח בשמי"
    }

    data class Msg(val sender: String, val text: String, val open: PendingIntent?, val fromScreen: Boolean = false)

    private val h = Handler(Looper.getMainLooper())
    private lateinit var tts: TextToSpeech
    private var recognizer: SpeechRecognizer? = null
    private val queue = ArrayDeque<Msg>()
    private var busy = false
    private var current: Msg? = null
    private var reply: String? = null
    private var waitingClaude = false
    private var claudeStart = 0L
    private var lastSnapshot = ""
    private var stableSince = 0L
    private var afterSpeak: (() -> Unit)? = null

    private val prefs get() = getSharedPreferences("cfg", MODE_PRIVATE)
    private fun sendWord() = prefs.getString("sendWord", "שלח") ?: "שלח"
    private fun cancelWord() = prefs.getString("cancelWord", "בטל") ?: "בטל"

    override fun onServiceConnected() {
        tts = TextToSpeech(this, this)
        addFloatingButton()
    }

    override fun onInit(status: Int) {
        tts.language = Locale("he", "IL")
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { h.post { val f = afterSpeak; afterSpeak = null; f?.invoke() } }
            @Deprecated("") override fun onError(id: String?) { h.post { val f = afterSpeak; afterSpeak = null; f?.invoke() } }
        })
    }

    override fun onInterrupt() {}

    // 1. הודעה חדשה בוואטסאפ
    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return
        if (e.packageName?.toString() != WA) return
        val n = e.parcelableData as? Notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val sender = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        val text = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: return
        if (text.isBlank()) return
        queue.addLast(Msg(sender, text, n.contentIntent))
        if (prefs.getBoolean("auto", true)) processNext()
    }

    // 2. פתיחת Claude והקלדת ההודעה
    private fun processNext() {
        if (busy) return
        val m = queue.removeFirstOrNull() ?: return
        busy = true; current = m; reply = null
        speak("הודעה מ${m.sender}: ${m.text}")
        val launch = packageManager.getLaunchIntentForPackage(CLAUDE)
            ?: return fail("אפליקציית Claude לא נמצאה במכשיר")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        h.postDelayed({ typeIntoClaude(m, 0) }, 2500)
    }

    private fun typeIntoClaude(m: Msg, tries: Int) {
        val input = rootInActiveWindow?.let { findEditable(it) }
        if (input == null) {
            if (tries < 5) h.postDelayed({ typeIntoClaude(m, tries + 1) }, 1000)
            else fail("לא נמצא שדה כתיבה ב-Claude")
            return
        }
        val prompt = "$PROMPT_HEAD תשובה קצרה בעברית, בפסקה אחת, להודעת וואטסאפ מ${m.sender}. " +
            "החזר רק את נוסח התשובה, בלי הסברים.\n" +
            (if (m.fromScreen) "ההודעות האחרונות בשיחה, ייתכן שחלקן שלי:\n" else "ההודעה: ") + m.text
        setText(input, prompt)
        h.postDelayed({
            val send = rootInActiveWindow?.let { findByDesc(it, listOf("send", "שלח", "שליחה")) }
            if (send == null) { fail("לא נמצא כפתור שליחה ב-Claude"); return@postDelayed }
            send.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            waitingClaude = true; claudeStart = SystemClock.uptimeMillis()
            lastSnapshot = ""; stableSince = 0L
            h.postDelayed({ pollClaude() }, 3000)
        }, 700)
    }

    // 3. המתנה לתשובה: כשהטקסט לא משתנה 3 שניות, התשובה מוכנה
    private fun pollClaude() {
        if (!waitingClaude) return
        val texts = mutableListOf<String>()
        rootInActiveWindow?.let { collectTexts(it, texts) }
        val i = texts.indexOfLast { it.startsWith(PROMPT_HEAD) }
        val candidate = if (i >= 0) texts.drop(i + 1).filter { it.length > 1 }.maxByOrNull { it.length } ?: "" else ""
        val now = SystemClock.uptimeMillis()
        if (candidate != lastSnapshot) { lastSnapshot = candidate; stableSince = now }
        else if (candidate.isNotBlank() && now - stableSince > 3000) { waitingClaude = false; gotReply(candidate); return }
        if (now - claudeStart > 90_000) { waitingClaude = false; fail("לא התקבלה תשובה מ-Claude"); return }
        h.postDelayed({ pollClaude() }, 1000)
    }

    // 4. העתקה, חזרה לצ'אט בוואטסאפ והדבקה
    private fun gotReply(r: String) {
        reply = r
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("reply", r))
        val m = current
        if (m?.open != null) { try { m.open.send() } catch (_: Exception) {} }
        else packageManager.getLaunchIntentForPackage(WA)?.let { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        h.postDelayed({ pasteInWhatsApp(r, 0) }, 2000)
    }

    private fun pasteInWhatsApp(r: String, tries: Int) {
        val entry = rootInActiveWindow?.findAccessibilityNodeInfosByViewId("$WA:id/entry")?.firstOrNull()
        if (entry == null) {
            if (tries < 5) h.postDelayed({ pasteInWhatsApp(r, tries + 1) }, 1000)
            else fail("שדה ההודעה בוואטסאפ לא נמצא. התשובה הועתקה ללוח")
            return
        }
        val m = current
        if (m != null && m.fromScreen) {
            // בדיקת בטיחות: מדביקים רק אם חזרנו לאותה שיחה
            val shown = rootInActiveWindow?.findAccessibilityNodeInfosByViewId("$WA:id/conversation_contact_name")
                ?.firstOrNull()?.text?.toString()
            if (shown != m.sender) { fail("נפתחה שיחה אחרת בוואטסאפ. התשובה הועתקה ללוח"); return }
        }
        setText(entry, r)
        if (prefs.getBoolean("fullAuto", false)) {
            // שליחה אוטומטית מלאה: רק אם הודלקה בהגדרות
            h.postDelayed({ clickSend(); done() }, 800)
        } else {
            speak("התשובה המוצעת: $r. להגיד ${sendWord()} או ${cancelWord()}") { listen() }
        }
    }

    // 5. פקודות קוליות
    private fun listen() {
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(b: Bundle) {
                    val said = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.joinToString(" ") ?: ""
                    handleCommand(said)
                }
                override fun onError(error: Int) { speak("לא שמעתי. לחץ על הכפתור כדי לנסות שוב") }
                override fun onReadyForSpeech(p: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(b: Bundle?) {}
                override fun onEvent(t: Int, b: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "he-IL")
            })
        }
    }

    private fun handleCommand(s: String) {
        when {
            reply != null && s.contains(sendWord()) -> { clickSend(); speak("נשלח"); done() }
            reply != null && s.contains(cancelWord()) -> { speak("בוטל. הטקסט נשאר בשדה לעריכה"); done() }
            s.contains("הקרא") -> speak(reply ?: "אין תשובה ממתינה")
            s.contains("ענה") -> if (queue.isEmpty()) speak("אין הודעות ממתינות") else processNext()
            s.contains("עצור") -> { prefs.edit().putBoolean("auto", false).apply(); speak("מצב אוטומטי כבוי") }
            s.contains("הפעל") -> { prefs.edit().putBoolean("auto", true).apply(); speak("מצב אוטומטי פועל"); processNext() }
            else -> speak("לא הבנתי: $s")
        }
    }

    private fun clickSend() {
        rootInActiveWindow?.findAccessibilityNodeInfosByViewId("$WA:id/send")?.firstOrNull()
            ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun done() {
        busy = false; current = null; reply = null
        if (prefs.getBoolean("auto", true)) h.postDelayed({ processNext() }, 1500)
    }

    private fun fail(why: String) {
        speak(why); busy = false; current = null; waitingClaude = false
    }

    // 6א. הפעלה ידנית בשיחה שפתוחה כרגע בוואטסאפ
    private fun processCurrentChat() {
        val root = rootInActiveWindow
        if (root?.packageName?.toString() != WA) { listen(); return }
        val name = root.findAccessibilityNodeInfosByViewId("$WA:id/conversation_contact_name")
            .firstOrNull()?.text?.toString()
        val msgs = root.findAccessibilityNodeInfosByViewId("$WA:id/message_text")
            .mapNotNull { it.text?.toString() }
        if (name == null || msgs.isEmpty()) { speak("פתח שיחה בוואטסאפ ולחץ שוב"); return }
        if (busy) { speak("עדיין מטפל בהודעה קודמת"); return }
        queue.addFirst(Msg(name, msgs.takeLast(5).joinToString("\n"), null, fromScreen = true))
        processNext()
    }

    // 6ב. כפתור צף: לחיצה בתוך שיחה = טיפול בשיחה הזו; לחיצה ארוכה או מחוץ לוואטסאפ = פקודה קולית
    private fun addFloatingButton() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val lp = WindowManager.LayoutParams(
            130, 130,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        val b = Button(this).apply {
            text = "🎤"; alpha = 0.8f
            setOnClickListener { processCurrentChat() }
            setOnLongClickListener { listen(); true }
        }
        wm.addView(b, lp)
    }

    // עזרים
    private fun speak(t: String, then: (() -> Unit)? = null) {
        afterSpeak = then
        tts.speak(t, TextToSpeech.QUEUE_FLUSH, null, "u${SystemClock.uptimeMillis()}")
    }

    private fun setText(n: AccessibilityNodeInfo, t: String) {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t)
        })
    }

    private fun findEditable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (n.isEditable) return n
        for (i in 0 until n.childCount) n.getChild(i)?.let { c -> findEditable(c)?.let { return it } }
        return null
    }

    private fun findByDesc(n: AccessibilityNodeInfo, words: List<String>): AccessibilityNodeInfo? {
        val d = (n.contentDescription ?: "").toString().lowercase()
        if (n.isClickable && words.any { d.contains(it) }) return n
        for (i in 0 until n.childCount) n.getChild(i)?.let { c -> findByDesc(c, words)?.let { return it } }
        return null
    }

    private fun collectTexts(n: AccessibilityNodeInfo, out: MutableList<String>) {
        n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        for (i in 0 until n.childCount) n.getChild(i)?.let { collectTexts(it, out) }
    }
}
