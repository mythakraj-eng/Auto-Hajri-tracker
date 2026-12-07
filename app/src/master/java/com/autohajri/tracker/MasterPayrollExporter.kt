package com.autohajri.tracker

import android.content.Intent
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Modular Master-only 1-Tap Payroll Register CSV exporter.
 * Computes P / PP / ⇄ / A / Total Hajri Units & Gross Payable Wage per worker.
 */
object MasterPayrollExporter {

    data class PayrollRow(
        val name: String,
        val phone: String,
        val company: String,
        val pCount: Int,
        val ppCount: Int,
        val shiftChangeCount: Int,
        val aCount: Int,
        val totalHajriUnits: Double,
        val dailyRateInr: Double,
        val grossPayInr: Double
    )

    fun computeRow(node: FirebaseWorkerNode, dailyRateInr: Double): PayrollRow {
        var p = 0
        var pp = 0
        var sc = 0
        var a = 0
        var units = 0.0
        for (rec in node.recordsMap.values) {
            when (rec.status) {
                "PRESENT" -> p++
                "DOUBLE" -> pp++
                "SHIFT_CHANGE" -> sc++
                "ABSENT" -> a++
            }
            units += rec.hajriUnits()
        }
        val safeRate = if (dailyRateInr.isFinite() && dailyRateInr >= 0.0) dailyRateInr else 0.0
        return PayrollRow(
            name = node.profile.name,
            phone = node.profile.phone,
            company = node.profile.companyName,
            pCount = p,
            ppCount = pp,
            shiftChangeCount = sc,
            aCount = a,
            totalHajriUnits = units,
            dailyRateInr = safeRate,
            grossPayInr = units * safeRate
        )
    }

    fun buildCsvContent(list: List<FirebaseWorkerNode>, dailyRateInr: Double): String {
        val sb = StringBuilder()
        sb.appendLine("Worker Name,Mobile,Company,P (1x),PP (2x),Shift Change,Absent,Total Hajri Units,Daily Rate (INR),Gross Payable (INR)")
        var grandUnits = 0.0
        var grandPay = 0.0
        for (node in list) {
            val row = computeRow(node, dailyRateInr)
            grandUnits += row.totalHajriUnits
            grandPay += row.grossPayInr
            sb.appendLine(
                listOf(
                    csvCell(row.name),
                    csvCell(row.phone),
                    csvCell(row.company),
                    row.pCount.toString(),
                    row.ppCount.toString(),
                    row.shiftChangeCount.toString(),
                    row.aCount.toString(),
                    String.format(Locale.US, "%.1f", row.totalHajriUnits),
                    String.format(Locale.US, "%.0f", row.dailyRateInr),
                    String.format(Locale.US, "%.0f", row.grossPayInr)
                ).joinToString(",")
            )
        }
        sb.appendLine(
            "TOTAL (${list.size} Workers),,,,,,,${String.format(Locale.US, "%.1f", grandUnits)},,${String.format(Locale.US, "%.0f", grandPay)}"
        )
        return sb.toString()
    }

    private fun csvCell(raw: String): String {
        val clean = raw.replace("\"", "\"\"")
        return "\"$clean\""
    }

    fun promptAndExport(activity: AppCompatActivity, list: List<FirebaseWorkerNode>) {
        if (list.isEmpty()) {
            Toast.makeText(activity, "Export ke liye koi worker data nahi mila.", Toast.LENGTH_SHORT).show()
            return
        }
        val etRate = EditText(activity).apply {
            hint = "Daily Hajri Rate ₹ (e.g. 500)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText("500")
        }
        AlertDialog.Builder(activity)
            .setTitle("💰 1-Tap Payroll Register CSV")
            .setMessage("${list.size} workers ke liye Daily Rate (₹ per P) darj karein:")
            .setView(etRate)
            .setPositiveButton("Export Payroll CSV") { _, _ ->
                val rate = etRate.text.toString().trim().toDoubleOrNull() ?: 500.0
                exportNow(activity, list, rate)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun exportNow(activity: AppCompatActivity, list: List<FirebaseWorkerNode>, dailyRateInr: Double) {
        runCatching {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            val outDir = File(activity.cacheDir, "exports").apply { mkdirs() }
            val file = File(outDir, "AutoHajri_Payroll_$stamp.csv")
            file.writeText(buildCsvContent(list, dailyRateInr), Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Auto Hajri Payroll Register ($stamp)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(intent, "Share Payroll Register CSV"))
        }.onFailure {
            Toast.makeText(activity, "Payroll export error: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }
}
