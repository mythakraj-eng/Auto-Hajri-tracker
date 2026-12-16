package com.autohajri.tracker

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

/**
 * V11.15 Professional Material-3 Bottom-Sheet UI Kit for Master nested dialogs & option menus.
 * Replaces legacy stock AlertDialog lists/forms with sleek rounded white sheets, colored
 * option cards, labeled inputs, and instant visual feedback.
 */
object MasterSheetUi {

    data class SheetOption(
        val icon: String,
        val title: String,
        val subtitle: String,
        val accentBg: String,
        val accentFg: String,
        val onClick: () -> Unit
    )

    private fun dp(activity: Activity, v: Int): Int =
        (v * activity.resources.displayMetrics.density).toInt()

    private fun pill(activity: Activity, fillHex: String, radiusDp: Int, strokeHex: String? = null, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(activity, radiusDp).toFloat()
            if (strokeHex != null) setStroke(dp(activity, strokeDp), Color.parseColor(strokeHex))
        }
    }

    private fun buildSheetContainer(activity: Activity, title: String, subtitle: String): Pair<LinearLayout, LinearLayout> {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), dp(activity, 22))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadii = floatArrayOf(
                    dp(activity, 24).toFloat(), dp(activity, 24).toFloat(),
                    dp(activity, 24).toFloat(), dp(activity, 24).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }
        root.addView(View(activity).apply {
            background = pill(activity, "#CBD5E1", 4)
            layoutParams = LinearLayout.LayoutParams(dp(activity, 42), dp(activity, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setMargins(0, 0, 0, dp(activity, 14))
            }
        })
        root.addView(TextView(activity).apply {
            text = title
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17f)
            setTypeface(null, Typeface.BOLD)
        })
        if (subtitle.isNotBlank()) {
            root.addView(TextView(activity).apply {
                text = subtitle
                setTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setPadding(0, dp(activity, 3), 0, dp(activity, 12))
            })
        }
        val contentCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        scroll.addView(contentCol)
        root.addView(scroll)
        return root to contentCol
    }

    private fun showAsBottomSheet(activity: Activity, root: View): AlertDialog {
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
        return dlg
    }

    fun showOptionsSheet(
        activity: Activity,
        title: String,
        subtitle: String,
        options: List<SheetOption>
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val (root, contentCol) = buildSheetContainer(activity, title, subtitle)
        var dlgRef: AlertDialog? = null

        for (opt in options) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12))
                background = pill(activity, "#F8FAFC", 14, "#E2E8F0", 1)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(activity, 8)) }
                setOnClickListener {
                    dlgRef?.dismiss()
                    opt.onClick()
                }
            }
            row.addView(TextView(activity).apply {
                text = opt.icon
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                setTextColor(Color.parseColor(opt.accentFg))
                background = pill(activity, opt.accentBg, 12)
                layoutParams = LinearLayout.LayoutParams(dp(activity, 40), dp(activity, 40)).apply {
                    setMargins(0, 0, dp(activity, 12), 0)
                }
            })
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(activity).apply {
                text = opt.title
                setTextColor(Color.parseColor("#0F172A"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                setTypeface(null, Typeface.BOLD)
            })
            if (opt.subtitle.isNotBlank()) {
                textCol.addView(TextView(activity).apply {
                    text = opt.subtitle
                    setTextColor(Color.parseColor("#64748B"))
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    setPadding(0, dp(activity, 2), 0, 0)
                })
            }
            row.addView(textCol)
            row.addView(TextView(activity).apply {
                text = "›"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(activity, 6), 0, dp(activity, 2), 0)
            })
            contentCol.addView(row)
        }

        root.addView(TextView(activity).apply {
            text = "Cancel"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 12), dp(activity, 11), dp(activity, 12), dp(activity, 11))
            background = pill(activity, "#F1F5F9", 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(activity, 6), 0, 0) }
            setOnClickListener { dlgRef?.dismiss() }
        })

        dlgRef = showAsBottomSheet(activity, root)
    }

    fun showEditWorkerSheet(
        activity: Activity,
        worker: FirebaseWorkerNode,
        onSave: (name: String, normalizedPhone: String, company: String, role: String) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val (root, contentCol) = buildSheetContainer(
            activity,
            "Edit Worker Profile",
            "Changes sync live to Firebase & worker device"
        )

        fun makeField(label: String, initial: String, hintTxt: String, isPhone: Boolean = false): EditText {
            contentCol.addView(TextView(activity).apply {
                text = label
                setTextColor(Color.parseColor("#334155"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(activity, 2), dp(activity, 6), 0, dp(activity, 4))
            })
            return EditText(activity).apply {
                hint = hintTxt
                setText(initial)
                setTextColor(Color.parseColor("#0F172A"))
                setHintTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                setPadding(dp(activity, 12), dp(activity, 11), dp(activity, 12), dp(activity, 11))
                background = pill(activity, "#F8FAFC", 12, "#CBD5E1", 1)
                if (isPhone) {
                    inputType = InputType.TYPE_CLASS_PHONE
                    filters = arrayOf(InputFilter.LengthFilter(14))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }.also { contentCol.addView(it) }
        }

        val etName = makeField("Full Name", worker.name, "Worker Full Name")
        val initPhone = AppHealthManager.extractTenDigitIndianMobile(worker.phone) ?: worker.phone
        val etPhone = makeField("10-Digit Indian Mobile", initPhone, "e.g. 9876543210", isPhone = true)

        val tvPhoneBadge = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 4), dp(activity, 4), 0, dp(activity, 2))
        }
        fun refreshBadge(raw: String) {
            if (raw.isBlank()) {
                tvPhoneBadge.text = "Optional · Leave blank or enter exact 10 digits"
                tvPhoneBadge.setTextColor(Color.parseColor("#64748B"))
                return
            }
            val norm = AppHealthManager.normalizeIndianMobile(raw)
            if (norm != null) {
                tvPhoneBadge.text = "✓ Valid mobile ($norm)"
                tvPhoneBadge.setTextColor(Color.parseColor("#047857"))
            } else {
                tvPhoneBadge.text = "✕ Exact 10 digits required (starts with 6–9)"
                tvPhoneBadge.setTextColor(Color.parseColor("#BE123C"))
            }
        }
        refreshBadge(initPhone)
        etPhone.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshBadge(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        contentCol.addView(tvPhoneBadge)

        val etCompany = makeField("Company / Unit", worker.companyName, "e.g. Saboo Silk Mills")
        val etRole = makeField("Role / Shift", worker.role, "e.g. Operator • Day Shift")

        var dlgRef: AlertDialog? = null
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(activity, 16), 0, 0) }
        }
        btnRow.addView(TextView(activity).apply {
            text = "Cancel"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 14), dp(activity, 13), dp(activity, 14), dp(activity, 13))
            background = pill(activity, "#F1F5F9", 12)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply {
                setMargins(0, 0, dp(activity, 8), 0)
            }
            setOnClickListener { dlgRef?.dismiss() }
        })
        btnRow.addView(TextView(activity).apply {
            text = "Save to Firebase"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 14), dp(activity, 13), dp(activity, 14), dp(activity, 13))
            background = pill(activity, "#4F46E5", 12)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f)
            setOnClickListener {
                val rawPhone = etPhone.text.toString().trim()
                val normalized = if (rawPhone.isBlank()) "" else AppHealthManager.normalizeIndianMobile(rawPhone)
                if (rawPhone.isNotBlank() && normalized == null) {
                    Toast.makeText(activity, "Galat number! Exact 10-digit Indian mobile daalein.", Toast.LENGTH_SHORT).show()
                    etPhone.requestFocus()
                    return@setOnClickListener
                }
                dlgRef?.dismiss()
                onSave(
                    etName.text.toString().trim(),
                    normalized ?: "",
                    etCompany.text.toString().trim(),
                    etRole.text.toString().trim()
                )
            }
        })
        root.addView(btnRow)
        dlgRef = showAsBottomSheet(activity, root)
    }

    fun showSwitchMyCompanySheet(
        activity: Activity,
        currentCompany: String,
        detectedLat: Double,
        detectedLng: Double,
        nameHint: String = "",
        onConfirm: (newCompanyName: String, lat: Double, lng: Double, radiusMeters: Float) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val (root, contentCol) = buildSheetContainer(
            activity,
            "Switch My Company",
            "Current: $currentCompany • Purane saare Hajri records & companies 100% safe rahenge"
        )

        contentCol.addView(TextView(activity).apply {
            text = "New Company / Factory Name"
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 2), dp(activity, 4), 0, dp(activity, 4))
        })
        val etCompany = EditText(activity).apply {
            hint = "e.g. New Textile Mill / Unit 2"
            setText(nameHint)
            setTextColor(Color.parseColor("#0F172A"))
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setPadding(dp(activity, 12), dp(activity, 11), dp(activity, 12), dp(activity, 11))
            background = pill(activity, "#F8FAFC", 12, "#CBD5E1", 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        contentCol.addView(etCompany)

        val hasGps = detectedLat != 0.0 && detectedLng != 0.0
        contentCol.addView(TextView(activity).apply {
            text = if (hasGps) {
                "📍 GPS Pre-filled: ${String.format(java.util.Locale.US, "%.5f, %.5f", detectedLat, detectedLng)} (150m Geofence)"
            } else {
                "📍 Current factory GPS will be locked when you arrive on floor."
            }
            setTextColor(Color.parseColor("#047857"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8))
            background = pill(activity, "#ECFDF5", 10, "#A7F3D0", 1)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(activity, 10), 0, 0) }
        })

        var dlgRef: AlertDialog? = null
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(activity, 16), 0, 0) }
        }
        btnRow.addView(TextView(activity).apply {
            text = "Cancel"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 14), dp(activity, 13), dp(activity, 14), dp(activity, 13))
            background = pill(activity, "#F1F5F9", 12)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply {
                setMargins(0, 0, dp(activity, 8), 0)
            }
            setOnClickListener { dlgRef?.dismiss() }
        })
        btnRow.addView(TextView(activity).apply {
            text = "Switch & Keep History"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(activity, 14), dp(activity, 13), dp(activity, 14), dp(activity, 13))
            background = pill(activity, "#4F46E5", 12)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.5f)
            setOnClickListener {
                val cname = etCompany.text.toString().trim()
                if (cname.isBlank()) {
                    Toast.makeText(activity, "Nayi company ka naam daalein", Toast.LENGTH_SHORT).show()
                    etCompany.requestFocus()
                    return@setOnClickListener
                }
                dlgRef?.dismiss()
                onConfirm(cname, detectedLat, detectedLng, 150f)
            }
        })
        root.addView(btnRow)
        dlgRef = showAsBottomSheet(activity, root)
    }
}
