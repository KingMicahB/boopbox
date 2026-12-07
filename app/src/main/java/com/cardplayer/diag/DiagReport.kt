package com.cardplayer.diag

import android.content.Context
import android.content.Intent
import android.nfc.NfcAdapter
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.cardplayer.BoopBoxApp
import com.cardplayer.R
import com.cardplayer.data.AppSettings
import com.cardplayer.playback.CarLink
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The troubleshooting report: the phone, the app, the settings that matter, every card's lift choice, and the
 * recent [DiagLog] trail. Plain text, so a tester can paste it or send it as a file.
 */
object DiagReport {
    private val json = Json { encodeDefaults = true }

    /** Settings never put in a report. */
    private val secret = setOf("settingsPasswordHash", "settingsPasswordSalt")

    fun build(context: Context): String {
        val app = BoopBoxApp.get(context)
        val s = app.settings.settings.value
        val cards = app.cards.cards.value
        val np = app.player.nowPlaying.value
        val pkg = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (_: Exception) {
            null
        }
        val nfc = NfcAdapter.getDefaultAdapter(context)
        return buildString {
            appendLine("BoopBox troubleshooting report")
            appendLine("Made: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date()))
            appendLine()
            appendLine("== Phone")
            appendLine("Model: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), build ${Build.DISPLAY}")
            appendLine("App: ${context.packageName} ${pkg?.versionName} (${pkg?.let { PackageInfoCompat.getLongVersionCode(it) }})")
            appendLine("NFC: " + when {
                nfc == null -> "none"
                nfc.isEnabled -> "on"
                else -> "off"
            })
            appendLine("Car screen connected: ${CarLink.connected}")
            appendLine("Now playing: " + (np?.let { "${it.card.displayName(context)} (${it.card.uid}) playing=${it.isPlaying} external=${it.isExternal}" } ?: "nothing"))
            appendLine()
            appendLine("== Card lifted")
            appendLine("Default for cards: ${s.cardRemovedMode}" + if (s.cardRemoved == null) " (never chosen)" else "")
            appendLine("Override for every card: ${s.cardRemovedOverride ?: "none"}")
            appendLine("Grace: ${s.cardRemovedGraceSeconds}s, ignore in car: ${s.carIgnoreCardLift}, same card toggles: ${s.sameCardToggles}")
            appendLine()
            appendLine("== Cards (${cards.size})")
            cards.forEach { c ->
                // The card's own choice, even when the override beats it, then what actually happens.
                val own = c.cardRemoved ?: "default (${s.cardRemovedMode})"
                val used = c.removedMode(s) + if (s.cardRemovedOverride != null) " (override)" else ""
                appendLine("${c.uid}  ${c.displayName(context)}  [${c.sourceType}]  lift: card=$own, used=$used")
            }
            appendLine()
            appendLine("== Settings")
            settingsLines(s).forEach { appendLine(it) }
            appendLine()
            val events = DiagLog.snapshot()
            appendLine("== Recent events (${events.size}, oldest first)")
            events.forEach { appendLine(it) }
        }
    }

    private fun settingsLines(s: AppSettings): List<String> = try {
        (json.encodeToJsonElement(s) as JsonObject).filterKeys { it !in secret }.map { (k, v) -> "$k: $v" }
    } catch (_: Exception) {
        listOf("(couldn't read)")
    }

    /** The share sheet with the report as a .txt file. */
    fun shareIntent(context: Context): Intent {
        val dir = File(context.cacheDir, "boop-out").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val file = File(dir, "boopbox-report-$stamp.txt")
        file.writeText(build(context))
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.diag_report_subject))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(send, context.getString(R.string.diag_send_report))
    }
}
