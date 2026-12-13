# Step status — what is applied, and the one gap

Snapshot taken 14 Nov 2026, 23:05 IST, from the working tree of
`github.com/asifahamed-ece/Aplus_Connect`.

> **Note.** This records a mid-development snapshot. The 4.x work described
> below has since been committed to `main` and the tree is past it (see
> `docs/companion/companion-status.md` for the current state). Kept as the
> historical record of the step-4 chain.

## Applied and present in this tree

| Step | Scope | Where |
|---|---|---|
| 1 | Audit of desktop + Android UI | `docs/design/01-audit.md` |
| 2 | Design system, IA, component specs | `docs/design/DESIGN.md` |
| 3 | Desktop component layer | committed (`353bd15`) |
| 3.1 | Desktop tweaks: Clipboard cleanup, destination moved to Settings, real PC name, Settings controls | committed (`353bd15`) |
| 3.2 | Desktop avatar upload | committed (`353bd15`) |
| 4 | Android component layer: tokens, `AplusTheme`, components, 4-tab glass bar, screens | committed (`16bf699`) |
| 4.1 | Floating glass bar, glass switches and slider, live data link | committed (`16bf699`) |
| 4.2 | File History screen (Android) | committed (`16bf699`) |
| 4.2.1 | `LinkSchedule` frame-clock packets, live animator-scale watching | committed (`16bf699`) |
| 4.2.2 | Desktop glass + History tab + QR toggle; Android History rebuilt from source | committed — see `STEP4.2.2.md` |

`docs/design/README.md` indexes the documents and records the corrections to the
audit.

## The gap (closed in 4.2.2): step 4.2 was not in this tree

> Step 4.2.2 rewrites the History screen in source, matching the description
> below. Building this tree no longer removes History. The original 10 step-4.2
> tests were not recovered; `FileHistoryTest` (4 tests) covers the new list rules.

Step 4.2 added a **file History screen**. Its source was never delivered here —
only the built APK. Proof by diffing class lists between the step 4.2.1 APK and
a local build:

```
present in the APK, absent from this source tree:
  ui/HistoryScreenKt        ui/HistoryUi        ui/HistoryActions
  data/FileHistory          data/SharedFileEntry
  ui/components/Segment
```

What the shipped APK does, for whoever rebuilds it:

- Files tab has a **History** button at the top right (clock icon, outlined pill).
- It opens a History page: back arrow, "Recent files shared between this phone
  and the computer. Tap one to open it.", a **Sent / Received** segmented toggle
  with counts, an **Open folder** button, and an empty state ("Nothing received
  yet" / "Files the computer sends to this phone show up here.").
- Backing store: `FileHistory` + `SharedFileEntry` (`Direction` = sent/received),
  so the list survives restarts.
- `ui/components/Segment` is the two-option segmented control used by the toggle.

## Consequences now

- **The phone runs step 4.2 + 4.2.1 + 4.2.2.** The History screen is in source
  and installed; the tree is past the step-4 chain (148 Android unit tests at
  the 1.1.5 release). The measurement-of-absence framing below is historical.

## How to verify the tree

```bash
cd companion-android
JAVA_HOME=/usr/lib/jvm/java-17-openjdk ./gradlew :app:testDebugUnitTest
```

JDK 17 is required: Gradle 8.9 / AGP 8.7.3 do not accept the system default
JDK 27.

## Next

The step-4 chain is committed; nothing further is needed here. The current
work is tracked in `docs/companion/companion-status.md`.
