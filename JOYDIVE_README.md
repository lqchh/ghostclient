# JoyDive Macro for Cobalt

Drop-in addition to the Cobalt Skyblock mod that catches dolphins with the
**Turbo Fishing Net**. Mirrors the architecture of the bundled `LushlilacMacro`
but targets a *moving entity* (the dolphin) instead of a static block, and uses
**right-click** (use-item) instead of left-click (break-block).

## What it does

For each dolphin, the macro runs this loop:

1. **SEARCH** — scan loaded entities for the nearest living dolphin (within 64
   blocks). The scan runs on a worker thread, so the queue is always pre-warmed.
2. **APPROACH** — pathfind to the dolphin using Cobalt's A* pathfinder with a
   **dynamic** `GoalEntity` goal, which re-paths automatically as the dolphin
   swims. Stuck detection (path-progress based) re-paths if the player stops
   making forward progress.
3. **TAP** — once within ~4 blocks, stop pathing, lock the rotation on the
   dolphin (so the camera stays pinned), ensure the **Turbo Fishing Net** is the
   held item, and fire **exactly one** right-click. This tags the dolphin.
4. **CHASE** — follow the dolphin wherever it goes. The dynamic goal keeps
   re-pathing to its live position.
5. **CATCH** — when the dolphin **stops moving** (displacement below ~0.05
   blocks/tick for 2 seconds), close in, lock rotation on it again, and **hold
   right-click** with the Turbo Fishing Net. Every second it briefly releases
   and re-clicks (some catch mechanics need discrete use-actions). When the
   dolphin entity **vanishes from the world while we're actively netting a
   stationary dolphin**, it's counted as **caught**.
6. **Move on** to the next dolphin immediately — zero downtime.

If the dolphin bolts mid-catch, the macro drops back to CHASE and resumes
following until it stops again.

## Failsafe — lobby swap

Three conditions trigger the `/is → wait 5s → /murk` recovery loop:

1. **No dolphins found** — `JoyDiveDolphinScanner.next()` returns null even after
   a forced refresh for 5 seconds.
2. **Lost too many dolphins** — 5 dolphins in a row despawn / go out of range
   before being caught.
3. **Pathfinder failure** — `PathExecutor` fails or the player gets stuck 5 times
   in a row.

On trigger, the macro:

- Stops the pathfinder and rotations, releases the use key.
- Invalidates the dolphin cache.
- Runs `/is`.
- Waits 5 seconds.
- Runs `/murk`.
- Waits 2 seconds for the warp to land.
- Re-enters SEARCHING.

The HUD's `State` row shows `Recovering — <reason>` during the sequence, and the
`failsafes` counter on the HUD increments on each trigger.

## Files added

```
src/main/kotlin/org/cobalt/joydive/
├── JoyDiveDolphinScanner.kt   # Async entity scan, nearest-first queue, UUID-tracked
├── JoyDiveHelpers.kt          # Pure helpers (lookAt, aimPoint, ensureNetHeld, distance)
├── JoyDiveMacro.kt            # State machine: SEARCHING→APPROACH→TAP→CHASE→CATCH→RECOVERING
├── JoyDiveHUD.kt              # Draggable HUD overlay
└── JoyDiveTickScheduler.kt    # One-shot tick-delayed callback scheduler

src/main/resources/assets/cobalt/ui/scripts/
└── joydive.svg                # Script card background (shown on the Scripts page)
```

## Files modified

```
src/main/kotlin/org/cobalt/module/ModuleManager.kt
  ↳ Added JoyDiveHUD + JoyDiveMacro to the built-in modules array
```

That's it — no other existing files were touched.

## How to use

1. **Build the mod** the same way you'd build vanilla Cobalt:
   ```bash
   ./gradlew build
   ```
   The compiled jar lands in `build/libs/`.

2. **Install** the jar into your Fabric mods folder (`.minecraft/mods/`).

3. **Put the Turbo Fishing Net in your hotbar.** Any slot is fine — the macro
   auto-selects it by name. It matches the substring `"Fishing Net"`, so it works
   with both the **Turbo Fishing Net** and a plain Fishing Net.

4. **In-game**, open the Cobalt config screen (`.cobalt` or `.cb`).

5. **Enable the HUD** — Modules page → find `JoyDiveHUD` under **Visual** →
   toggle on. Position it via `.cb hud`.

6. **Configure** the macro — open `JoyDiveMacro`'s settings (Modules page →
   click the gear) and set:
   - **Coins per Dolphin** — used for the Coins/Hr HUD stat (default 0).
   - **Stuck Threshold** — ticks of no path progress before re-pathing during
     approach (default 60 = 3 seconds).

7. **Start the macro** — Scripts page → find `JoyDiveMacro` under **Farming** →
   click the card. Click again to stop.

## How detection works

`JoyDiveDolphinScanner` reads `ClientLevel.entitiesForRendering()` (the same
snapshot the renderer iterates) on a worker thread, throttled to one scan per
500ms minimum. Any entity that `is Dolphin` and `isAlive` within a 64-block
horizontal / 24-block vertical radius is recorded.

Dolphins are tracked by **UUID**, not by entity reference — entity objects can be
re-created by the server across ticks, so the macro re-resolves the live
`Dolphin` each tick via `level.getEntity(uuid)`.

- `markCaught(uuid)` excludes a dolphin after a successful catch.
- `markTemporarilyAvoided(uuid)` sets a dolphin aside for 30s if the macro loses
  track of it (packet lag, chunk boundary). It's re-included automatically after
  the timeout so it can be retried.

## How "stopped" detection works (CHASE → CATCH)

Every CHASE tick, the macro measures the squared distance the dolphin moved
since the last tick and classifies it:

- `>= 0.5² blocks/tick` (≈ faster than sprint-swim) → **fleeing** — reset the
  stillness counter hard.
- `<= 0.06² blocks/tick` (≈ tiny jitter) → **drifting** — increment the
  stillness counter.
- in between → neither accumulate nor reset.

When the stillness counter reaches **40 ticks (2 seconds)** of continuous drift,
the dolphin is considered stopped and the macro transitions to CATCH.

## How catching works (CATCH)

1. Stop the pathfinder, lock the rotation on the dolphin's bounding-box centre
   (`Rotations.start(..., locking = true)`).
2. Wait 5 ticks (windup) for the rotation to arrive and the player's momentum to
   settle.
3. **Hold the use key** (`KeybindUtils.setKeyState(keyUse, true)`).
4. Every 20 ticks, briefly release + re-aim + re-press the use key.
5. Each tick, re-resolve the dolphin. If it has **vanished** (`getEntity` returns
   null) or died **while we're actively netting a stationary dolphin**, it's
   **caught** → release the use key, increment the counter, grab the next target.
6. If the dolphin bolts again (`movedSq >= 0.5²` after windup) → back to CHASE.
7. Safety cap: after 240 ticks (12s) with no catch, skip this dolphin and re-search.

## Visual style

The HUD follows Cobalt's `ThemeManager` — all colors come from the active theme.
Layout matches `LushlilacHUD`:

- Compact dark rounded panel (~240 UI units wide at scale 1.0)
- Header: `JoyDiveMacro` title + `● Running` / `Idle` status pill
- Big counter: total dolphins caught (e.g. `1.2k`)
- Stats row: `DOLPHINS/MIN` | `COINS/HR` | `RUNTIME`
- State row: current macro state with accent color

The script card uses an ocean-blue dolphin-jump SVG.

## Notes

- The macro detects dolphins by **entity type** (`entity is Dolphin`), so it's
  robust to Hypixel reskins — any dolphin entity counts, regardless of texture.
- It requires the **Turbo Fishing Net** (or any item whose name contains
  `"Fishing Net"`) in the hotbar. If none is found, it posts a chat warning and
  skips the tap/catch until one appears.
- The macro is a `Script` (Cobalt's single-script-at-a-time model). Starting
  another script stops this one, and vice versa.
- The HUD is a separate `RenderableModule` and can be enabled/disabled
  independently of the macro.
- All pathfinding, rotation, and stuck-detection logic is reused from Cobalt's
  existing `pathfinder` package — no duplication.
