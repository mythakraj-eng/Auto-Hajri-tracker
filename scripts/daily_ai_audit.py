#!/usr/bin/env python3
"""
Auto Hajri Pro — Automated Twice-Daily Cloud AI Attendance Auditor
Runs automatically via GitHub Actions at 08:15 AM IST & 08:15 PM IST.
Audits every worker in Firebase RTDB (Working, P, PP, Shift Change, A, Room-Sleep Red Flags, Dormant Setup)
and saves the report to /meta/daily_audit_reports/{date}_{slot}.json (+ optional WhatsApp Cloud API push).
"""
import json
import os
import urllib.request
from datetime import datetime, timedelta, timezone

IST = timezone(timedelta(hours=5, minutes=30))
FIREBASE_URL = os.getenv("FIREBASE_RTDB_URL", "https://auto-hajri-default-rtdb.firebaseio.com").rstrip("/")
WHATSAPP_TOKEN = os.getenv("WHATSAPP_TOKEN", "")
WHATSAPP_PHONE_ID = os.getenv("WHATSAPP_PHONE_ID", "")
MANAGER_WHATSAPP = os.getenv("MANAGER_WHATSAPP", "")


def fb_request(method, path, data=None):
    url = f"{FIREBASE_URL}{path}.json"
    body = json.dumps(data).encode("utf-8") if data is not None else None
    req = urllib.request.Request(
        url,
        data=body,
        headers={"Content-Type": "application/json", "User-Agent": "AutoHajri-Daily-AI-Auditor"},
        method=method,
    )
    with urllib.request.urlopen(req, timeout=20) as resp:
        raw = resp.read().decode("utf-8")
        return json.loads(raw) if raw and raw != "null" else None


def send_whatsapp(text):
    if not (WHATSAPP_TOKEN and WHATSAPP_PHONE_ID and MANAGER_WHATSAPP):
        return False
    url = f"https://graph.facebook.com/v20.0/{WHATSAPP_PHONE_ID}/messages"
    payload = {
        "messaging_product": "whatsapp",
        "to": MANAGER_WHATSAPP,
        "type": "text",
        "text": {"body": text},
    }
    req = urllib.request.Request(
        url,
        data=json.dumps(payload).encode("utf-8"),
        headers={"Authorization": f"Bearer {WHATSAPP_TOKEN}", "Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=20) as resp:
        return resp.status in (200, 201)


def main():
    now_ist = datetime.now(IST)
    date_key = now_ist.strftime("%Y-%m-%d")
    slot = "MORNING_0815" if now_ist.hour < 14 else "EVENING_2015"
    workers = fb_request("GET", "/workers") or {}

    counts = {"total": 0, "PRESENT": 0, "DOUBLE": 0, "WORKING": 0, "SHIFT_CHANGE": 0, "ABSENT": 0, "VILLAGE": 0}
    red_flags = []
    dormant = []

    for wid, node in workers.items():
        prof = (node or {}).get("profile") or {}
        if prof.get("isMaster"):
            continue
        counts["total"] += 1
        name = prof.get("name") or wid
        st = str(prof.get("todayStatus") or "WAITING").upper()
        steps = int(prof.get("shiftSteps") or 0)
        dist = float(prof.get("distanceMeters") or 0.0)
        is_res = bool(prof.get("isResident"))
        rs = (node or {}).get("remote_settings") or {}
        has_room_pin = bool(rs.get("lockCurrentAsRoomPin"))

        if dist > 35000.0:
            counts["VILLAGE"] += 1
        if st in ("PRESENT", "DOUBLE", "SHIFT_CHANGE", "ABSENT"):
            counts[st] += 1
        elif st in ("WORKING", "WORKING_DOUBLE"):
            counts["WORKING"] += 1

        if st in ("PRESENT", "DOUBLE") and (has_room_pin or (is_res and steps == 0)):
            red_flags.append(f"🚨 {name}: marked {st} with {steps} steps (dist={int(dist)}m, roomPin={has_room_pin})")
        if st == "DOUBLE" and steps < 120:
            red_flags.append(f"⚡ {name}: DOUBLE (PP) with low steps ({steps}) — verify both shifts")

        missing = []
        if prof.get("permFineLoc") is False:
            missing.append("Location Denied")
        if prof.get("permBgLoc") is False:
            missing.append("Bg-Loc Missing")
        if prof.get("gpsOn") is False:
            missing.append("GPS Off")
        if prof.get("batteryUnrestricted") is False:
            missing.append("Battery Restricted")
        if missing:
            dormant.append(f"⚠️ {name}: {', '.join(missing)} (last={prof.get('lastSeenTime', 'N/A')})")

    lines = [
        f"🤖 *AUTO HAJRI DAILY AI AUDIT* ({now_ist.strftime('%d %b %Y · %I:%M %p IST')})",
        f"📊 Total: *{counts['total']}* | ✅ P: *{counts['PRESENT']}* | ⚡ PP: *{counts['DOUBLE']}* | ⏳ Working: *{counts['WORKING']}* | ⇄ Shift: *{counts['SHIFT_CHANGE']}* | ❌ A: *{counts['ABSENT']}* | 🏖️ Village: *{counts['VILLAGE']}*",
        "",
        f"🚨 *Red Flags ({len(red_flags)}):*",
        *(red_flags if red_flags else ["• None — all shifts look clean!"]),
        "",
        f"⚠️ *Dormant / Incomplete Setup ({len(dormant)}):*",
        *(dormant if dormant else ["• All workers have healthy permissions!"]),
    ]
    report_text = "\n".join(lines)
    print(report_text)

    # Save into Firebase /meta/daily_audit_reports/{date}_{slot}.json
    fb_request("PUT", f"/meta/daily_audit_reports/{date_key}_{slot}", {
        "generatedAtIst": now_ist.isoformat(),
        "counts": counts,
        "redFlags": red_flags,
        "dormant": dormant,
        "summaryText": report_text,
    })

    # Write GitHub Actions Job Summary if running on CI
    summary_path = os.getenv("GITHUB_STEP_SUMMARY")
    if summary_path:
        with open(summary_path, "a", encoding="utf-8") as f:
            f.write("## 🤖 Auto Hajri Daily AI Audit Report\n\n```\n" + report_text + "\n```\n")

    if send_whatsapp(report_text):
        print("✅ Audit report sent directly to Manager WhatsApp!")


if __name__ == "__main__":
    main()
