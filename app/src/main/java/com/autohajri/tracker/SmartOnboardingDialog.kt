package com.autohajri.tracker

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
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

            val initialDigits = AppHealthManager.extractTenDigitIndianMobile(refreshed.phone)
                ?: refreshed.phone.filter { it.isDigit() }.takeLast(10)

            val etPhone = EditText(activity).apply {
                hint = "10-Digit Mobile Number (e.g. 9876543210)"
                inputType = InputType.TYPE_CLASS_PHONE
                filters = arrayOf(InputFilter.LengthFilter(14))
                setText(initialDigits)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setAutofillHints(View.AUTOFILL_HINT_PHONE)
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
                }
            }

            val tvPhoneHint = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(4), dp(2), dp(4), dp(6))
            }

            fun refreshPhoneHint(raw: String) {
                val normalized = AppHealthManager.normalizeIndianMobile(raw)
                val digitsOnly = raw.filter { it.isDigit() }
                if (normalized != null) {
                    tvPhoneHint.text = "✓ Valid 10-digit mobile ($normalized)"
                    tvPhoneHint.setTextColor(Color.parseColor("#047857"))
                } else {
                    val count = digitsOnly.length
                    tvPhoneHint.text = "✕ Exact 10-digit Indian mobile chahiye (6–9 se shuru · Abhi: $count digits)"
                    tvPhoneHint.setTextColor(Color.parseColor("#BE123C"))
                }
            }
            refreshPhoneHint(etPhone.text.toString())
            etPhone.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    refreshPhoneHint(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: Editable?) {}
            })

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
            layout.addView(tvPhoneHint)
            layout.addView(etCompany)
            if (!BuildConfig.IS_MASTER_APP) {
                layout.addView(tvWorkplaceModeToggle)
            }

            val dlg = AlertDialog.Builder(activity)
                .setTitle(if (BuildConfig.IS_MASTER_APP) "👑 Master Profile & Company Setup" else "👷 Auto Hajri 1-Time Setup")
                .setMessage("Apna Naam aur sahi 10-digit Mobile Number daalein (Cloud Backup & Auto-Map ke liye):")
                .setView(layout)
                .setCancelable(forceEdit)
                .setPositiveButton("Save & Activate", null)
                .apply {
                    if (forceEdit) setNegativeButton("Cancel", null)
                }
                .create()

            dlg.setOnShowListener {
                dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val name = etName.text.toString().trim()
                    if (name.length < 2) {
                        etName.error = "Apna sahi naam likhein"
                        etName.requestFocus()
                        return@setOnClickListener
                    }
                    val normalizedPhone = AppHealthManager.normalizeIndianMobile(etPhone.text.toString())
                    if (normalizedPhone == null) {
                        etPhone.error = "Exact 10-digit mobile number daalein (6–9 se shuru)"
                        etPhone.requestFocus()
                        Toast.makeText(activity, "Galat number! Sahi 10-digit mobile number daalein.", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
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
                        phone = normalizedPhone,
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
                    dlg.dismiss()
                    onSaved?.invoke()
                }
            }
            dlg.show()
        }
    }
}
