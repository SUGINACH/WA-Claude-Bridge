package com.moti.waclaude

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class BridgeService : AccessibilityService(), TextToSpeech.OnInitListener {

    companion object {
        const val WA = "com.whatsapp"
        const val CLAUDE = "com.anthropic.claude"
        const val PROMPT_HEAD = "נסח בשמי"
        const val OPEN = "⟪"
        const val CLOSE = "⟫"
        const val JOB_TIMEOUT = 150_000L
        val ANSWER = Regex("$OPEN([^$CLOSE]+)$CLOSE")
    }

    data class Msg(val sender: String, val text: String, val open: PendingIntent?, val fromScreen: Boolean = false)

    private val h = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private lateinit var wm: WindowManager
    private var floatBtn: View? = null
    private var dialog: View? = null
    private var dialogSend: (() -> Unit)? = null
    private var dialogCancel: (() -> Unit)? = null

    private val queue = ArrayDeque<Msg>()
    private val seen = ArrayDeque<String>()
    private var busy = false
    private var busySince = 0L
    private var job = 0                      // מזהה המשימה; משימה שבוטלה לא ממשיכה
    private var current: Msg? = null
    private var lastSnapshot = ""
    private var stableSince = 0L
    private var waitStart = 0L

    private val prefs get() = getSharedPreferences("cfg", MODE_PRIVATE)
    private fun sendWord() = prefs.getString("sendWord", "שלח") ?: "שלח"
    private fun cancelWord() = prefs.getString("cancelWord", "בטל") ?: "בטל"
    private fun chatName() = (prefs.getString("chatName", "ואטסאפ") ?: "ואטסאפ").trim()
    private fun quiet() = prefs.getBoolean("quiet", true)

    override fun onServiceConnected() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        tts = TextToSpeech(this, this)
        addFloatingButton()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) { tts?.language = Locale("he", "IL"); ttsReady = true }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        tts?.shutdown()
        removeView(dialog); dialog = null
        removeView(floatBtn); floatBtn = null
        super.onDestroy()
    }

    // ---------- 1. הודעה נכנסת בוואטסאפ (מצב אוטומטי) ----------
    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return
        if (e.packageName?.toString() != WA) return
        val n = e.parcelableData as? Notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val sender = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        val text = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: return
        if (text.isBlank() || !allowed(sender)) return
        val key = "$sender|$text"
        if (seen.contains(key)) return           // וואטסאפ מעדכן התראות שוב ושוב
        seen.addLast(key); if (seen.size > 30) seen.removeFirst()
        queue.addLast(Msg(sender, text, n.contentIntent))
        if (prefs.getBoolean("auto", true)) processNext()
    }

    // רשימה לבנה / שחורה
    private fun allowed(sender: String): Boolean {
        val names = (prefs.getString("names", "") ?: "").lines().map { it.trim() }.filter { it.isNotEmpty() }
        val hit = names.any { sender.contains(it, ignoreCase = true) }
        return when (prefs.getString("listMode", "none")) { "white" -> hit; "black" -> !hit; else -> true }
    }

    // ---------- ניהול משימה ----------
    private fun later(ms: Long, f: () -> Unit) {
        val id = job
        h.postDelayed({ if (id == job) f() }, ms)
    }

    private fun processNext() {
        if (busy) {
            if (dialog == null && SystemClock.uptimeMillis() - busySince > JOB_TIMEOUT) reset("הפעולה הקודמת נתקעה ובוטלה")
            else return
        }
        val m = queue.removeFirstOrNull() ?: return
        job++; busy = true; busySince = SystemClock.uptimeMillis(); current = m
        val launch = packageManager.getLaunchIntentForPackage(CLAUDE)
            ?: return fail("אפליקציית Claude לא נמצאה במכשיר")
        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        later(2500) { openMenu(0) }
        later(JOB_TIMEOUT) { fail("הפעולה לא הושלמה בזמן ובוטלה") }   // שומר שלא ייתקע
    }

    private fun reset(why: String?) {
        job++; busy = false; current = null
        closeDialog()
        why?.let { notify(it) }
    }

    private fun done() {
        reset(null)
        if (prefs.getBoolean("auto", true)) h.postDelayed({ processNext() }, 1500)
    }

    private fun fail(why: String) { notify(why); done() }

    // ---------- 2. מעבר לשיחה הקבועה ב-Claude ----------
    private fun openMenu(tries: Int) {
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != CLAUDE) {
            if (tries < 5) later(1000) { openMenu(tries + 1) } else fail("Claude לא נפתח")
            return
        }
        val menu = findNode(root) { n -> n.isClickable && listOf("menu", "תפריט", "sidebar", "drawer", "navigation", "היסטוריה").any { desc(n).contains(it) } }
        if (menu == null) {
            if (tries < 3) { later(1000) { openMenu(tries + 1) }; return }
            notify("לא נמצא תפריט השיחות ב-Claude, ממשיך בשיחה הפתוחה")
            later(500) { typeIntoClaude(0) }
            return
        }
        menu.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        later(1500) { pickChat(0) }
    }

    private fun pickChat(tries: Int) {
        val root = rootInActiveWindow
        val name = chatName()
        val node = root?.let { r ->
            findNode(r) { n -> n.text?.toString()?.trim() == name || n.contentDescription?.toString()?.trim() == name }
        }
        if (node != null) {
            clickUp(node)
            later(2000) { typeIntoClaude(0) }
            return
        }
        if (tries < 2) { later(1000) { pickChat(tries + 1) }; return }
        val newChat = root?.let { r ->
            findNode(r) { n -> n.isClickable && listOf("new chat", "שיחה חדשה", "צ'אט חדש", "start new").any { label(n).contains(it) } }
        }
        if (newChat != null) {
            newChat.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            notify("לא נמצאה שיחה בשם \"$name\" ב-Claude. נפתחה שיחה חדשה. שנה את שמה ל\"$name\" כדי שתימצא בפעם הבאה")
        } else {
            performGlobalAction(GLOBAL_ACTION_BACK)
            notify("לא נמצאה שיחה בשם \"$name\", ממשיך בשיחה הפתוחה")
        }
        later(2000) { typeIntoClaude(0) }
    }

    // ---------- הקלדה ב-Claude ----------
    private fun typeIntoClaude(tries: Int) {
        val m = current ?: return
        val input = rootInActiveWindow?.let { r -> findNode(r) { it.isEditable } }
        if (input == null) {
            if (tries < 5) later(1000) { typeIntoClaude(tries + 1) } else fail("לא נמצא שדה כתיבה ב-Claude")
            return
        }
        // הסימנים מופיעים כאן בסדר הפוך (סוגר ואז פותח), כדי שההנחיה עצמה לא תזוהה כתשובה
        val prompt = "$PROMPT_HEAD תשובה קצרה בעברית, בפסקה אחת, להודעת וואטסאפ מ${m.sender}. " +
            "סיים את נוסח התשובה בסימן $CLOSE והתחל אותו בסימן $OPEN, בלי שום טקסט מחוץ לסימנים.\n" +
            (if (m.fromScreen) "ההודעות האחרונות בשיחה, ייתכן שחלקן שלי:\n" else "ההודעה:\n") + m.text
        setText(input, prompt)
        later(700) {
            val send = rootInActiveWindow?.let { r ->
                findNode(r) { n -> n.isClickable && listOf("send", "שלח", "שליחה").any { desc(n).contains(it) } }
            }
            if (send == null) { fail("לא נמצא כפתור שליחה ב-Claude"); return@later }
            send.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            waitStart = SystemClock.uptimeMillis(); lastSnapshot = ""; stableSince = 0L
            later(3000) { pollClaude() }
        }
    }

    // ---------- 7. זיהוי התשובה: רק טקסט בין הסימנים, ורק אחרי שהכתיבה הסתיימה ----------
    private fun pollClaude() {
        val root = rootInActiveWindow
        val texts = mutableListOf<String>()
        root?.let { collectTexts(it, texts) }
        val i = texts.indexOfLast { it.startsWith(PROMPT_HEAD) }
        val after = if (i >= 0) texts.drop(i + 1).joinToString("\n") else ""
        val answer = ANSWER.findAll(after).lastOrNull()?.groupValues?.get(1)?.trim() ?: ""
        val generating = root?.let { r ->
            findNode(r) { n -> n.isClickable && listOf("stop", "עצור", "הפסק").any { desc(n).contains(it) } }
        } != null
        val now = SystemClock.uptimeMillis()
        if (answer != lastSnapshot) { lastSnapshot = answer; stableSince = now }
        else if (answer.isNotBlank() && !generating && now - stableSince > 1500) { gotReply(answer); return }
        if (now - waitStart > 90_000) { fail("לא התקבלה תשובה מ-Claude"); return }
        later(1000) { pollClaude() }
    }

    private fun gotReply(r: String) {
        copy(r)
        if (prefs.getBoolean("fullAuto", false)) deliver(r, send = true) else showReplyDialog(r)
    }

    // ---------- 4. חלון אישור לפני שליחה ----------
    private fun showReplyDialog(r: String) {
        val m = current ?: return done()
        job++   // מבטל את שעון הזמן הקצוב בזמן שהחלון פתוח
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(40, 40, 40, 40)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        box.addView(TextView(this).apply {
            text = "תשובה ל${m.sender}"; textSize = 18f; setTypeface(null, Typeface.BOLD); setTextColor(Color.BLACK)
        })
        val edit = EditText(this).apply { setText(r); textSize = 17f; minLines = 3; maxLines = 10; setTextColor(Color.BLACK) }
        box.addView(edit)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun btn(t: String, color: Int, f: () -> Unit) = Button(this).apply {
            text = t; textSize = 18f; setBackgroundColor(color); setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, 170, 1f).apply { setMargins(8, 24, 8, 0) }
            setOnClickListener { f() }
        }
        dialogSend = { val t = edit.text.toString(); closeDialog(); deliver(t, send = true) }
        val paste = { val t = edit.text.toString(); closeDialog(); deliver(t, send = false) }
        dialogCancel = { closeDialog(); notify("בוטל. התשובה הועתקה ללוח"); done() }
        row.addView(btn("אישור ושליחה", Color.rgb(37, 150, 90)) { dialogSend?.invoke() })
        row.addView(btn("הדבק בלבד", Color.rgb(40, 110, 200)) { paste() })
        row.addView(btn("ביטול", Color.rgb(190, 60, 60)) { dialogCancel?.invoke() })
        box.addView(row)
        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER; dimAmount = 0.4f }
        dialog = box
        wm.addView(box, lp)
    }

    private fun closeDialog() {
        removeView(dialog); dialog = null; dialogSend = null; dialogCancel = null
    }

    // ---------- הדבקה (ושליחה) בוואטסאפ ----------
    private fun deliver(r: String, send: Boolean) {
        val m = current ?: return done()
        busySince = SystemClock.uptimeMillis()
        copy(r)
        val open = m.open
        if (open != null) { try { open.send() } catch (_: Exception) {} }
        else packageManager.getLaunchIntentForPackage(WA)?.let { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        later(2000) { pasteInWhatsApp(r, send, 0) }
        later(30_000) { fail("ההדבקה בוואטסאפ לא הושלמה. התשובה הועתקה ללוח") }
    }

    private fun pasteInWhatsApp(r: String, send: Boolean, tries: Int) {
        val m = current ?: return
        val root = rootInActiveWindow
        val entry = root?.findAccessibilityNodeInfosByViewId("$WA:id/entry")?.firstOrNull()
        if (root == null || entry == null) {
            if (tries < 5) later(1000) { pasteInWhatsApp(r, send, tries + 1) }
            else fail("שדה ההודעה בוואטסאפ לא נמצא. התשובה הועתקה ללוח")
            return
        }
        if (m.fromScreen) {
            // בדיקת בטיחות: מדביקים רק אם חזרנו לאותה שיחה
            val shown = root.findAccessibilityNodeInfosByViewId("$WA:id/conversation_contact_name")
                .firstOrNull()?.text?.toString()
            if (shown != m.sender) { fail("נפתחה שיחה אחרת בוואטסאפ. התשובה הועתקה ללוח"); return }
        }
        setText(entry, r)
        if (send) later(700) { clickSend(); notify("נשלח"); done() }
        else { notify("הודבק. אפשר לערוך ולשלוח"); done() }
    }

    private fun clickSend() {
        rootInActiveWindow?.findAccessibilityNodeInfosByViewId("$WA:id/send")?.firstOrNull()
            ?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    // ---------- הפעלה ידנית בשיחה הפתוחה ----------
    private fun processCurrentChat() {
        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() != WA) { listen(); return }
        val name = root.findAccessibilityNodeInfosByViewId("$WA:id/conversation_contact_name")
            .firstOrNull()?.text?.toString()
        val msgs = root.findAccessibilityNodeInfosByViewId("$WA:id/message_text")
            .mapNotNull { it.text?.toString() }
        if (name == null || msgs.isEmpty()) { notify("פתח שיחה בוואטסאפ ולחץ שוב"); return }
        // 6. לא נתקעים: לחיצה חדשה מבטלת פעולה קודמת שלא הושלמה
        if (busy) reset("הפעולה הקודמת בוטלה")
        queue.addFirst(Msg(name, msgs.takeLast(5).joinToString("\n"), null, fromScreen = true))
        processNext()
    }

    // ---------- פקודות קוליות (לחיצה על הכפתור מחוץ לוואטסאפ) ----------
    private fun listen() {
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(b: Bundle) {
                    handleCommand(b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.joinToString(" ") ?: "")
                }
                override fun onError(error: Int) { notify("לא שמעתי, נסה שוב") }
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
            dialog != null && s.contains(sendWord()) -> dialogSend?.invoke()
            dialog != null && s.contains(cancelWord()) -> dialogCancel?.invoke()
            s.contains("ענה") -> if (queue.isEmpty()) notify("אין הודעות ממתינות") else processNext()
            s.contains("עצור") -> { prefs.edit().putBoolean("auto", false).apply(); notify("מצב אוטומטי כבוי") }
            s.contains("הפעל") -> { prefs.edit().putBoolean("auto", true).apply(); notify("מצב אוטומטי פועל"); processNext() }
            else -> notify("לא הבנתי: $s")
        }
    }

    // ---------- כפתור צף: לחיצה = טיפול / פקודה קולית; לחיצה ארוכה = סגירה ----------
    private fun addFloatingButton() {
        val lp = WindowManager.LayoutParams(
            130, 130,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        val b = Button(this).apply {
            text = "🎤"; alpha = 0.8f
            setOnClickListener { processCurrentChat() }
            setOnLongClickListener { confirmClose(); true }
        }
        floatBtn = b
        wm.addView(b, lp)
    }

    // 5. סגירת הגשר באישור
    private fun confirmClose() {
        if (dialog != null) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(40, 40, 40, 40)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        box.addView(TextView(this).apply {
            text = "לסגור את הגשר? כדי להפעיל שוב: הגדרות ← נגישות ← WA-Claude Bridge"
            textSize = 18f; setTextColor(Color.BLACK)
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun btn(t: String, color: Int, f: () -> Unit) = Button(this).apply {
            text = t; textSize = 18f; setBackgroundColor(color); setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, 170, 1f).apply { setMargins(8, 24, 8, 0) }
            setOnClickListener { f() }
        }
        row.addView(btn("סגור", Color.rgb(190, 60, 60)) { removeView(box); disableSelf() })
        row.addView(btn("ביטול", Color.GRAY) { removeView(box) })
        box.addView(row)
        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER; dimAmount = 0.4f }
        wm.addView(box, lp)
    }

    // ---------- עזרים ----------
    // 3. פעולה שקטה: הודעה קצרה על המסך במקום הקראה
    private fun notify(t: String) {
        if (quiet() || !ttsReady) Toast.makeText(this, t, Toast.LENGTH_LONG).show()
        else tts?.speak(t, TextToSpeech.QUEUE_FLUSH, null, "u${SystemClock.uptimeMillis()}")
    }

    private fun copy(t: String) {
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("reply", t))
    }

    private fun removeView(v: View?) {
        if (v != null) try { wm.removeView(v) } catch (_: Exception) {}
    }

    private fun setText(n: AccessibilityNodeInfo, t: String) {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t)
        })
    }

    private fun desc(n: AccessibilityNodeInfo) = (n.contentDescription ?: "").toString().lowercase()
    private fun label(n: AccessibilityNodeInfo) = desc(n) + " " + (n.text ?: "").toString().lowercase()

    private fun findNode(n: AccessibilityNodeInfo, pred: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (pred(n)) return n
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            findNode(c, pred)?.let { return it }
        }
        return null
    }

    private fun clickUp(n: AccessibilityNodeInfo) {
        var x: AccessibilityNodeInfo? = n
        while (x != null && !x.isClickable) x = x.parent
        x?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun collectTexts(n: AccessibilityNodeInfo, out: MutableList<String>) {
        n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        for (i in 0 until n.childCount) n.getChild(i)?.let { collectTexts(it, out) }
    }
}
