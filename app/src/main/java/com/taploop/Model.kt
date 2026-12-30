package com.taploop

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One remembered action. */
class Step {
    var name = "Step"
    var type = TAP
    var x = 0
    var y = 0
    var x2 = 0
    var y2 = 0
    var holdMs = 50          // press length (tap) or swipe duration
    var repeat = 1           // taps per run of this step
    var delayMs = 800        // wait after the action
    var cond = ALWAYS        // when to run
    var cx = 0               // check pixel
    var cy = 0
    var color = 0            // colour remembered at the check pixel
    var tol = 30             // per-channel tolerance
    var onFail = SKIP        // condition not met: skip, or wait for it
    var timeoutS = 0         // max wait, 0 = forever
    var verify = false       // after acting, check pixel must have changed
    var retries = 2

    fun toJson() = JSONObject().apply {
        put("name", name); put("type", type); put("x", x); put("y", y); put("x2", x2); put("y2", y2)
        put("holdMs", holdMs); put("repeat", repeat); put("delayMs", delayMs); put("cond", cond)
        put("cx", cx); put("cy", cy); put("color", color); put("tol", tol); put("onFail", onFail)
        put("timeoutS", timeoutS); put("verify", verify); put("retries", retries)
    }

    companion object {
        const val TAP = 0
        const val SWIPE = 1
        const val WAIT = 2
        const val ALWAYS = 0
        const val MATCH = 1
        const val DIFFER = 2
        const val SKIP = 0
        const val WAIT_FOR = 1

        fun from(o: JSONObject) = Step().apply {
            name = o.optString("name", name); type = o.optInt("type"); x = o.optInt("x"); y = o.optInt("y")
            x2 = o.optInt("x2"); y2 = o.optInt("y2"); holdMs = o.optInt("holdMs", 50)
            repeat = o.optInt("repeat", 1); delayMs = o.optInt("delayMs", 800); cond = o.optInt("cond")
            cx = o.optInt("cx"); cy = o.optInt("cy"); color = o.optInt("color"); tol = o.optInt("tol", 30)
            onFail = o.optInt("onFail"); timeoutS = o.optInt("timeoutS"); verify = o.optBoolean("verify")
            retries = o.optInt("retries", 2)
        }
    }
}

class Profile {
    var name = "Default"
    var loopDelayMs = 1000   // pause between full cycles
    var pollMs = 1000        // how often a "wait until" check looks at the screen
    var stopOnExit = true    // stop when the app we started in is left
    val steps = ArrayList<Step>()

    fun toJson() = JSONObject().apply {
        put("name", name); put("loopDelayMs", loopDelayMs); put("pollMs", pollMs); put("stopOnExit", stopOnExit)
        put("steps", JSONArray().also { a -> steps.forEach { a.put(it.toJson()) } })
    }

    companion object {
        fun from(o: JSONObject) = Profile().apply {
            name = o.optString("name", name); loopDelayMs = o.optInt("loopDelayMs", 1000)
            pollMs = o.optInt("pollMs", 1000); stopOnExit = o.optBoolean("stopOnExit", true)
            val a = o.optJSONArray("steps") ?: JSONArray()
            for (i in 0 until a.length()) steps.add(Step.from(a.getJSONObject(i)))
        }
    }
}

/** All profiles, persisted as one JSON blob. Shared by the activity and the service. */
object Store {
    val profiles = ArrayList<Profile>()
    var active = 0
    private var loaded = false

    val cur: Profile
        get() {
            if (profiles.isEmpty()) profiles.add(Profile())
            active = active.coerceIn(0, profiles.size - 1)
            return profiles[active]
        }

    fun load(c: Context) {
        if (loaded) return
        loaded = true
        try {
            val s = c.getSharedPreferences("data", 0).getString("data", null) ?: return
            val o = JSONObject(s)
            val a = o.getJSONArray("profiles")
            for (i in 0 until a.length()) profiles.add(Profile.from(a.getJSONObject(i)))
            active = o.optInt("active")
        } catch (_: Exception) {
        }
    }

    fun save(c: Context) {
        val o = JSONObject()
        o.put("active", active)
        o.put("profiles", JSONArray().also { a -> profiles.forEach { a.put(it.toJson()) } })
        c.getSharedPreferences("data", 0).edit().putString("data", o.toString()).apply()
    }
}
