package com.autohajri.tracker

import android.content.Context

/**
 * V9.1 100% Silent Zero-Notification Mode:
 * All attendance marking, self-healing, and background checks run completely silently
 * with zero status-bar notifications and zero notification permission prompts.
 */
object NotificationHelper {
    fun show(context: Context, title: String, message: String, id: Int = 1001) {
        // Intentionally 100% silent — zero notifications shown
    }

    fun showConfirmationPrompt(context: Context, shift: String, dutyDate: String) {
        // Intentionally 100% silent — zero notifications shown
    }
}
