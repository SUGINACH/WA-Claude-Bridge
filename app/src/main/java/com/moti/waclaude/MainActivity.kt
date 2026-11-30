package com.moti.waclaude

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.*

class MainActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1)
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 60, 40, 40) }
        val sendWord = EditText(this).apply { hint = "מילת שליחה"; setText(p.getString("sendWord", "שלח")) }
        val cancelWord = EditText(this).apply { hint = "מילת ביטול"; setText(p.getString("cancelWord", "בטל")) }
        val auto = Switch(this).apply { text = "מצב אוטומטי (העברה ל-Claude לבד)"; isChecked = p.getBoolean("auto", true) }
        val fullAuto = Switch(this).apply { text = "שליחה אוטומטית מלאה (בלי אישור)"; isChecked = p.getBoolean("fullAuto", false) }
        val save = Button(this).apply { text = "שמור"; setOnClickListener {
            p.edit().putString("sendWord", sendWord.text.toString().trim())
                .putString("cancelWord", cancelWord.text.toString().trim())
                .putBoolean("auto", auto.isChecked).putBoolean("fullAuto", fullAuto.isChecked).apply()
            Toast.makeText(this@MainActivity, "נשמר", Toast.LENGTH_SHORT).show() } }
        val acc = Button(this).apply { text = "הפעל שירות נגישות"; setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } }
        listOf(sendWord, cancelWord, auto, fullAuto, save, acc).forEach { box.addView(it) }
        setContentView(box)
    }
}
