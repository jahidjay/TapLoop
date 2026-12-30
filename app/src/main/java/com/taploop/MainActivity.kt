package com.taploop

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Setup screen: turn the service on, show the panel, manage profiles. */
@SuppressLint("SetTextI18n")
class MainActivity : Activity() {
    private lateinit var col: LinearLayout

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Store.load(this)
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(col)
        })
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        col.removeAllViews()
        val on = AutoService.instance != null
        text(if (on) "Service is ON" else "Service is OFF", 20f)
        text(
            "1. Turn on TapLoop under Accessibility (Installed apps / Downloaded services).\n" +
                "2. Open your game. Use the floating panel:\n" +
                "    +   add a step: touch the spot to tap\n" +
                "    ≡   steps, timers and conditions\n" +
                "    ◎   show / hide step markers\n" +
                "    ▶   start, ■ stop    ×  hide panel\n" +
                "3. Drag the panel by its text. Keep it off the spots being tapped or checked.", 14f
        )
        button(if (on) "Accessibility settings" else "Turn on in Accessibility settings") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        button("Show floating panel") {
            val s = AutoService.instance
            if (s == null) Toast.makeText(this, "Turn the service on first", Toast.LENGTH_SHORT).show()
            else s.showPanel()
        }

        text("Profiles (tap to make active)", 16f)
        Store.profiles.forEachIndexed { i, p ->
            button((if (i == Store.active) "●  " else "○  ") + p.name + "  ·  ${p.steps.size} steps") {
                Store.active = i
                Store.save(this)
                render()
            }
        }
        val name = EditText(this).apply { hint = "New profile name"; setSingleLine() }
        col.addView(name)
        button("Add profile") {
            val n = name.text.toString().trim()
            if (n.isNotEmpty()) {
                Store.profiles.add(Profile().apply { this.name = n })
                Store.active = Store.profiles.size - 1
                Store.save(this)
                render()
            }
        }
        button("Delete active profile") {
            if (Store.profiles.size > 1) {
                Store.profiles.removeAt(Store.active)
                Store.active = 0
                Store.save(this)
                render()
            } else Toast.makeText(this, "Keep at least one profile", Toast.LENGTH_SHORT).show()
        }
    }

    private fun text(t: String, size: Float) = col.addView(TextView(this).apply {
        text = t
        textSize = size
        val p = (8 * resources.displayMetrics.density).toInt()
        setPadding(0, p, 0, p)
    })

    private fun button(t: String, f: () -> Unit) = col.addView(Button(this).apply {
        text = t
        isAllCaps = false
        setOnClickListener { f() }
    })
}
