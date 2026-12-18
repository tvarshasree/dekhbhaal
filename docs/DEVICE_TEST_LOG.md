# DekhBhaal — Device Test Log

Record every physical/emulator result here with the exact device, Android version and app version.
Nothing is reported as working on a device until it appears in this log.

## Status summary (updated 2026-12-17)

| Milestone | Status | Checkpoint |
|---|---|---|
| P0-1 Skeleton, roles, EN/HI | ✅ Confirmed: automated checks + physical test on Phone A (Moto G57 Power, Android 17) | commit `0764ece`, branch `p0-1-skeleton-and-design` |
| Design system v1 "Sunshine & Citrus" | ✅ Confirmed: automated checks + physical test on Phone A | commit `0764ece` |
| P0-2 Charging monitor (app open only) | ✅ Automated, simulated and real-cable tests pass on Phone A | branch `p0-2-charging-monitor` (uncommitted) |

**Pending (explicitly not yet done; do not report as passed):**
| Item | Applies to | Status |
|---|---|---|
| Physical test on Phone B, OPPO A79 5G (Android version also unknown) | P0-1, Design v1 | ⏳ Pending: phone not yet connected |
| Hindi copy review by a native speaker | P0-1, Design v1 (all Hindi strings) | ⏳ Pending: screenshots ready in `screenshots/p0-1` and `screenshots/design-v1` |
| Themed (monochrome) app icon on a launcher with themed icons on | Design v1 | ⏳ Pending |
| Android 15 emulator pass | P0-1 | ⏳ Planned in P1-6 |

## Devices
| Role | Model | Android version | Security patch | Notes |
|---|---|---|---|---|
| A — Shed | Motorola Moto G57 Power (`moto g57 power`, serial ZD222W4X7J) | **Android 17 (API 37)** | 2026-10-01 | 1080×2400, density 390. Not Android 16 as assumed: we get physical Android 17 coverage. |
| B — Caretaker (primary) | OPPO A79 5G | *to verify* | | |
| C — Backup 1 | *third phone or Play-enabled emulator* | | | |

## Build toolchain (P0-1)
| Item | Value |
|---|---|
| Gradle | 8.14.3 (wrapper) |
| JDK used to run Gradle | Oracle JDK 19.0.2 (`JAVA_HOME="C:\Program Files\Java\jdk-19"`). Gradle 8.14 can't run on Android Studio's bundled JDK 25. |
| Android Gradle Plugin | 8.13.0 |
| Kotlin | 2.2.20 |
| compileSdk / targetSdk / minSdk | 36 / 36 / 26 |
| Compose BOM | 2025.09.00 |

## Merged-manifest permissions

| Milestone | Permission | Declared by | Notes |
|---|---|---|---|
| P0-1 | `com.dekhbhaal.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | androidx.core (merged) | Signature-level, app-internal; used by `ContextCompat.registerReceiver` |
| P0-1 | *(no other permissions)* | — | `WAKE_LOCK` is not present yet; it should appear with WorkManager/FCM and will be recorded then |
| P0-2 | *(unchanged)* | — | Room adds no permissions; `dumpsys package` on Phone A still lists only the internal receiver permission |

## Results

### P0-1 — Skeleton, roles, localization (2026-12-17)

**Automated** (`gradlew assembleDebug testDebugUnitTest lintDebug`, JDK 19)
| Check | Result |
|---|---|
| Build | ✅ Pass |
| Unit tests | ✅ 10/10 pass: string parity, format args, no blank strings, no "confirmed power failure" wording, no hard-coded Compose text, error-code mapping, start route, language/role parsing |
| Lint | ✅ No issues |

**Physical: Phone A, Moto G57 Power, Android 17 (API 37).** Screenshots: [screenshots/p0-1](screenshots/p0-1/)
| Check | Result |
|---|---|
| Fresh install opens on language screen; Continue disabled until a choice | ✅ |
| Select Hindi → UI switches to Hindi instantly; system app locale = `[hi]` | ✅ |
| Devanagari rendering (matras, conjuncts, nukta) at normal size | ✅ No clipping |
| Select Shed phone → shed home (Hindi) | ✅ |
| Force-stop + relaunch → reopens on shed home, still Hindi | ✅ Persists |
| Change language from home → language screen with back arrow, current language pre-selected → English applies instantly, returns to home; system app locale = `[en]` | ✅ |
| Change role → Caretaker phone → caretaker home | ✅ |
| Back on home exits the app; relaunch returns to the same home | ✅ |
| Font scale 2.0 + display size 130 % (density 507): language, role and shed home screens in Hindi | ✅ After fixes below: all text readable, all content reachable by scrolling, buttons clear of the gesture bar |
| Device display settings restored afterwards (font 1.0, density 390) | ✅ |

**Defects found on device and fixed in this milestone**
1. Choice-card labels sat at the top of the card instead of centred → min height moved to the inner row.
2. Bottom primary button sat ~10 px from the gesture bar (edge-to-edge) → `navigationBarsPadding()` on the bottom bar.
3. At max size, the radio + icon left only 2–3 words per line for descriptions → icon moved onto the title line.
4. Wrapped two-line button labels were left-aligned → centred.

**Still pending**
| Check | Status |
|---|---|
| Same checks on Phone B (OPPO A79 5G) | ⏳ Not connected yet |
| Hindi copy reviewed by a native speaker | ⏳ Screenshots ready in `screenshots/p0-1` |
| Android 15 emulator pass | ⏳ Planned in P1-6 |

### Design system v1 — "Sunshine & Citrus" (2026-12-17)

Visual redesign only: no change to navigation, data, roles, permissions or backend contracts.
Palette: Sunshine yellow #F5C842 (primary), tangerine #F28A35 (secondary), teal #3D8790 (balance),
ivory #FFF5E5, charcoal #2A2723; emergency red #B3261E kept outside the brand palette.

**Automated**
| Check | Result |
|---|---|
| Build | ✅ Pass |
| Unit tests | ✅ 10/10 pass (string parity incl. 9 new strings, no hard-coded UI text) |
| Lint | ✅ No issues |
| Contrast (WCAG) of every text/background pair in the palette | ✅ ≥ 4.5:1 for text, ≥ 3:1 for icons and outlines. White on yellow/orange fails, so never used |
| Merged manifest | ✅ Unchanged; App info shows "No permissions requested" |

**Physical: Phone A, Moto G57 Power, Android 17 (API 37).** Screenshots: [screenshots/design-v1](screenshots/design-v1/)
| Check | Result |
|---|---|
| Welcome screen (mark, name, tagline) → Hindi selected (gold border, gold radio) | ✅ |
| Role screen in Hindi, shed selected | ✅ |
| Shed home (Hindi): headline status, checklist, "stays silent" note, settings | ✅ No clipping |
| Caretaker home (English) | ✅ |
| Language switch Hindi ↔ English from home; app locale follows | ✅ `[hi]` / `[en]` |
| Font scale 2.0 + display 130 %: shed and caretaker homes, language screen | ✅ After fix: headline badge stacks above text; titles hyphenate only if needed; body text never hyphenated |
| App icon: chick on teal, adaptive mask | ✅ (App info screenshot) |
| Device display settings restored (font 1.0, density 390) | ✅ |

**Defect found on device and fixed:** at font scale 2.0 the headline card's side icon squeezed
"Monitoring unavailable" into a mid-word break → icon stacks above the text from font scale 1.3.

**Not yet checked:** OPPO A79 5G; the themed (monochrome) icon on a launcher with themed icons on; Hindi copy review by a native speaker.

### P0-2 — Charging detection, incident IDs, local outbox (2026-12-18)

Scope: detection while the app runs in the Shed role. No foreground service yet (P0-3), so
monitoring stops when Android kills the app; no network (P0-5); no sound, vibration or notification.

**Automated** (`gradlew assembleDebug testDebugUnitTest lintDebug`, JDK 19)
| Check | Result |
|---|---|
| Build | ✅ Pass |
| Unit tests | ✅ 37/37 pass: 26 state-machine tests (debounce incl. 4 999 vs 5 000 ms, stale/early timers, resume, repeat, restart cases, charger-type lag, config limits), silence scan of shed code, and the 10 P0-1 tests |
| Lint | ✅ No issues |
| Room tests on Phone A (`connectedDebugAndroidTest`, real SQLite) | ✅ 6/6: incident + event + state written together; second open incident refused (existing ID returned); failed event insert rolls back the incident; resume idempotent and never resolves; new incident after resume; empty first load |

**Simulated charger on Phone A, Moto G57 Power, Android 17 (API 37).** App in Shed role, English.
Charger state driven by `adb shell dumpsys battery unplug` / `reset` (the system sends the real
power broadcasts). Results read from the app's database copied off the phone.
| Check | Expected | Result |
|---|---|---|
| Unplug 10 s, re-plug | 1 incident; `POSSIBLE_POWER_INTERRUPTION` + `CHARGING_RESUMED`, same `incidentId`, both `PENDING`; not resolved | ✅ |
| Event time | Time charging stopped, not end of debounce | ✅ `opened_at` = unplug time; log shows incident written ~5 s later |
| Unplug 3 s, re-plug | 0 incidents | ✅ "reconnected within debounce: nothing recorded" |
| Unplug 7 s → re-plug → unplug 7 s | 2 distinct incidents | ✅ |
| Force-stop + reopen 3× while unplugged with an open incident | Still 1 open incident, no new event | ✅ |
| Re-plug while app stopped, reopen | `CHARGING_RESUMED`, `detected_late = 1` | ✅ |
| Unplug while app stopped, reopen | 1 incident after 5 s, `detected_late = 1` | ✅ |
| Notifications posted / audio used by the app | None | ✅ 0 notifications; no audio entries |
| Permissions | Unchanged | ✅ |

**Defect found on device and fixed:** after a re-plug, the battery status still reported "no
charger" when the connect broadcast arrived, so the next incident recorded `plug_type_before =
UNKNOWN`. Charger type is now learned from the following battery update (which can never start or
cancel a debounce). Re-tested: `USB` recorded.

**Real cable on Phone A (USB cable to the PC, app open in Shed role), 2026-12-18 00:45.**
Times are what Android reported to the app (unplug → re-plug), from the incident rows.
| Action by tester | Phone-reported duration | Result |
|---|---|---|
| Unplug ~10 s, re-plug | 12.7 s | ✅ 1 incident; `CHARGING_RESUMED` on the same incident; `plug_type_before = USB`; not resolved |
| Unplug ~2 s ("flicker"), re-plug | **14.6 s** | 1 incident: correct for a 14.6 s interruption, but **the short-flicker case was not exercised**: the phone did not report the re-plug within 5 s |
| Sound/vibration during both | None | ✅ Tester confirmed silent; app posted 0 notifications and used no audio (adb) |

**Real cable, second session (2026-12-18 00:53–00:56).** Timeline from the phone's own
`battery_status` and process events, matched against the app's database.
| Phone timeline | Expected | Result |
|---|---|---|
| Unplugged 00:53:56.1 → re-plugged 00:53:58.1 (**2.0 s**) | Nothing recorded | ✅ No incident |
| Unplugged 00:54:14 → re-plugged 00:54:23 (9.5 s) | 1 incident + resumed | ✅ |
| Unplugged 00:54:28; incident opened; app swiped away from Recents 00:54:51 (process killed); re-plugged 00:54:54 while app dead; app reopened 00:55:11 | 2nd distinct incident; resume recorded on reopen as detected late; no duplicate | ✅ `CHARGING_RESUMED` with `detected_late = 1` on the same incident |
| App force-stopped 00:55:27 while plugged; unplugged 00:55:30 while app dead; reopened 00:55:45; re-plugged 00:55:53 | Missed unplug → exactly 1 incident marked detected late, after the 5 s debounce | ✅ Incident opened 00:55:51, `detected_late = 1` |
| Notifications from the app | 0 | ✅ |

Total after both sessions: 11 incidents, none open, no duplicates.

**Real cable, restart while unplugged (2026-12-18 00:58).**
| Phone timeline | Expected | Result |
|---|---|---|
| Unplugged 00:58:01.7; incident opened 00:58:06.8 (after the 5 s debounce); app force-stopped from Settings 00:58:22 while still unplugged; reopened 00:58:30 ("monitor started: INTERRUPTED"); re-plugged 00:58:43.5 | No second incident on reopen; resume recorded on the same incident | ✅ 12 incidents total (1 new), none open; `CHARGING_RESUMED` on the same incident |

**Still pending for P0-2:** OPPO A79 5G (not needed for shed-only P0-2, but the app should be checked on it).

**Silence:** ✅ tester confirmed no sound and no vibration during the real-cable sessions (2026-12-18).
