package com.autohajri.tracker

import android.content.Context
import android.content.Intent
import java.util.Calendar

/**
 * V12.0 Hybrid Gate-Punch Trigger:
 * Decides when to wake the screen with the unminimizable TAP IN / TAP OUT popup.
 * - Never triggers on Master-only devices.
 * - TAP IN: triggered when worker approaches company (<= 220m) during shift entry window
 *   (07:15-11:00 Day or 19:15-23:00 Night) and has not yet punched IN for that shift.
 * - TAP OUT: triggered at shift-end window (07:20-08:30 AM or 07:20-08:30 PM) when worker
 *   has an active punched-in shift (WORKING / WORKING_DOUBLE) awaiting final P / PP lock.
 */
object GatePunchTrigger {

    const val MODE_IN = "IN"
    const val MODE_OUT = "OUT"

    private const val PREFS_NAME = "auto_hajri_v12_gate_trigger"
    private const val KEY_LAST_PROMPT_MS = "last_prompt_ms"
    private const val KEY_LAST_PROMPT_KEY = "last_prompt_key"
    private const val MIN_REPROMPT_COOLDOWN_MS = 12L * 60_000L

    fun isInEntryWindow(shift: String, cal: Calendar = Calendar.getInstance()): Boolean {
        val mins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return if (shift == "DAY") {
            mins in (7 * 60 + 15)..(11 * 60 + 30)
        } else {
            mins >= (19 * 60 + 15) || mins <= (2 * 60)
        }
    }

    fun isInExitWindow(shift: String, cal: Calendar = Calendar.getInstance()): Boolean {
        val mins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return if (shift == "DAY") {
            mins in (19 * 60 + 20)..(20 * 60 + 45)
        } else {
            mins in (7 * 60 + 20)..(8 * 60 + 45)
        }
    }

    /**
     * Returns MODE_IN, MODE_OUT, or null if no punch is currently needed.
     */
    fun resolveNeededPunchMode(
        context: Context,
        store: AttendanceStore = AttendanceStore(context),
        cal: Calendar = Calendar.getInstance()
    ): Triple<String?, String, String> {
        val (shift, dutyDate) = FullShiftLedgerEngine.resolveShiftWithFinalWindowPriority(context, store, cal)
        val rec = store.getRecord(dutyDate)
        val isWorking = rec?.status == "WORKING" || rec?.status == "WORKING_DOUBLE"
        val alreadyLocked = !isWorking && (
            (shift == "DAY" && rec?.dayMarked == true) ||
            (shift == "NIGHT" && rec?.nightMarked == true)
        )
        if (alreadyLocked) return Triple(null, shift, dutyDate)

        if (isWorking) {
            return if (isInExitWindow(shift, cal) || FullShiftLedgerEngine.isInFinal40MinuteCommitWindow(shift, cal)) {
                Triple(MODE_OUT, shift, dutyDate)
            } else {
                Triple(null, shift, dutyDate)
            }
        }

        // Not punched in yet
        return if (isInEntryWindow(shift, cal)) {
            Triple(MODE_IN, shift, dutyDate)
        } else {
            Triple(null, shift, dutyDate)
        }
    }

    fun triggerIfNeededOnApproach(context: Context, distanceMeters: Float) {
        if (BuildConfig.IS_MASTER_APP) return
        val app = context.applicationContext
        val store = AttendanceStore(app)
        val cfg = store.getConfig()
        if (!cfg.isSet) return
        val limit = maxOf(220f, cfg.radiusMeters + 30f)
        if (distanceMeters > limit) return

        val (mode, shift, dutyDate) = resolveNeededPunchMode(app, store)
        if (mode != null) {
            launchUnminimizablePopup(app, mode, shift, dutyDate, force = false)
        }
    }

    fun triggerIfNeededOnShiftBoundary(context: Context) {
        if (BuildConfig.IS_MASTER_APP) return
        val app = context.applicationContext
        val store = AttendanceStore(app)
        if (!store.getConfig().isSet) return
        val (mode, shift, dutyDate) = resolveNeededPunchMode(app, store)
        if (mode == MODE_OUT) {
            // Always fire full-screen TAP OUT wake prompt at 07:20 / 07:45 if shift is active
            launchUnminimizablePopup(app, MODE_OUT, shift, dutyDate, force = true)
        }
    }

    fun launchUnminimizablePopup(
        context: Context,
        mode: String,
        shift: String,
        dutyDate: String,
        force: Boolean = false
    ) {
        val app = context.applicationContext
        val promptKey = "${dutyDate}_${shift}_$mode"
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force) {
            val lastKey = prefs.getString(KEY_LAST_PROMPT_KEY, "") ?: ""
            val lastMs = prefs.getLong(KEY_LAST_PROMPT_MS, 0L)
            if (lastKey == promptKey && (now - lastMs) < MIN_REPROMPT_COOLDOWN_MS) {
                return
            }
        }
        prefs.edit()
            .putString(KEY_LAST_PROMPT_KEY, promptKey)
            .putLong(KEY_LAST_PROMPT_MS, now)
            .apply()

        NotificationHelper.showGatePunchFullScreenPrompt(app, mode, shift, dutyDate)
        runCatching {
            val intent = Intent(app, GatePunchActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(GatePunchActivity.EXTRA_MODE, mode)
                putExtra(GatePunchActivity.EXTRA_SHIFT, shift)
                putExtra(GatePunchActivity.EXTRA_DUTY_DATE, dutyDate)
            }
            app.startActivity(intent)
        }
    }

    fun clearPromptCooldown(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().apply()
    }
}
