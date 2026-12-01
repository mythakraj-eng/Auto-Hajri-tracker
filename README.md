# Auto Hajri Pro v3.0 — Enterprise Automatic Attendance Engine

100% Automatic Zero-Touch Industrial Attendance (Hajri) App for Android:
- **Zero Manual Attendance Overrides:** 100% tamper-proof automatic attendance via GPS Geofencing + Continuous Dwell Engine.
- **Redesigned Enterprise UI & Adaptive Icon:** Executive Dark-Slate & Emerald dashboard, live GPS Distance Radar, and an Android 8.0+ Adaptive Launcher Icon (`mipmap-anydpi-v26`) with radar ripples, biometric shield, and 24h shift clock arc.
- **Anti-False Hajri (Dual-Layer Dwell Filter):** Requires staying inside the company duty zone for the configured dwell duration (default 15 mins) before marking hajri. Short company visits or passing by the gate never trigger false attendance.
- **12-Hour Auto Shift Detection:** Day Shift (`08:00 – 20:00`) and Night Shift (`20:00 – 08:00`) with intelligent boundary resolution.
- **Meal / Tea Break Deduplication:** Stepping out for lunch, dinner, or tea and returning in the same shift is automatically ignored so hajri never double-counts.
- **Continuous Double Hajri (2x) & Shift Change Engine:**
  - **Double Hajri (`2x`):** Automatically tracks Day + Night (or Night + Day) double shifts—even if the worker stays continuously inside the plant across the `20:00` or `08:00` shift boundary without leaving the geofence!
  - **Shift Change (`⇄`):** Automatically detects when a worker completes Night Shift and returns for Day Shift (`Night -> Day`) or transitions `Day -> Night`, marking `SHIFT CHANGE`.
- **Interactive Monthly Calendar:** Visual monthly grid with status ticks (`✓`, `2x`, `⇄`, `✕`, `WO`) on every date and detailed shift arrival timestamps.
