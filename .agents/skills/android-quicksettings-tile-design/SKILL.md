---
name: android-quicksettings-tile-design
description: "Use when designing or debugging an Android Quick Settings TileService — especially long-press/expand behavior, showing live info on the tile, or a tile that goes permanently greyed-out/unresponsive, or a tile that flickers a loading/connecting placeholder over data it already has."
---

# Android Quick Settings Tile Design

## Long-press has no API
`TileService`'s entire method surface (confirmed via `javap -p` on the real API 37
`android.jar`): `onClick()`, `onTileAdded()`, `onTileRemoved()`, `onStartListening()`,
`onStopListening()`, `showDialog(Dialog)`, `startActivityAndCollapse(...)`,
`unlockAndRun(...)`. **There is no long-press callback at all.** Long-pressing a
third-party tile is a platform-level gesture handled entirely by SystemUI: by default
it opens the app's "App info" screen, or, if the app declares an activity with the
`ACTION_QS_TILE_PREFERENCES` intent filter, routes there instead. That routing:
- Always collapses the shade first (it's a real activity launch) — a native in-shade
  expand like Wi-Fi's is not achievable for third-party tiles via any public API.
- Is unreliable for tiles shown in the collapsed "QQS" row (the icon strip visible
  before the panel is fully expanded) — don't rely on it firing consistently.

**Design implication:** put the info users need most (status, battery %, mode) directly
on the tile's label/subtitle at all times, since that's the only "no gesture required"
surface available. Treat a `QS_TILE_PREFERENCES` activity as a best-effort secondary
detail screen, not the primary UX, and style it as a bottom-anchored sheet with a fast
fade transition to read as close to a native panel as an ordinary activity launch can.

## Never use STATE_UNAVAILABLE for a retriable resource
Android makes `Tile.STATE_UNAVAILABLE` tiles **non-clickable at the system level**. If
the tile's underlying resource (a Bluetooth device, a flaky connection) can drop and
needs a tap to retry, setting `STATE_UNAVAILABLE` whenever it's not connected permanently
greys out the tile the moment it drops, with no way back in except a long-press fallback
(if one even fires reliably — see above). Map "not connected but retriable" states
(disconnected/connecting/failed) to `STATE_INACTIVE` instead, so a tap can always retry.

## Don't flash a loading placeholder over cached data
When a tile backs onto a lease-counted or lazily-reconnecting resource that caches its
last-known state (e.g. last-known battery %, last-known mode) across disconnects, a
naive `updateTile()` that branches strictly on connection state — "Connected → show
data", "Connecting → show 'Connecting…' placeholder", "else → show disconnected" —
will flicker the placeholder over perfectly good cached data every time the resource's
idle-timeout closes and silently reopens (e.g. on every shade pull-down after a period
of inactivity), because the transient `Connecting`/`Disconnected` state briefly emits
before the reconnect completes.

Fix: branch on **whether cached data exists**, not just on connection state. Show the
cached value for any state where data is available (Connected, Connecting, or a clean
Disconnected) and reserve the placeholder/error text for only two real cases: no data
has ever been fetched (first-ever connection), or a genuine terminal failure the user
should know about (e.g. permission denied, device not paired). A routine sub-second
reconnect should be invisible to the user.

```kotlin
when {
    mode != null && connectionState !is ConnectionState.Failed -> {
        // Connected, or Connecting/Disconnected with cached data: show it.
        renderKnownState(mode, battery)
    }
    connectionState is ConnectionState.Connecting || connectionState is ConnectionState.Disconnected -> {
        // No cached data yet — genuinely nothing to show.
        renderPlaceholder()
    }
    else -> renderFailure(connectionState) // Failed, with a concrete reason
}
```
