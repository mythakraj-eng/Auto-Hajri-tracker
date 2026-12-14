package com.autohajri.tracker

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * V11.16 Master-Only Hourly Duty Reminder Settings Card & Full-Control Material-3 Sheets.
 * Lives exclusively inside the Master APK ("More" tab) and gives complete control over
 * every reminder setting: Shift Window, Interval, Minute Offset, Factory Geofence Gate,
 * Week-Off Skip, Default & Per-Hour Reminder Content, Full-Screen Over-Apps Overlay,
 * Voice/Chime/Vibration, Language/Speech Rate, Snooze/Auto-Dismiss, and Custom Voice Commands.
 */
object MasterHourlyReminderUi {

    private fun dp(activity: Activity, v: Int): Int =
        (v * activity.resources.displayMetrics.density).toInt()

    private fun pill(
        activity: Activity,
        fillHex: String,
        radiusDp: Int,
        strokeHex: String? = null,
        strokeDp: Int = 1
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(activity, radiusDp).toFloat()
            if (strokeHex != null) setStroke(dp(activity, strokeDp), Color.parseColor(strokeHex))
        }
    }

    fun buildSettingsCard(
        activity: Activity,
        store: AttendanceStore,
        onRefresh: () -> Unit
    ): View {
        val cfg = MasterHourlyReminderStore.load(activity)
        val canOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(activity)
        val hasMic = ContextCompat.checkSelfPermission(
            activity,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val muted = MasterHourlyReminderStore.isMutedNow(cfg)

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 16), dp(activity, 16), dp(activity, 16), dp(activity, 16))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#0F172A"), Color.parseColor("#1E293B"))
            ).apply {
                cornerRadius = dp(activity, 18).toFloat()
                setStroke(dp(activity, 1), Color.parseColor(if (cfg.enabled) "#CA8A04" else "#334155"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(activity, 12)) }
        }

        // Top Row: Title + Master ON/OFF Toggle Pill
        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(TextView(activity).apply {
            text = "⏰ Hourly Duty Reminder"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        topRow.addView(TextView(activity).apply {
            text = if (cfg.enabled) "ON" else "OFF"
            setTextColor(if (cfg.enabled) Color.parseColor("#0F172A") else Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 16), dp(activity, 7), dp(activity, 16), dp(activity, 7))
            background = pill(activity, if (cfg.enabled) "#EAB308" else "#334155", 16)
            setOnClickListener {
                val updated = MasterHourlyReminderStore.update(activity) { it.copy(enabled = !it.enabled) }
                MasterHourlyReminderScheduler.syncSchedule(activity)
                val msg = if (updated.enabled) {
                    val nextStr = MasterHourlyReminderStore.formatTimeShort(
                        MasterHourlyReminderStore.nextTriggerEpochMs(updated)
                    )
                    "Hourly Reminder ON · Next at $nextStr"
                } else {
                    "Hourly Reminder OFF"
                }
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                onRefresh()
            }
        })
        card.addView(topRow)

        // Shift & Next Pulse Status Pill
        val shiftText = MasterHourlyReminderStore.shiftBannerLabel(cfg)
        val nextLine = if (muted) {
            "Muted until ${MasterHourlyReminderStore.formatTimeShort(cfg.mutedUntilEpochMs)} (Tap to Unmute)"
        } else if (cfg.enabled) {
            val nextStr = MasterHourlyReminderStore.formatTimeShort(MasterHourlyReminderStore.nextTriggerEpochMs(cfg))
            "$shiftText · Every ${cfg.intervalMinutes}m · Next $nextStr"
        } else {
            "$shiftText · Every ${cfg.intervalMinutes}m"
        }
        card.addView(TextView(activity).apply {
            text = nextLine
            setTextColor(if (muted) Color.parseColor("#FCA5A5") else Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6))
            background = pill(activity, "#1C1A12", 12, if (muted) "#EF4444" else "#A16207", 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(activity, 10), 0, dp(activity, 10)) }
            if (muted) {
                setOnClickListener {
                    MasterHourlyReminderStore.clearMute(activity)
                    Toast.makeText(activity, "Shift mute cleared", Toast.LENGTH_SHORT).show()
                    onRefresh()
                }
            }
        })

        // Quick Toggle 1: Only inside Factory (150m)
        card.addView(buildQuickToggleRow(
            activity,
            "Only when inside Factory (${store.getConfig().radiusMeters.toInt()}m)",
            cfg.onlyInsideFactory
        ) {
            MasterHourlyReminderStore.update(activity) { it.copy(onlyInsideFactory = !it.onlyInsideFactory) }
            onRefresh()
        })

        // Quick Toggle 2: Full-Screen Over Any App
        card.addView(buildQuickToggleRow(
            activity,
            "Full-Screen Over Any App" + if (!canOverlay) " (Tap Permission ↓)" else "",
            cfg.fullScreenOverApps
        ) {
            val next = !cfg.fullScreenOverApps
            MasterHourlyReminderStore.update(activity) {
                it.copy(
                    fullScreenOverApps = next,
                    alertStyle = if (next) MasterHourlyReminderStore.STYLE_FULL_SCREEN else MasterHourlyReminderStore.STYLE_VOICE_CHIME
                )
            }
            if (next && !canOverlay) {
                openOverlayPermissionSettings(activity)
            }
            onRefresh()
        })

        // Permission Action Chips if needed
        if ((cfg.fullScreenOverApps && !canOverlay) || (cfg.voiceCommandsEnabled && !hasMic)) {
            val permRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(activity, 4), 0, dp(activity, 8)) }
            }
            if (cfg.fullScreenOverApps && !canOverlay) {
                permRow.addView(TextView(activity).apply {
                    text = "🔓 Allow Over Apps"
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#FEF08A"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(activity, 10), dp(activity, 7), dp(activity, 10), dp(activity, 7))
                    background = pill(activity, "#422006", 10, "#EAB308", 1)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        setMargins(0, 0, dp(activity, 6), 0)
                    }
                    setOnClickListener { openOverlayPermissionSettings(activity) }
                })
            }
            if (cfg.voiceCommandsEnabled && !hasMic) {
                permRow.addView(TextView(activity).apply {
                    text = "🎤 Allow Mic (Voice Cmd)"
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#A7F3D0"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(activity, 10), dp(activity, 7), dp(activity, 10), dp(activity, 7))
                    background = pill(activity, "#064E3B", 10, "#10B981", 1)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        ActivityCompat.requestPermissions(
                            activity,
                            arrayOf(Manifest.permission.RECORD_AUDIO),
                            9417
                        )
                    }
                })
            }
            card.addView(permRow)
        }

        // Default Reminder Message Quick Summary + Tap to Edit
        val perHourCount = cfg.perHourMessages.size
        val msgBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            background = pill(activity, "#0B1120", 12, "#334155", 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(activity, 4), 0, dp(activity, 10)) }
            setOnClickListener { showAllControlsSheet(activity, store, onRefresh) }
        }
        msgBox.addView(TextView(activity).apply {
            text = "Reminder Content" + if (perHourCount > 0) "  ·  +$perHourCount custom hour(s)" else ""
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
        })
        msgBox.addView(TextView(activity).apply {
            text = cfg.defaultMessage
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setPadding(0, dp(activity, 3), 0, 0)
        })
        card.addView(msgBox)

        // Alert Style Chips
        val styleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(activity, 12)) }
        }
        listOf(
            Triple(MasterHourlyReminderStore.STYLE_CHIME_ONLY, "Chime", false),
            Triple(MasterHourlyReminderStore.STYLE_VOICE_CHIME, "Voice + Chime", false),
            Triple(MasterHourlyReminderStore.STYLE_FULL_SCREEN, "Full-Screen", true)
        ).forEachIndexed { idx, (code, label, fs) ->
            val active = cfg.alertStyle == code
            styleRow.addView(TextView(activity).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(if (active) Color.parseColor("#0F172A") else Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(activity, 8), dp(activity, 8), dp(activity, 8), dp(activity, 8))
                background = pill(activity, if (active) "#EAB308" else "#0F172A", 14, if (active) "#EAB308" else "#475569", 1)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < 2) setMargins(0, 0, dp(activity, 6), 0)
                }
                setOnClickListener {
                    MasterHourlyReminderStore.update(activity) {
                        it.copy(
                            alertStyle = code,
                            fullScreenOverApps = fs,
                            speakAloud = code != MasterHourlyReminderStore.STYLE_CHIME_ONLY,
                            playChime = true
                        )
                    }
                    onRefresh()
                }
            })
        }
        card.addView(styleRow)

        // Action Row: Test Reminder Now + All Controls
        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actionRow.addView(TextView(activity).apply {
            text = "🔔 Test Reminder"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12))
            background = pill(activity, "#EAB308", 16)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f).apply {
                setMargins(0, 0, dp(activity, 8), 0)
            }
            setOnClickListener {
                MasterHourlyReminderScheduler.handleTrigger(activity, isTest = true)
            }
        })
        actionRow.addView(TextView(activity).apply {
            text = "⚙️ All Controls"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12))
            background = pill(activity, "#1E293B", 16, "#CA8A04", 1)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showAllControlsSheet(activity, store, onRefresh) }
        })
        card.addView(actionRow)

        return card
    }

    private fun buildQuickToggleRow(
        activity: Activity,
        label: String,
        isOn: Boolean,
        onToggle: () -> Unit
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 5), 0, dp(activity, 5))
            setOnClickListener { onToggle() }
        }
        row.addView(TextView(activity).apply {
            text = label
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(activity).apply {
            text = if (isOn) "ON" else "OFF"
            setTextColor(if (isOn) Color.parseColor("#0F172A") else Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 12), dp(activity, 4), dp(activity, 12), dp(activity, 4))
            background = pill(activity, if (isOn) "#EAB308" else "#334155", 12)
        })
        return row
    }

    private fun openOverlayPermissionSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Toast.makeText(
                activity,
                "Allow 'Display over other apps' for Auto Hajri Master",
                Toast.LENGTH_LONG
            ).show()
            runCatching {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${activity.packageName}")
                    )
                )
            }
        }
    }

    private fun <T> addChipStrip(
        activity: Activity,
        col: LinearLayout,
        items: List<Pair<T, String>>,
        selected: () -> T,
        onSelect: (T) -> Unit
    ) {
        val hs = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false }
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val views = mutableListOf<Pair<T, TextView>>()
        fun paint() {
            val cur = selected()
            views.forEach { (v, tv) ->
                val on = v == cur
                tv.setTextColor(if (on) Color.parseColor("#0F172A") else Color.parseColor("#CBD5E1"))
                tv.background = pill(activity, if (on) "#EAB308" else "#1E293B", 14, if (on) "#EAB308" else "#475569", 1)
            }
        }
        items.forEach { (value, label) ->
            val tv = TextView(activity).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(activity, 12), dp(activity, 7), dp(activity, 12), dp(activity, 7))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, dp(activity, 6), dp(activity, 6)) }
                setOnClickListener {
                    onSelect(value)
                    paint()
                }
            }
            views.add(value to tv)
            row.addView(tv)
        }
        paint()
        hs.addView(row)
        col.addView(hs)
    }

    /**
     * Full-Control Material-3 Bottom Sheet exposing EVERY reminder setting.
     */
    fun showAllControlsSheet(
        activity: Activity,
        store: AttendanceStore,
        onRefresh: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        var working = MasterHourlyReminderStore.load(activity)
        var dlgRef: AlertDialog? = null

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 12), dp(activity, 18), dp(activity, 18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadii = floatArrayOf(
                    dp(activity, 24).toFloat(), dp(activity, 24).toFloat(),
                    dp(activity, 24).toFloat(), dp(activity, 24).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }

        // Handle bar
        root.addView(View(activity).apply {
            background = pill(activity, "#475569", 4)
            layoutParams = LinearLayout.LayoutParams(dp(activity, 42), dp(activity, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(activity, 12))
            }
        })

        root.addView(TextView(activity).apply {
            text = "⚙️ Full Hourly Reminder Controls"
            setTextColor(Color.parseColor("#FACC15"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f)
            setTypeface(null, Typeface.BOLD)
        })
        root.addView(TextView(activity).apply {
            text = "Customize shift window, cadence, per-hour content, voice, audio & hands-free commands"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setPadding(0, dp(activity, 3), 0, dp(activity, 10))
        })

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.65f).toInt()
            )
        }
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(col)
        root.addView(scroll)

        fun sectionHeader(title: String) {
            col.addView(TextView(activity).apply {
                text = title
                setTextColor(Color.parseColor("#FDE047"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(activity, 12), 0, dp(activity, 6))
            })
        }

        fun makeEdit(label: String, initial: String, hintTxt: String, numeric: Boolean = false): EditText {
            col.addView(TextView(activity).apply {
                text = label
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setPadding(dp(activity, 2), dp(activity, 4), 0, dp(activity, 4))
            })
            return EditText(activity).apply {
                setText(initial)
                hint = hintTxt
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
                background = pill(activity, "#1E293B", 12, "#475569", 1)
                if (numeric) inputType = InputType.TYPE_CLASS_NUMBER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(activity, 6)) }
            }.also { col.addView(it) }
        }



        fun toggleRow(label: String, getter: () -> Boolean, setter: (Boolean) -> Unit) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(activity, 10), dp(activity, 9), dp(activity, 10), dp(activity, 9))
                background = pill(activity, "#1E293B", 12, "#334155", 1)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(activity, 6)) }
            }
            row.addView(TextView(activity).apply {
                text = label
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val pillTv = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(activity, 12), dp(activity, 5), dp(activity, 12), dp(activity, 5))
            }
            fun paint() {
                val on = getter()
                pillTv.text = if (on) "ON" else "OFF"
                pillTv.setTextColor(if (on) Color.parseColor("#0F172A") else Color.parseColor("#94A3B8"))
                pillTv.background = pill(activity, if (on) "#EAB308" else "#334155", 12)
            }
            paint()
            row.addView(pillTv)
            row.setOnClickListener {
                setter(!getter())
                paint()
            }
            col.addView(row)
        }

        // 1. SHIFT & SCHEDULE TIMING
        sectionHeader("1. SHIFT WINDOW & CADENCE")
        addChipStrip(
            activity,
            col,
            listOf(
                MasterHourlyReminderStore.SHIFT_AUTO to "Auto Shift",
                MasterHourlyReminderStore.SHIFT_DAY_ONLY to "Day (08-20)",
                MasterHourlyReminderStore.SHIFT_NIGHT_ONLY to "Night (20-08)",
                MasterHourlyReminderStore.SHIFT_CUSTOM to "Custom Hours",
                MasterHourlyReminderStore.SHIFT_ALL_DAY to "24×7"
            ),
            selected = { working.shiftMode },
            onSelect = { working = working.copy(shiftMode = it) }
        )

        val customHoursRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val etStartH = EditText(activity).apply {
            setText(working.customStartHour.toString())
            hint = "Start (0-23)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
            background = pill(activity, "#1E293B", 10, "#475569", 1)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, dp(activity, 6), dp(activity, 6))
            }
        }
        val etEndH = EditText(activity).apply {
            setText(working.customEndHour.toString())
            hint = "End (0-23)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
            background = pill(activity, "#1E293B", 10, "#475569", 1)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(0, 0, 0, dp(activity, 6))
            }
        }
        col.addView(TextView(activity).apply {
            text = "Custom Hours (24h format: Start / End — used when Custom Hours selected)"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            setPadding(0, dp(activity, 2), 0, dp(activity, 4))
        })
        customHoursRow.addView(etStartH)
        customHoursRow.addView(etEndH)
        col.addView(customHoursRow)

        col.addView(TextView(activity).apply {
            text = "Repeat Interval"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setPadding(0, dp(activity, 2), 0, dp(activity, 4))
        })
        addChipStrip(
            activity,
            col,
            listOf(30 to "30 min", 45 to "45 min", 60 to "1 Hour", 90 to "90 min", 120 to "2 Hours"),
            selected = { working.intervalMinutes },
            onSelect = { working = working.copy(intervalMinutes = it) }
        )

        col.addView(TextView(activity).apply {
            text = "Trigger Minute Offset"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setPadding(0, dp(activity, 2), 0, dp(activity, 4))
        })
        addChipStrip(
            activity,
            col,
            listOf(0 to ":00", 5 to ":05", 15 to ":15", 30 to ":30", 45 to ":45"),
            selected = { working.minuteOffset },
            onSelect = { working = working.copy(minuteOffset = it) }
        )

        toggleRow("Only when inside Factory Geofence", { working.onlyInsideFactory }) {
            working = working.copy(onlyInsideFactory = it)
        }
        toggleRow("Skip Weekly Off Day", { working.skipWeekOff }) {
            working = working.copy(skipWeekOff = it)
        }

        // 2. CUSTOM REMINDER CONTENT & PER-HOUR MESSAGES
        sectionHeader("2. CUSTOM REMINDER CONTENT")
        val etDefaultMsg = makeEdit(
            "Default Hourly Reminder Message (Text + Spoken Voice)",
            working.defaultMessage,
            "e.g. Hourly floor & machine round"
        )
        val btnPerHour = TextView(activity).apply {
            text = "🕒 Edit Per-Hour Custom Messages (${working.perHourMessages.size} configured) ›"
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 12), dp(activity, 11), dp(activity, 12), dp(activity, 11))
            background = pill(activity, "#1C1A12", 12, "#CA8A04", 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(activity, 2), 0, dp(activity, 6)) }
        }
        btnPerHour.setOnClickListener {
            showPerHourMessagesSheet(activity, working) { updatedMap ->
                working = working.copy(perHourMessages = updatedMap)
                btnPerHour.text = "🕒 Edit Per-Hour Custom Messages (${updatedMap.size} configured) ›"
            }
        }
        col.addView(btnPerHour)

        // 3. DISPLAY, AUDIO & TTS CONTROLS
        sectionHeader("3. FULL-SCREEN, VOICE & AUDIO")
        toggleRow("Full-Screen Alarm Over Any App", { working.fullScreenOverApps }) {
            working = working.copy(
                fullScreenOverApps = it,
                alertStyle = if (it) MasterHourlyReminderStore.STYLE_FULL_SCREEN else MasterHourlyReminderStore.STYLE_VOICE_CHIME
            )
        }
        toggleRow("Speak Reminder Aloud (On-Device TTS)", { working.speakAloud }) {
            working = working.copy(speakAloud = it)
        }
        toggleRow("Play Notification Chime", { working.playChime }) {
            working = working.copy(playChime = it)
        }
        toggleRow("Vibration Alert", { working.vibrate }) {
            working = working.copy(vibrate = it)
        }

        col.addView(TextView(activity).apply {
            text = "Voice Language & Speech Speed"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setPadding(0, dp(activity, 4), 0, dp(activity, 4))
        })
        addChipStrip(
            activity,
            col,
            listOf(
                MasterHourlyReminderStore.LANG_HI_IN to "Hindi / Hinglish",
                MasterHourlyReminderStore.LANG_EN_IN to "English (India)"
            ),
            selected = { working.ttsLanguage },
            onSelect = { working = working.copy(ttsLanguage = it) }
        )
        addChipStrip(
            activity,
            col,
            listOf(0.8f to "Slow 0.8×", 1.0f to "Normal 1.0×", 1.2f to "Fast 1.2×"),
            selected = { working.ttsSpeechRate },
            onSelect = { working = working.copy(ttsSpeechRate = it) }
        )

        col.addView(TextView(activity).apply {
            text = "Snooze Duration"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setPadding(0, dp(activity, 4), 0, dp(activity, 4))
        })
        addChipStrip(
            activity,
            col,
            listOf(5 to "5 min", 10 to "10 min", 15 to "15 min", 20 to "20 min"),
            selected = { working.snoozeMinutes },
            onSelect = { working = working.copy(snoozeMinutes = it) }
        )

        col.addView(TextView(activity).apply {
            text = "Auto-Dismiss Full-Screen After"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setPadding(0, dp(activity, 4), 0, dp(activity, 4))
        })
        addChipStrip(
            activity,
            col,
            listOf(30 to "30 sec", 60 to "60 sec", 120 to "2 min", 0 to "Never"),
            selected = { working.autoDismissSeconds },
            onSelect = { working = working.copy(autoDismissSeconds = it) }
        )

        // 4. HANDS-FREE CUSTOM VOICE COMMANDS
        sectionHeader("4. CUSTOM VOICE COMMANDS (HANDS-FREE)")
        toggleRow("Enable Hands-Free Voice Commands", { working.voiceCommandsEnabled }) {
            working = working.copy(voiceCommandsEnabled = it)
        }
        val etDismissCmd = makeEdit(
            "Dismiss Voice Words (comma-separated)",
            working.dismissKeywords,
            "dismiss,done,ho gaya,band karo"
        )
        val etSnoozeCmd = makeEdit(
            "Snooze Voice Words (comma-separated)",
            working.snoozeKeywords,
            "snooze,later,baad mein"
        )
        val etMuteCmd = makeEdit(
            "Mute-Shift Voice Words (comma-separated)",
            working.muteKeywords,
            "mute,quiet,aaj band karo"
        )

        // Bottom Save / Reset Buttons
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(activity, 12), 0, 0) }
        }
        btnRow.addView(TextView(activity).apply {
            text = "Reset"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FCA5A5"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 12), dp(activity, 13), dp(activity, 12), dp(activity, 13))
            background = pill(activity, "#1E293B", 14, "#7F1D1D", 1)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f).apply {
                setMargins(0, 0, dp(activity, 8), 0)
            }
            setOnClickListener {
                MasterHourlyReminderStore.resetToDefaults(activity)
                MasterHourlyReminderScheduler.syncSchedule(activity)
                dlgRef?.dismiss()
                Toast.makeText(activity, "Reminder settings reset to defaults", Toast.LENGTH_SHORT).show()
                onRefresh()
            }
        })
        btnRow.addView(TextView(activity).apply {
            text = "✓ Save All Settings"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 14), dp(activity, 13), dp(activity, 14), dp(activity, 13))
            background = pill(activity, "#EAB308", 14)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.5f)
            setOnClickListener {
                val finalCfg = working.copy(
                    customStartHour = etStartH.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: working.customStartHour,
                    customEndHour = etEndH.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: working.customEndHour,
                    defaultMessage = etDefaultMsg.text.toString().trim().ifBlank { "Hourly floor & machine round" },
                    dismissKeywords = etDismissCmd.text.toString().trim().ifBlank { "dismiss,done,ho gaya" },
                    snoozeKeywords = etSnoozeCmd.text.toString().trim().ifBlank { "snooze,later,baad mein" },
                    muteKeywords = etMuteCmd.text.toString().trim().ifBlank { "mute,quiet,aaj band karo" }
                )
                MasterHourlyReminderStore.save(activity, finalCfg)
                MasterHourlyReminderScheduler.syncSchedule(activity)
                dlgRef?.dismiss()
                Toast.makeText(activity, "All Hourly Reminder settings saved!", Toast.LENGTH_SHORT).show()
                onRefresh()
            }
        })
        root.addView(btnRow)

        val dlg = AlertDialog.Builder(activity)
            .setView(root)
            .setCancelable(true)
            .create()
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dlgRef = dlg
    }

    private fun showPerHourMessagesSheet(
        activity: Activity,
        cfg: MasterHourlyReminderStore.Config,
        onUpdated: (Map<Int, String>) -> Unit
    ) {
        val workingMap = cfg.perHourMessages.toMutableMap()
        var dlgRef: AlertDialog? = null

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 18), dp(activity, 14), dp(activity, 18), dp(activity, 18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadii = floatArrayOf(
                    dp(activity, 24).toFloat(), dp(activity, 24).toFloat(),
                    dp(activity, 24).toFloat(), dp(activity, 24).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }
        root.addView(TextView(activity).apply {
            text = "🕒 Per-Hour Custom Reminder Content"
            setTextColor(Color.parseColor("#FACC15"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
            setTypeface(null, Typeface.BOLD)
        })
        root.addView(TextView(activity).apply {
            text = "Leave blank to use your default message. Any filled hour overrides both screen & voice."
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            setPadding(0, dp(activity, 3), 0, dp(activity, 10))
        })

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.55f).toInt()
            )
        }
        val listCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val editors = mutableMapOf<Int, EditText>()

        // Order hours naturally starting from 08:00 AM through 07:00 AM
        val orderedHours = (8..23).toList() + (0..7).toList()
        for (h in orderedHours) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(activity, 6)) }
            }
            row.addView(TextView(activity).apply {
                text = MasterHourlyReminderStore.formatHour12(h)
                setTextColor(Color.parseColor("#FDE68A"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(dp(activity, 78), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            val et = EditText(activity).apply {
                setText(workingMap[h].orEmpty())
                hint = "Default message"
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#475569"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
                background = pill(activity, "#1E293B", 10, "#334155", 1)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            editors[h] = et
            row.addView(et)
            listCol.addView(row)
        }
        scroll.addView(listCol)
        root.addView(scroll)

        root.addView(TextView(activity).apply {
            text = "✓ Apply Per-Hour Messages"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 14), dp(activity, 13), dp(activity, 14), dp(activity, 13))
            background = pill(activity, "#EAB308", 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(activity, 12), 0, 0) }
            setOnClickListener {
                val nextMap = mutableMapOf<Int, String>()
                editors.forEach { (h, et) ->
                    val txt = et.text.toString().trim()
                    if (txt.isNotBlank()) nextMap[h] = txt
                }
                onUpdated(nextMap)
                dlgRef?.dismiss()
            }
        })

        val dlg = AlertDialog.Builder(activity)
            .setView(root)
            .setCancelable(true)
            .create()
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.show()
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dlgRef = dlg
    }
}
