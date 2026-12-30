package com.taploop

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The whole runtime: floating panel, setup dialogs, taps/swipes and screen reading.
 * Accessibility gives all of that with one permission and no foreground service.
 */
@SuppressLint("SetTextI18n", "ClickableViewAccessibility")
class AutoService : AccessibilityService() {
    companion object {
        var instance: AutoService? = null
    }

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newSingleThreadExecutor()
    private val ctx by lazy { ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault) }

    private var panel: View? = null
    private var panelLp: WindowManager.LayoutParams? = null
    private var statusTv: TextView? = null
    private var playBtn: TextView? = null
    private var dialog: View? = null
    private var markers: View? = null
    private var picker: View? = null

    private var engine: Engine? = null
    private var lastPkg: String? = null
    private var targetPkg: String? = null
    private val appCache = HashMap<String, Boolean>()

    // ---------------------------------------------------------------- lifecycle

    override fun onServiceConnected() {
        instance = this
        wm = getSystemService(WindowManager::class.java)
        Store.load(this)
        showPanel()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        engine?.interrupt()
        engine = null
        listOf(panel, dialog, markers, picker).forEach { remove(it) }
        panel = null; dialog = null; markers = null; picker = null
        if (instance === this) instance = null
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName || !isUserApp(pkg)) return
        lastPkg = pkg
        val t = targetPkg
        if (engine != null && Store.cur.stopOnExit && t != null && pkg != t) stopRun("Stopped:\nleft the app")
    }

    /** True for things the user can switch to (apps, launcher) - not system UI, dialogs or the keyboard. */
    private fun isUserApp(pkg: String) = appCache.getOrPut(pkg) {
        val ime = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        if (ime != null && ime.startsWith("$pkg/")) return@getOrPut false
        val home = packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0
        )?.activityInfo?.packageName
        pkg == home || packageManager.getLaunchIntentForPackage(pkg) != null
    }

    // ---------------------------------------------------------------- run control

    private fun toggleRun() {
        if (engine != null) {
            stopRun("Stopped")
            return
        }
        closeDialog()
        hideMarkers()
        val p = Store.cur
        if (p.steps.isEmpty()) {
            setStatus("Add a step\nwith +")
            return
        }
        targetPkg = lastPkg ?: try {
            rootInActiveWindow?.packageName?.toString()?.takeIf { it != packageName }
        } catch (_: Exception) {
            null
        }
        engine = Engine(this, p).also { it.start() }
        playBtn?.text = "■"
    }

    private fun stopRun(msg: String) {
        engine?.interrupt()
        engine = null
        playBtn?.text = "▶"
        setStatus(msg)
    }

    fun onEngineDone(e: Engine) = main.post {
        if (engine === e) {
            engine = null
            playBtn?.text = "▶"
        }
    }

    fun setStatus(s: String) {
        main.post { statusTv?.text = s }
    }

    // ---------------------------------------------------------------- screen I/O (called by Engine)

    /** Performs a tap (same start/end) or swipe and waits for it to finish. */
    fun gesture(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat().coerceAtLeast(0f), y1.toFloat().coerceAtLeast(0f))
            if (x1 != x2 || y1 != y2) lineTo(x2.toFloat().coerceAtLeast(0f), y2.toFloat().coerceAtLeast(0f))
        }
        val dur = ms.coerceIn(1, 30000).toLong()
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, dur)).build()
        val latch = CountDownLatch(1)
        var done = false
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) {
                done = true
                latch.countDown()
            }

            override fun onCancelled(d: GestureDescription?) {
                latch.countDown()
            }
        }, main)
        if (!sent) return false
        latch.await(dur + 2000, TimeUnit.MILLISECONDS)
        return done
    }

    private fun screenshot(cb: (Bitmap?) -> Unit) {
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, exec, object : TakeScreenshotCallback {
                override fun onSuccess(r: ScreenshotResult) {
                    var out: Bitmap? = null
                    try {
                        val hb = r.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                        out = hw?.copy(Bitmap.Config.ARGB_8888, false) // hardware bitmaps can't be read directly
                        hw?.recycle()
                        hb.close()
                    } catch (_: Throwable) {
                    }
                    cb(out)
                }

                override fun onFailure(code: Int) = cb(null)
            })
        } catch (_: Throwable) {
            cb(null)
        }
    }

    fun screenshotBlocking(): Bitmap? {
        val latch = CountDownLatch(1)
        var out: Bitmap? = null
        screenshot {
            out = it
            latch.countDown()
        }
        latch.await(4, TimeUnit.SECONDS)
        return out
    }

    // ---------------------------------------------------------------- floating panel

    fun showPanel() {
        if (panel != null) {
            panel?.visibility = View.VISIBLE
            return
        }
        val row = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = round(0xE6202124.toInt(), dp(20))
            setPadding(dp(8), dp(2), dp(4), dp(2))
        }
        val st = TextView(ctx).apply {
            text = "TapLoop\n⠿ drag"
            textSize = 10f
            setTextColor(Color.WHITE)
            minWidth = dp(62)
            maxWidth = dp(120)
            maxLines = 2
        }
        statusTv = st
        row.addView(st)
        playBtn = panelBtn(row, "▶") { toggleRun() }
        panelBtn(row, "+") { addStep() }
        panelBtn(row, "≡") { if (dialog != null) closeDialog() else { stopIfRunning(); showList() } }
        panelBtn(row, "◎") { if (markers != null) hideMarkers() else showMarkers() }
        panelBtn(row, "×") { stopIfRunning(); closeDialog(); hideMarkers(); row.visibility = View.GONE }

        val lp = WindowManager.LayoutParams(
            WRAP_CONTENT, WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(120)
        }
        var sx = 0f
        var sy = 0f
        var ox = 0
        var oy = 0
        st.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = ox + (e.rawX - sx).toInt()
                    lp.y = oy + (e.rawY - sy).toInt()
                    wm.updateViewLayout(row, lp)
                }
            }
            true
        }
        wm.addView(row, lp)
        panel = row
        panelLp = lp
    }

    private fun panelBtn(row: LinearLayout, glyph: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = glyph
        textSize = 20f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setOnClickListener { onClick() }
        row.addView(this, LinearLayout.LayoutParams(dp(38), dp(40)))
    }

    private fun stopIfRunning() {
        if (engine != null) stopRun("Stopped")
    }

    // ---------------------------------------------------------------- picking a screen point

    /** Lets the user touch a point; reports its position and the colour currently shown there. */
    private fun pick(prompt: String, cb: (x: Int, y: Int, color: Int) -> Unit) {
        closeDialog()
        val hadMarkers = markers != null
        hideMarkers()
        panel?.visibility = View.GONE
        val v = TextView(ctx).apply {
            text = prompt
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
            setBackgroundColor(0x44000000)
        }
        v.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                val x = e.rawX.toInt()
                val y = e.rawY.toInt()
                remove(v)
                picker = null
                // Let our overlay disappear from the screen before reading the colour underneath.
                main.postDelayed({
                    screenshot { bmp ->
                        val c = bmp?.let { Engine.avg(it, x, y) } ?: 0
                        bmp?.recycle()
                        main.post {
                            panel?.visibility = View.VISIBLE
                            if (hadMarkers) showMarkers()
                            cb(x, y, c)
                        }
                    }
                }, 400)
            }
            true
        }
        wm.addView(v, fullScreenLp(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE))
        picker = v
    }

    private fun addStep() {
        stopIfRunning()
        pick("Touch the spot to tap\n\n(make sure the button looks the way it does\nwhen it's READY to be pressed)") { x, y, c ->
            val p = Store.cur
            val s = Step().apply {
                name = "Step ${p.steps.size + 1}"
                this.x = x; this.y = y; x2 = x; y2 = y
                cx = x; cy = y; color = c
            }
            p.steps.add(s)
            Store.save(this)
            showEditor(p.steps.size - 1)
        }
    }

    // ---------------------------------------------------------------- dialogs

    private fun showDialog(content: View) {
        closeDialog()
        val root = FrameLayout(ctx).apply {
            setBackgroundColor(0x99000000.toInt())
            fitsSystemWindows = true
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val scroll = ScrollView(ctx).apply {
            background = round(0xFF26272B.toInt(), dp(14))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addView(content)
        }
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        val lp = WindowManager.LayoutParams(
            MATCH_PARENT, MATCH_PARENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            0, PixelFormat.TRANSLUCENT
        )
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        wm.addView(root, lp)
        dialog = root
        // Keep the panel above the dialog so ≡ can always close it.
        panel?.let { p -> panelLp?.let { wm.removeView(p); wm.addView(p, it) } }
    }

    private fun closeDialog() {
        remove(dialog)
        dialog = null
    }

    /** Profile settings + list of steps. */
    private fun showList() {
        val p = Store.cur
        val col = column()
        col.addView(title("Profile: ${p.name}"))
        if (Store.profiles.size > 1) col.addView(button("Switch profile  (${Store.active + 1}/${Store.profiles.size})") {
            Store.active = (Store.active + 1) % Store.profiles.size
            Store.save(this)
            markers?.invalidate()
            showList()
        })
        val loop = num(col, "Pause between cycles (ms)", p.loopDelayMs)
        val poll = num(col, "Screen check interval (ms)", p.pollMs)
        col.addView(cycle("When I leave the app", listOf("Keep running", "Stop"), if (p.stopOnExit) 1 else 0) {
            p.stopOnExit = it == 1
        })
        val commit = {
            p.loopDelayMs = loop.int(p.loopDelayMs)
            p.pollMs = poll.int(p.pollMs)
            Store.save(this)
        }
        col.addView(label(if (p.steps.isEmpty()) "No steps yet." else "Steps (run top to bottom, then repeat):"))
        p.steps.forEachIndexed { i, s ->
            col.addView(button("${i + 1}. ${s.name}  ·  ${describe(s)}") { commit(); showEditor(i) })
        }
        col.addView(button("+ Add step") { commit(); addStep() })
        col.addView(button("Close") { commit(); closeDialog() })
        showDialog(col)
    }

    private fun describe(s: Step): String {
        val act = when (s.type) {
            Step.TAP -> "tap" + if (s.repeat > 1) " ×${s.repeat}" else ""
            Step.SWIPE -> "swipe"
            else -> "wait"
        }
        val whenTxt = when {
            s.cond == Step.ALWAYS -> ""
            s.onFail == Step.WAIT_FOR -> ", waits for pixel"
            else -> ", if pixel ok"
        }
        return act + whenTxt + if (s.verify && s.type != Step.WAIT) ", verified" else ""
    }

    private fun showEditor(i: Int) {
        val p = Store.cur
        val s = p.steps.getOrNull(i) ?: return showList()
        val col = column()
        col.addView(title("Step ${i + 1} of ${p.steps.size}"))
        val name = field(col, "Name", s.name, InputType.TYPE_CLASS_TEXT)

        col.addView(section("ACTION"))
        col.addView(cycle("Do", listOf("Tap", "Swipe", "Nothing (just wait / check)"), s.type) { s.type = it })
        val hold = num(col, "Press / swipe length (ms)", s.holdMs)
        val rep = num(col, "Taps each time", s.repeat)
        val delay = num(col, "Then wait (ms)", s.delayMs)

        col.addView(section("ONLY WHEN  (reads one pixel of the screen)"))
        col.addView(cycle("Run", listOf("Always", "When check pixel has the saved colour", "When check pixel is a different colour"), s.cond) { s.cond = it })
        col.addView(cycle("Otherwise", listOf("Skip this step", "Wait here until it's true"), s.onFail) { s.onFail = it })
        val timeout = num(col, "Give up waiting after (s, 0 = never)", s.timeoutS)
        val tol = num(col, "Colour tolerance (0-255)", s.tol)

        col.addView(section("CHECK IT WORKED"))
        col.addView(cycle("After acting", listOf("Don't check", "Check pixel must change, else retry"), if (s.verify) 1 else 0) { s.verify = it == 1 })
        val retries = num(col, "Retries", s.retries)

        val commit = {
            s.name = name.text.toString().ifBlank { s.name }
            s.holdMs = hold.int(s.holdMs); s.repeat = rep.int(s.repeat); s.delayMs = delay.int(s.delayMs)
            s.timeoutS = timeout.int(s.timeoutS); s.tol = tol.int(s.tol).coerceIn(0, 255); s.retries = retries.int(s.retries)
            Store.save(this)
            markers?.invalidate()
        }

        col.addView(section("POSITIONS"))
        col.addView(button("Tap / swipe start: ${s.x}, ${s.y}  — re-pick") {
            commit()
            pick("Touch the spot to tap") { x, y, _ ->
                s.x = x; s.y = y
                if (s.type != Step.SWIPE) { s.x2 = x; s.y2 = y }
                Store.save(this); showEditor(i)
            }
        })
        col.addView(button("Swipe end: ${s.x2}, ${s.y2}  — pick") {
            commit()
            pick("Touch where the swipe should END") { x, y, _ ->
                s.x2 = x; s.y2 = y; s.type = Step.SWIPE
                Store.save(this); showEditor(i)
            }
        })
        col.addView(button("Check pixel: ${s.cx}, ${s.cy}  — re-pick & save colour") {
            commit()
            pick("Touch the pixel to watch\n\n(its CURRENT colour is saved,\nso the screen should show the state you want to detect)") { x, y, c ->
                s.cx = x; s.cy = y; s.color = c
                Store.save(this); showEditor(i)
            }
        }.apply {
            val sw = GradientDrawable().apply {
                setColor(s.color or 0xFF000000.toInt())
                setStroke(dp(1), Color.WHITE)
                setBounds(0, 0, dp(22), dp(22))
            }
            setCompoundDrawables(sw, null, null, null)
            compoundDrawablePadding = dp(8)
        })

        val row = LinearLayout(ctx)
        fun small(t: String, f: () -> Unit) =
            row.addView(button(t, f), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        small("↑") { commit(); if (i > 0) { p.steps.add(i - 1, p.steps.removeAt(i)); Store.save(this); showEditor(i - 1) } }
        small("↓") { commit(); if (i < p.steps.size - 1) { p.steps.add(i + 1, p.steps.removeAt(i)); Store.save(this); showEditor(i + 1) } }
        small("Copy") { commit(); p.steps.add(i + 1, Step.from(s.toJson()).apply { this.name = s.name + " copy" }); Store.save(this); showEditor(i + 1) }
        small("Delete") { p.steps.removeAt(i); Store.save(this); markers?.invalidate(); showList() }
        col.addView(row)
        col.addView(button("Done") { commit(); showList() })
        showDialog(col)
    }

    // ---------------------------------------------------------------- markers

    private fun showMarkers() {
        hideMarkers()
        val v = object : View(ctx) {
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x993D8BFF.toInt() }
            val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat() }
            val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = dp(14).toFloat(); textAlign = Paint.Align.CENTER; isFakeBoldText = true }
            val chk = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFC107.toInt(); style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat() }
            val loc = IntArray(2)

            override fun onDraw(c: Canvas) {
                getLocationOnScreen(loc)
                c.translate(-loc[0].toFloat(), -loc[1].toFloat())
                val r = dp(16).toFloat()
                Store.cur.steps.forEachIndexed { i, s ->
                    if (s.cond != Step.ALWAYS || s.verify) {
                        val q = dp(7).toFloat()
                        c.drawRect(s.cx - q, s.cy - q, s.cx + q, s.cy + q, chk)
                    }
                    if (s.type == Step.WAIT) return@forEachIndexed
                    if (s.type == Step.SWIPE) c.drawLine(s.x.toFloat(), s.y.toFloat(), s.x2.toFloat(), s.y2.toFloat(), ring)
                    c.drawCircle(s.x.toFloat(), s.y.toFloat(), r, fill)
                    c.drawCircle(s.x.toFloat(), s.y.toFloat(), r, ring)
                    c.drawText("${i + 1}", s.x.toFloat(), s.y + dp(5).toFloat(), txt)
                }
            }
        }
        wm.addView(v, fullScreenLp(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE))
        markers = v
    }

    private fun hideMarkers() {
        remove(markers)
        markers = null
    }

    // ---------------------------------------------------------------- small view helpers

    private fun fullScreenLp(flags: Int) = WindowManager.LayoutParams(
        MATCH_PARENT, MATCH_PARENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        flags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    private fun remove(v: View?) {
        try {
            if (v != null && v.isAttachedToWindow) wm.removeView(v)
        } catch (_: Exception) {
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun round(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private fun column() = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    private fun title(t: String) = TextView(ctx).apply {
        text = t
        textSize = 18f
        setTextColor(Color.WHITE)
        setPadding(0, 0, 0, dp(6))
    }

    private fun section(t: String) = TextView(ctx).apply {
        text = t
        textSize = 11f
        setTextColor(0xFF8AB4F8.toInt())
        setPadding(0, dp(12), 0, dp(2))
    }

    private fun label(t: String) = TextView(ctx).apply {
        text = t
        textSize = 13f
        setTextColor(0xFFDDDDDD.toInt())
        setPadding(0, dp(8), 0, dp(4))
    }

    private fun button(t: String, onClick: () -> Unit) = Button(ctx).apply {
        text = t
        isAllCaps = false
        textSize = 13f
        setOnClickListener { onClick() }
    }

    /** A button that steps through fixed choices - avoids popup spinners inside an overlay. */
    private fun cycle(name: String, options: List<String>, start: Int, onChange: (Int) -> Unit): Button {
        var idx = start.coerceIn(0, options.size - 1)
        val b = Button(ctx)
        b.isAllCaps = false
        b.textSize = 13f
        b.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        b.text = "$name: ${options[idx]}  ⟳"
        b.setOnClickListener {
            idx = (idx + 1) % options.size
            b.text = "$name: ${options[idx]}  ⟳"
            onChange(idx)
        }
        return b
    }

    private fun field(col: LinearLayout, name: String, value: String, type: Int): EditText {
        val row = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(TextView(ctx).apply {
            text = name
            textSize = 13f
            setTextColor(0xFFDDDDDD.toInt())
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val e = EditText(ctx).apply {
            setText(value)
            inputType = type
            textSize = 14f
            setSelectAllOnFocus(true)
            minWidth = dp(90)
            gravity = Gravity.END
        }
        row.addView(e)
        col.addView(row)
        return e
    }

    private fun num(col: LinearLayout, name: String, value: Int) =
        field(col, name, value.toString(), InputType.TYPE_CLASS_NUMBER)

    private fun EditText.int(fallback: Int) = text.toString().trim().toIntOrNull() ?: fallback
}
