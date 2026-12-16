package com.autohajri.tracker

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * V11.17 Master-Only Transparent Audio Picker Activity.
 * Lets the user pick any recorded voice clip or MP3 from their phone with persistable URI access,
 * without touching MainActivity.kt (keeping the Worker APK 100% untouched).
 */
class MasterAudioPickerActivity : AppCompatActivity() {

    private val pickAudioLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val displayName = resolveDisplayName(uri)
            MasterHourlyReminderStore.update(this) {
                it.copy(
                    voiceSource = MasterHourlyReminderStore.VOICE_CUSTOM_AUDIO,
                    customAudioUri = uri.toString(),
                    customAudioLabel = displayName,
                    speakAloud = true
                )
            }
            Toast.makeText(this, "Custom reminder audio saved: $displayName", Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            pickAudioLauncher.launch(arrayOf("audio/*"))
        } catch (_: Exception) {
            Toast.makeText(this, "Unable to open audio picker on this device", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Custom Voice Clip"
    }
}
