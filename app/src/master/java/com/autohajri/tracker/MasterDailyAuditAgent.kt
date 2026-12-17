package com.autohajri.tracker

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * V11.8 Master AI Daily Attendance Audit Agent (Master Flavor Only):
 * Audits EVERY single worker's Working, P, PP (Double), Shift Change (⇄), Absent (A),
 * suspicious Room-Resident P/PP, and Dormant Permission issues, and produces a
 * ready-to-share Executive Audit Report for the owner/manager.
 */
object MasterDailyAuditAgent {

    data class AuditFlag(
        val workerName: String,
        val phone: String,
        val severity: String, // CRITICAL, WARN, INFO
        val category: String,
        val detail: String
    )

    data class DailyAuditReport(
        val dateStr: String,
        val companyTitle: String,
        val totalWorkers: Int,
        val verifiedPresent: Int,
        val verifiedDouble: Int,
        val workingNow: Int,
        val shiftChangeCount: Int,
        val absentCount: Int,
        val villageLeaveCount: Int,
        val redFlags: List<AuditFlag>,
        val dormantAlerts: List<AuditFlag>,
        val shareableText: String
    )

    fun runDailyAudit(workers: List<FirebaseWorkerNode>, companyTitle: String): DailyAuditReport {
        val dateStr = SimpleDateFormat("dd MMM yyyy · hh:mm a", Locale.US).format(Date())
        var present = 0
        var dbl = 0
        var working = 0
        var shiftChg = 0
        var absent = 0
        var village = 0

        val redFlags = mutableListOf<AuditFlag>()
        val dormantAlerts = mutableListOf<AuditFlag>()

        for (w in workers) {
            val st = w.todayStatus.uppercase(Locale.US)
            val isVillage = w.distanceMeters > 35_000f
            if (isVillage) village++

            when (st) {
                "PRESENT" -> present++
                "DOUBLE" -> dbl++
                "WORKING", "WORKING_DOUBLE" -> working++
                "SHIFT_CHANGE" -> shiftChg++
                "ABSENT" -> absent++
            }

            // Rule 1: Suspicious P or PP with 0 steps / Locked Room Pin / Static Seed Echo
            if (st in listOf("PRESENT", "DOUBLE") && (w.hasLockedRoomPin || w.isSeedEchoZeroSteps || (w.isResident && w.shiftSteps == 0))) {
                val badge = if (st == "DOUBLE") "PP" else "P"
                redFlags.add(
                    AuditFlag(
                        workerName = w.name,
                        phone = w.phone,
                        severity = "CRITICAL",
                        category = "Room-Sleep $badge Alert",
                        detail = "${w.name} marked [$badge] with ${w.shiftSteps} steps (${w.distanceMeters.toInt()}m, RoomPin=${w.hasLockedRoomPin}) — verify floor work!"
                    )
                )
            }

            // Rule 2: Double Duty (PP) verification audit
            if (st == "DOUBLE" && w.shiftSteps < 120) {
                redFlags.add(
                    AuditFlag(
                        workerName = w.name,
                        phone = w.phone,
                        severity = "CRITICAL",
                        category = "Double Duty (PP) Check",
                        detail = "${w.name} has Double Duty [PP] with low steps (${w.shiftSteps}) — confirm both Day & Night shifts."
                    )
                )
            }

            // Rule 3: Shift Change (P⇄) audit — only flag suspicious 0-step or outside-gate rotations
            if (st == "SHIFT_CHANGE" && (w.shiftSteps < 40 || !w.insideZone)) {
                redFlags.add(
                    AuditFlag(
                        workerName = w.name,
                        phone = w.phone,
                        severity = "WARN",
                        category = "Shift Change (P⇄)",
                        detail = "${w.name} has Shift Change (P⇄) with low steps (${w.shiftSteps}, ${w.distanceMeters.toInt()}m) — verify floor work."
                    )
                )
            }

            // Rule 4: False-Absent / Dormant Permission Health check
            val missingIssues = mutableListOf<String>()
            if (!w.permFineLoc) missingIssues.add("Location Denied")
            if (!w.permBgLoc) missingIssues.add("Bg-Location Missing")
            if (!w.gpsOn) missingIssues.add("GPS Off")
            if (!w.batteryUnrestricted) missingIssues.add("Battery Restricted")

            if (missingIssues.isNotEmpty()) {
                dormantAlerts.add(
                    AuditFlag(
                        workerName = w.name,
                        phone = w.phone,
                        severity = "WARN",
                        category = "Dormant / Setup Incomplete",
                        detail = "${w.name}: ${missingIssues.joinToString(", ")} (Last: ${w.lastSeenTime})"
                    )
                )
            } else if (!w.hasRealLiveGps && !isVillage && st == "WAITING") {
                dormantAlerts.add(
                    AuditFlag(
                        workerName = w.name,
                        phone = w.phone,
                        severity = "WARN",
                        category = "Dormant Worker",
                        detail = "${w.name} has no live GPS heartbeat today (Last: ${w.lastSeenTime})"
                    )
                )
            }
        }

        val sb = StringBuilder()
        sb.append("🤖 *AUTO HAJRI AI DAILY AUDIT REPORT*\n")
        sb.append("🏭 *$companyTitle* · $dateStr\n\n")
        sb.append("📊 *Shift Summary (Total: ${workers.size})*\n")
        sb.append("• ✅ Present (P): *$present*\n")
        sb.append("• ⚡ Double Duty (PP): *$dbl*\n")
        sb.append("• ⏳ Working Now: *$working*\n")
        sb.append("• ⇄ Shift Change: *$shiftChg*\n")
        sb.append("• ❌ Absent (A): *$absent*\n")
        if (village > 0) sb.append("• 🏖️ Village Leave (>35km): *$village*\n")

        if (redFlags.isNotEmpty()) {
            sb.append("\n🚨 *Red Flags & Shift Audits (${redFlags.size})*\n")
            for (f in redFlags.take(10)) {
                sb.append("• ${f.detail}\n")
            }
        } else {
            sb.append("\n✅ *Zero Fake P / Double Duty Red Flags Today!*\n")
        }

        if (dormantAlerts.isNotEmpty()) {
            sb.append("\n⚠️ *Dormant / Setup Incomplete (${dormantAlerts.size})*\n")
            for (d in dormantAlerts.take(10)) {
                sb.append("• ${d.detail}\n")
            }
        }

        return DailyAuditReport(
            dateStr = dateStr,
            companyTitle = companyTitle,
            totalWorkers = workers.size,
            verifiedPresent = present,
            verifiedDouble = dbl,
            workingNow = working,
            shiftChangeCount = shiftChg,
            absentCount = absent,
            villageLeaveCount = village,
            redFlags = redFlags,
            dormantAlerts = dormantAlerts,
            shareableText = sb.toString().trim()
        )
    }
}
