# Auto Hajri Pro V5 — Production Checklist

## Release gates

- [ ] `gradle testDebugUnitTest assembleDebug` succeeds on JDK 17 with Android SDK 34.
- [ ] Install/upgrade test from V4 preserves all historical attendance records.
- [ ] SQLite migration tested with empty, valid, large, and malformed legacy JSON.
- [ ] Verify the app never marks attendance from a null, stale, inaccurate, or outside-zone geofence fix.
- [ ] Verify duplicate geofence broadcasts cannot create duplicate shift records.
- [ ] Verify Day/Night boundary cases at 07:14, 07:15, 19:59, 20:00 and midnight.
- [ ] Verify continuous presence resets after an outside-zone sample, reboot, or long sampling gap.
- [ ] Verify location change failure leaves the previous fence and stored location active.
- [ ] Verify permission revocation, GPS disabled, and geofence registration failure prevent automatic ABSENT decisions.
- [ ] Verify reboot, package replacement, time change and timezone change recovery.
- [ ] Verify offline operation for at least 7 days.
- [ ] Verify no raw coordinates leave the device.

## Device matrix

Test current supported Android releases on Motorola, Samsung, Xiaomi/Redmi, Vivo, Oppo/Realme, and Google Pixel devices. Include battery saver, Doze, low-memory process death, force-stop/relaunch, airplane mode, weak GPS indoors, and location permission changes.

## Metrics to measure in field pilots

- False-positive attendance rate.
- Missed attendance rate.
- Uncertain-event rate.
- Duplicate-event rate.
- Recovery success rate.
- Battery impact over 24 hours.
- Geofence delivery latency.
- SQLite migration success rate.

Do not claim 100% reliability. Publish measured pilot results and clearly explain Android background-location limitations.

## V6 Guardian Engine gates

- [ ] Verify GuardianWorker unique periodic work is enqueued from app launch and boot recovery.
- [ ] Verify randomized checkpoint due windows do not request continuous GPS or use cached lastLocation.
- [ ] Verify location fixes older than 120 seconds, inaccurate fixes, and future-dated fixes are rejected.
- [ ] Verify dashboard health changes for missing background permission, disabled location, missing geofence registration and delayed WorkManager execution.
- [ ] Verify human confirmation notification appears only after missing fresh evidence and current shift is unmarked, with cooldown respected.
- [ ] Verify one-tap confirmation writes only `SELF_REPORTED_NOT_GPS_VERIFIED` to the event journal and never changes attendance records.
- [ ] Verify routine rollover sampling occurs only around 07:30–08:30 and 19:30–20:30.
- [ ] Verify force-stop is reported as a platform limitation; do not claim automatic restart while force-stopped.
- [ ] Measure battery impact against V5.1 on all target OEM families over a minimum 72-hour pilot.


## V7 Intelligent Guardian gates

- [ ] Upgrade from V6 reuses the existing unique Guardian WorkManager name (no duplicate periodic Guardian schedules).
- [ ] Fresh, accurate GPS inside the duty zone refreshes evidence and can contribute to the existing continuous-presence rules.
- [ ] Fresh, accurate GPS outside the duty zone is journaled as outside evidence, resets the dwell chain, never marks attendance, and does not permanently suppress human fallback.
- [ ] Missing, stale, inaccurate, future-dated, invalid-coordinate and permission-denied checkpoint outcomes are journaled.
- [ ] Confirmation is offered only for an unmarked active shift after the evidence timeout; accepting it records self-report only and starts the cooldown.
- [ ] Dashboard confidence states are distinguished: VERIFIED, PROBABLE, SELF CONFIRMED, OUTSIDE ZONE and UNCERTAIN.
- [ ] Battery Saver and low-battery checkpoint windows are less frequent than normal mode; verify measured battery impact and confirm geofence events still work.
- [ ] Missing geofence registration triggers a rate-limited recovery attempt; killed callbacks release the stale in-flight lock after 15 minutes.
- [ ] Wall-clock jumps are detected against monotonic elapsed time; affected dates are marked incomplete and cannot be auto-marked absent.
- [ ] User acknowledgement of the clock warning does not retroactively clear incomplete-day safeguards.
- [ ] Firebase-disabled and offline operation remain fully functional; repeated sync attempts do not duplicate attendance.
- [ ] No fleet telemetry or raw location upload is enabled by default.
