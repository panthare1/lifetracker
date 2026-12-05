# LifeTracker

Tracks your **phone** (screen time, every app, unlocks, notifications, steps, sleep)
and your **PC** (active app time, usage sessions), syncs both to a free cloud
database, and shows everything plus detected patterns on a dashboard.

```
 Android app ──┐                          ┌── dashboard/index.html (on your PC)
               ├──►  Supabase (cloud DB) ─┤
 PC agent ─────┘                          └── (works from anywhere)
```

| Folder | What it is |
|---|---|
| `android/` | Android app (Kotlin). Built APK: `LifeTracker.apk` |
| `pc-agent/` | Windows background tracker (PowerShell, no installs needed) |
| `dashboard/` | Single-page dashboard. Open `index.html?demo` to preview with fake data |
| `supabase/schema.sql` | Database tables + security |

## 1. Create the database (5 min, free)
1. Sign up at https://supabase.com and create a new project.
2. Open **SQL Editor**, paste all of `supabase/schema.sql`, **replace
   `CHANGE-ME-to-a-long-random-secret`** with your own long random password
   (this is your *sync key*), and click **Run**.
3. In **Project Settings → API** copy the **Project URL** and the
   **publishable** (or legacy `anon`) key.

You now have 3 values: URL, publishable key, sync key. Without the sync key,
nobody can read or write your data even if they have the other two.

## 2. Phone
1. Copy `LifeTracker.apk` to the phone and install it (allow "install unknown apps"),
   or with USB debugging: `adb install LifeTracker.apk`.
2. Open it and tap **Allow** on each permission:
   - *Usage access* (screen time, apps, unlocks, notifications)
   - *Steps (Health Connect)*: allow "Steps" and, if offered, "Access data in the
     background". Samsung phones: in **Samsung Health → Settings → Health Connect**,
     make sure Samsung Health shares its data (it counts your steps)
   - *Run in background* (so syncing isn't killed by battery saver)
3. Enter URL / key / sync key, tap **Sync now**.

It then syncs automatically every ~15–30 min. The first sync uploads
the ~7 days of history Android already keeps. If the phone is offline for a while, the
next sync catches up on everything since the last successful one (up to ~7 days back);
a failed sync is retried after 5, 10, 20… minutes.

## 3. PC
1. In `pc-agent/`, copy `config.example.json` to `config.json` and fill in the 3 values.
2. Run in PowerShell: `powershell -ExecutionPolicy Bypass -File pc-agent\install.ps1`

It starts now and at every login, invisibly. It counts time only while you're
using the keyboard/mouse (2 min without input = away; video players in
`idleExemptApps` are exempt). Local data + log: `%LOCALAPPDATA%\LifeTracker`.
Data that hasn't been uploaded yet (e.g. while offline) is kept locally for up to 60 days.
After changing `tracker.ps1`, restart the agent (`uninstall.ps1` then `install.ps1`).
Stop it: `pc-agent\uninstall.ps1`.

## 4. Dashboard
Open `dashboard/index.html` in a browser → **Settings** → enter the 3 values.

## How things are measured
- **Screen time (phone)**: time the screen is on (Android screen on/off events).
- **App time**: foreground time per app, split per hour; launcher & system UI excluded.
- **Sleep**: longest screen-off stretch between 19:00 and 15:00 next day (min 3 h).
  Screen-ons under 3 minutes don't end sleep; they count as "wake-ups".
  It's an estimate: lying awake without the phone counts as sleep.
- **Steps**: read hourly from Health Connect (Samsung Health, Google Fit or a watch write
  them there; duplicates between phone and watch are removed). Up to 30 days of history
  on first sync. If the phone doesn't allow background reading, steps sync when you open the app.
- **PC time**: foreground app while you're active, plus continuous active sessions.
- **Categories** (Social, Video, Messaging, Games, Browsing, Productivity, Music & audio,
  Other): guessed on the dashboard from each app's name. Fix wrong ones with
  **Time by category → Edit categories**; your choices are saved in that browser.

## Rebuilding the app
```
cd android
set JAVA_HOME=C:\Program Files\Android\Android Studio\jbr
gradlew assembleDebug
```
Or open the `android/` folder in Android Studio.
