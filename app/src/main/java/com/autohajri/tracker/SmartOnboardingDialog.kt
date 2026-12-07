package com.autohajri.tracker

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

object SmartOnboardingDialog {
    fun showSmartProfileOnboardingIfNeeded(
        activity: AppCompatActivity,
        store: AttendanceStore,
        forceEdit: Boolean = false,
        onSaved: (() -> Unit)? = null
    ) {
        val fb = FirebaseSyncManager.get(activity)
        val current = fb.getLocalProfile()
        if (current.isRegistered && !forceEdit) return

        fb.autoFetchCompanyAndAreaName { autoCompany, masterLat, masterLng ->
            if (activity.isFinishing || activity.isDestroyed) return@autoFetchCompanyAndAreaName
            val refreshed = fb.getLocalProfile()
            if (refreshed.isRegistered && !forceEdit) return@autoFetchCompanyAndAreaName

            if (!store.getConfig().isSet && masterLat != null && masterLng != null) {
                runCatching {
                    store.saveDutyLocation(masterLat, masterLng, 150f)
                }
            }

            val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
            val layout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(22), dp(14), dp(22), dp(8))
            }

            val etName = EditText(activity).apply {
                hint = "Apna Naam (Full Name)"
                setText(refreshed.name)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setAutofillHints(View.AUTOFILL_HINT_NAME)
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                }
            }

            val etPhone = EditText(activity).apply {
                hint = "Mobile Number (10-Digit)"
                inputType = InputType.TYPE_CLASS_PHONE
                setText(refreshed.phone)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setAutofillHints(View.AUTOFILL_HINT_PHONE)
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                }
            }

            val etCompany = EditText(activity).apply {
                hint = "Company / Factory Name (Ya Blank Chhodein Auto-Detect ke liye)"
                setText(refreshed.companyName.ifBlank { autoCompany })
            }

            var onboardingWorkMode = 0
            val detectedName = refreshed.companyName.ifBlank { autoCompany.ifBlank { "Saboo Silk Mills" } }
            val tvWorkplaceModeToggle = TextView(activity).apply {
                text = "🏭 Mode 1: Main ishi company ($detectedName) mein kaam karta hoon\n(Agar Gaon/Chhutti par hain ya Dusri company mein hain toh yahan Tap karein)"
                setTextColor(Color.parseColor("#065F46"))
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(10), dp(9), dp(10), dp(9))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(Color.parseColor("#ECFDF5"))
                    setStroke(dp(1), Color.parseColor("#10B981"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, dp(8), 0, dp(4)) }
                setOnClickListener {
                    onboardingWorkMode = (onboardingWorkMode + 1) % 3
                    when (onboardingWorkMode) {
                        0 -> {
                            text = "🏭 Mode 1: Main ishi company ($detectedName) mein kaam karta hoon\n(Agar Gaon/Chhutti par hain ya Dusri company mein hain toh yahan Tap karein)"
                            setTextColor(Color.parseColor("#065F46"))
                            background = GradientDrawable().apply {
                                cornerRadius = dp(10).toFloat()
                                setColor(Color.parseColor("#ECFDF5"))
                                setStroke(dp(1), Color.parseColor("#10B981"))
                            }
                            etCompany.setText(detectedName)
                        }
                        1 -> {
                            text = "🏖️ Mode 2: Abhi Gaon / Chhutti par hoon ✓\n(Gaon mein galat hajri nahi lagegi; jab aap Company Gate par wapas aayenge tab Hajri apne aap chalu ho jayegi!)"
                            setTextColor(Color.parseColor("#1E3A8A"))
                            background = GradientDrawable().apply {
                                cornerRadius = dp(10).toFloat()
                                setColor(Color.parseColor("#EFF6FF"))
                                setStroke(dp(1), Color.parseColor("#3B82F6"))
                            }
                            etCompany.setText(detectedName)
                        }
                        else -> {
                            text = "🚶 Mode 3: Main DUSRI company mein kaam karta hoon ✓\n(Jab aap apni company mein shift karenge, AI apne aap aapki company aur gate map kar lega!)"
                            setTextColor(Color.parseColor("#92400E"))
                            background = GradientDrawable().apply {
                                cornerRadius = dp(10).toFloat()
                                setColor(Color.parseColor("#FEF3C7"))
                                setStroke(dp(1), Color.parseColor("#D97706"))
                            }
                            etCompany.setText("")
                            etCompany.hint = "Apni Company ka Naam likhein (Ya AI Auto-Detect karega)"
                        }
                    }
                }
            }

            layout.addView(etName)
            layout.addView(etPhone)
            layout.addView(etCompany)
            if (!BuildConfig.IS_MASTER_APP) {
                layout.addView(tvWorkplaceModeToggle)
            }

            AlertDialog.Builder(activity)
                .setTitle(if (BuildConfig.IS_MASTER_APP) "👑 Master Profile & Company Setup" else "👷 Auto Hajri 1-Time Setup")
                .setMessage("Naam, Mobile Number aur Company confirm karein (Firebase Cloud Backup & Auto-Map ke liye):")
                .setView(layout)
                .setCancelable(forceEdit)
                .setPositiveButton("Save & Activate") { _, _ ->
                    val name = etName.text.toString().trim().ifBlank { refreshed.name }
                    val phone = etPhone.text.toString().trim()
                    val typedComp = etCompany.text.toString().trim()
                    val isOtherComp = onboardingWorkMode == 2
                    val isVillageLeave = onboardingWorkMode == 1
                    val comp = when {
                        typedComp.isNotBlank() -> typedComp
                        isOtherComp -> "Auto-Detecting Workplace..."
                        else -> autoCompany.ifBlank { "Saboo Silk Mills" }
                    }
                    AutonomousFactoryMapper.setProvisionalOrPendingMigrationMode(
                        activity,
                        isPendingOtherCompany = isOtherComp,
                        isInstalledOnVillageLeave = isVillageLeave
                    )
                    fb.saveLocalProfile(
                        name = name,
                        phone = phone,
                        companyName = comp,
                        role = if (BuildConfig.IS_MASTER_APP) "Master Admin • Owner" else "Worker • Auto Shift"
                    )
                    Toast.makeText(
                        activity,
                        when {
                            isVillageLeave -> "🏖️ Village Leave Mode Active! Company Gate par wapas aate hi Hajri apne aap chalu ho jayegi."
                            isOtherComp -> "🚶 Saved! Aapki company gate par AI khud map aur hajri chalu kar dega."
                            else -> "Profile & Firebase Cloud Backup Active!"
                        },
                        Toast.LENGTH_LONG
                    ).show()
                    onSaved?.invoke()
                }
                .apply {
                    if (forceEdit) setNegativeButton("Cancel", null)
                }
                .show()
        }
    }
}
