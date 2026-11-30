package com.moti.waclaude

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*

class MainActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1)
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 60, 40, 40)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        fun label(t: String) = TextView(this).apply { text = t; textSize = 16f; setPadding(0, 30, 0, 6) }

        val chat = EditText(this).apply { setText(p.getString("chatName", "ואטסאפ")) }
        val sendWord = EditText(this).apply { setText(p.getString("sendWord", "שלח")) }
        val cancelWord = EditText(this).apply { setText(p.getString("cancelWord", "בטל")) }
        val auto = Switch(this).apply { text = "מצב אוטומטי (הודעות נכנסות עוברות ל-Claude לבד)"; isChecked = p.getBoolean("auto", true) }
        val fullAuto = Switch(this).apply { text = "שליחה אוטומטית מלאה (בלי חלון אישור)"; isChecked = p.getBoolean("fullAuto", false) }
        val quiet = Switch(this).apply { text = "פעולה שקטה (הודעות קצרות על המסך במקום הקראה)"; isChecked = p.getBoolean("quiet", true) }

        val rNone = RadioButton(this).apply { text = "ללא סינון"; id = View.generateViewId() }
        val rWhite = RadioButton(this).apply { text = "רשימה לבנה: רק השמות ברשימה"; id = View.generateViewId() }
        val rBlack = RadioButton(this).apply { text = "רשימה שחורה: כולם חוץ מהשמות ברשימה"; id = View.generateViewId() }
        val group = RadioGroup(this).apply { addView(rNone); addView(rWhite); addView(rBlack) }
        when (p.getString("listMode", "none")) {
            "white" -> group.check(rWhite.id)
            "black" -> group.check(rBlack.id)
            else -> group.check(rNone.id)
        }
        val names = EditText(this).apply {
            hint = "שם בכל שורה, כפי שמופיע בוואטסאפ"
            setText(p.getString("names", ""))
            minLines = 4
            gravity = Gravity.TOP or Gravity.START
        }

        val save = Button(this).apply {
            text = "שמור"
            setOnClickListener {
                val mode = when (group.checkedRadioButtonId) { rWhite.id -> "white"; rBlack.id -> "black"; else -> "none" }
                p.edit()
                    .putString("chatName", chat.text.toString().trim())
                    .putString("sendWord", sendWord.text.toString().trim())
                    .putString("cancelWord", cancelWord.text.toString().trim())
                    .putBoolean("auto", auto.isChecked)
                    .putBoolean("fullAuto", fullAuto.isChecked)
                    .putBoolean("quiet", quiet.isChecked)
                    .putString("listMode", mode)
                    .putString("names", names.text.toString())
                    .apply()
                Toast.makeText(this@MainActivity, "נשמר", Toast.LENGTH_SHORT).show()
            }
        }
        val acc = Button(this).apply {
            text = "הפעל שירות נגישות"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        listOf(
            label("שם השיחה ב-Claude"), chat,
            label("מילת שליחה בקול"), sendWord,
            label("מילת ביטול בקול"), cancelWord,
            label("מצבי פעולה"), auto, fullAuto, quiet,
            label("סינון אנשי קשר (במצב אוטומטי)"), group, names,
            save, acc
        ).forEach { box.addView(it) }
        setContentView(ScrollView(this).apply { addView(box) })
    }
}
