package com.autohajri.tracker

import android.content.Context
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** One-time local profile capture. Phone number is collected but not OTP-verified. */
object UserProfilePrompt {
    private const val PREFS = "auto_hajri_profile"
    private const val COMPLETE = "profile_complete"

    fun isComplete(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(COMPLETE, false)

    fun showIfNeeded(activity: MainActivity) {
        if (isComplete(activity) || activity.isFinishing || activity.isDestroyed) return

        val density = activity.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val intro = TextView(activity).apply {
            text = "Enter your details once. They will be saved on this phone and synced to your private Auto Hajri profile when Firebase is configured."
            textSize = 14f
        }
        val name = EditText(activity).apply {
            hint = "Full name"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            maxLines = 1
        }
        val phone = EditText(activity).apply {
            hint = "Phone number (10-digit India or +country code)"
            inputType = InputType.TYPE_CLASS_PHONE
            maxLines = 1
        }
        val notice = TextView(activity).apply {
            text = "Your phone number is not verified by OTP. It is used as profile information only."
            textSize = 12f
        }
        container.addView(intro)
        container.addView(name, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 2 })
        container.addView(phone, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        container.addView(notice, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = pad / 3 })

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Welcome to Auto Hajri Pro")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("Save details", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val fullName = name.text.toString().trim().replace(Regex("\\s+"), " ")
                val phoneRaw = phone.text.toString().trim()
                val digits = phoneRaw.filter { it.isDigit() }
                if (fullName.length !in 2..70 || fullName.any { it.isISOControl() }) {
                    name.error = "Enter a valid name"; return@setOnClickListener
                }
                if (digits.length !in 10..15) {
                    phone.error = "Enter a valid phone number with country code"; return@setOnClickListener
                }
                val normalizedPhone = if (digits.length == 10) "+91$digits" else "+$digits"
                val saved = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString("display_name", fullName)
                    .putString("phone_number", normalizedPhone)
                    .putBoolean(COMPLETE, true)
                    .commit()
                if (!saved) {
                    android.widget.Toast.makeText(activity, "Could not save details. Please try again.", android.widget.Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                FirebaseSyncManager.get(activity).syncProfile(fullName, normalizedPhone)
                dialog.dismiss()
            }
        }
        dialog.show()
    }
}
