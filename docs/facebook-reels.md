# Facebook Reels — implementation notes

Status: **implemented and verified across Facebook builds** for both the
**Reels tab** and **reels/videos opened from the feed** (`ImmersiveActivity`):

| Build | Note |
|---|---|
| **538.0.0.53.70** | ~1 year old; pager id `0x7f0a2307`, class `X.2tg` |
| **585.0.0.47.54** | original implementation target; pager id `0x7f0a2306`, class `X.038A` (ids recorded for reference only — the gate does not use them) |
| **587.0.0.0.29** | newer build; same structure |
| **590.1.0.55.111** | static DEX audit on-device; verified `LinearLayoutManager`, `FbShortsReelsTabLayoutManager`, `LithoView.getRootComponent()`, `Component.getSimpleName()`, `SwipeRefreshLayout`, and `RecyclerView` `mLayout` / `OnFlingListener` anchors |

The ID and obfuscated `X.*` class names differ across builds; the gate does not
rely on either.

## What Facebook does to AndroidX (and what survives Redex)

Facebook rewrites the app with Redex. In the shipped APK:

- `androidx.recyclerview.widget.RecyclerView` still exists, and framework
  overrides (`onAttachedToWindow`, `onMeasure`, `onLayout`,
  `onDetachedFromWindow`, `onInterceptTouchEvent`, `onTouchEvent`,
  `onGenericMotionEvent`, `dispatchKeyEvent`, `scrollBy`, `scrollTo`) keep
  their names, while `RecyclerView`'s own paging helpers (`fling`,
  `smoothScrollBy`, `scrollToPosition`, `setLayoutManager`, …) are renamed to
  `A0l`, `A12`, `A13`, `A1H`, etc.
- **Crucially, `RecyclerView`'s `mLayout` field AND `LinearLayoutManager` /
  `LayoutManager`'s scroll methods survive un-obfuscated:**
  - `LinearLayoutManager.mOrientation` (`1 = VERTICAL`, `0 = HORIZONTAL`)
  - `canScrollVertically()`, `canScrollHorizontally()`
  - `scrollVerticallyBy(int, Recycler, State)`
  - `scrollToPosition(int)`, `scrollToPositionWithOffset(int, int)`
  - `smoothScrollToPosition(RecyclerView, State, int)`
  - Every `RecyclerView` scroll path (`onInterceptTouchEvent`, `onTouchEvent`,
    `fling`, `smoothScrollBy`, `scrollBy`, `scrollStep`, `onGenericMotionEvent`,
    `dispatchKeyEvent`, `focusSearch`, and `PagerSnapHelper.findTargetSnapPosition`)
    delegates to these un-obfuscated `LayoutManager` methods.
- **Reels-specific non-obfuscated anchors also survive:**
  - `com.facebook.video.watch.fragment.discover.unifiedplayer.FbShortsReelsTabLayoutManager`
    (subclass of `LinearLayoutManager` used by Facebook's Unified Video / Reels
    Player)
  - `com.facebook.litho.LithoView.getRootComponent()` → `Component.getSimpleName()`,
    which returns the real component name string (`"VideoHomeRootComponent"`,
    `"FbShortsViewerOverlayComponent"`, etc.)
  - `androidx.swiperefreshlayout.widget.SwipeRefreshLayout` (Litho's
    `SectionsRecyclerView` subclasses it, keeping `onInterceptTouchEvent`,
    `onTouchEvent`, and `onStartNestedScroll`)
- `RecyclerView`'s `mOnFlingListener` (`SnapHelper`) field is obfuscated (e.g.
  `A0H` of type `X.0coF` on 590.1.0.55.111), but it is the **unique** instance
  field on `RecyclerView` whose type is an abstract non-interface class
  extending `Object` with a single `(int, int) -> boolean` method (`onFling`).
- Resource names are stripped (`getResourceEntryName()` returns
  `(name removed)`), so no resource id is used anywhere.

## Verified layouts

- Main shell activity: `com.facebook.katana.activity.FbMainTabActivity`
  (`dumpsys window` misleadingly reports `LoginActivity` as resumed).
- Reels tab and feed-opened reels (`ImmersiveActivity`) both render through
  Facebook's Unified Player (`VideoHomeRootComponent`), which mounts an
  outermost vertical `RecyclerView` inside a `LithoView` chain (wrapped by a
  `SwipeRefreshLayout` subclass) with:
  - a vertical `LinearLayoutManager` (typically `FbShortsReelsTabLayoutManager`,
    or an obfuscated `LinearLayoutManager` subclass depending on GK flags), and
  - an attached `SnapHelper` / `PagerSnapHelper` (`mOnFlingListener != null`).
- Non-Reels surfaces fail the semantic checks cleanly:
  - **Home feed, Profile feed, Groups, Comments, Notifications, Marketplace:**
    regular scrolling feeds with `mOnFlingListener == null` (no `SnapHelper`)
    and non-Reels `LayoutManager` — fast-path rejected after two field reads.
  - **Non-snapping Watch scrolling feed** (if shown inside
    `VideoHomeRootComponent`): configures `SNAP_NONE` (`mOnFlingListener == null`).
  - **Stories, photo carousels, feed Reels tray (`ShowcaseFbShortsMainComponent`):**
    horizontal (`mOrientation == HORIZONTAL`) and/or nested inside the feed
    `RecyclerView`.
  - **Full-screen photo viewer:** no vertical `SnapHelper` and not under a
    Reels `LithoView` / `FbShortsReelsTabLayoutManager`.

## Identification (semantic, screen-size-independent)

`fbLooksLikeReelPager(view)` uses **zero screen-size checks, zero root-height
ratios, and zero hardcoded pixel thresholds**, so it works identically across
phones, tablets, foldables, split-screen, multi-window, landscape, and any DPI.

A `RecyclerView` matches when **all** of these hold:

1. Its `LayoutManager` (`mLayout`, or unique field of type
   `LinearLayoutManager.superclass`) is **vertical** (`mOrientation == 1`, or
   `canScrollVertically() && !canScrollHorizontally()`),
2. It is an **outermost** `RecyclerView` (no `RecyclerView` ancestor, excluding
   inner lists/carousels inside feed posts),
3. At least one of these strong semantic signals holds:
   - **Tier 1 — Explicit Reels LayoutManager:** `lm.javaClass.name` contains
     `FbShorts`, `ReelsTab`, or `ReelsViewer` (e.g.
     `FbShortsReelsTabLayoutManager`). Matches immediately on attach, even
     before layout.
   - **Tier 2 — Vertical snapping pager in Reels/Unified Player Litho surface:**
     `hasSnapHelper(view)` (`mOnFlingListener != null`) **and** inside a
     `LithoView` whose ancestor root component (`getRootComponent().getSimpleName()`)
     matches `VideoHomeRoot`, `FbShorts`, `Reels`, `UnifiedPlayer`, or `Warion`,
     **or** whose child `LithoView` matches `FbShortsViewer`, `ReelsViewer`, or
     `Warion`.
   - **Tier 3 — Version-drift fallback:** `hasSnapHelper(view)` **and** under a
     `LithoView` **and** at least one child fills the pager's own viewport
     (`child.height` in `75%..100%` of `view.height`, full width). Note that
     even this fallback compares children only to their own `RecyclerView`,
     never to the screen/root view.

Detection runs on `onAttachedToWindow`, `onLayout`, and `ACTION_DOWN` (as a
fallback).

## Four-layer blocking

Multiple concurrent Reels pagers (e.g. the Reels tab kept alive in
`FbMainTabActivity`'s `ViewPager` while a feed-opened Reel runs in
`ImmersiveActivity`) are tracked independently via `WeakReference` entries so
closing one never disarms another.

| Layer | Hooked surface | Effect on tracked Reels pager |
|---|---|---|
| **1. LayoutManager engine lock** | `LinearLayoutManager` + dynamic subclass overrides (`canScrollVertically`, `scrollVerticallyBy`, `smoothScrollToPosition`, `scrollToPosition`, `scrollToPositionWithOffset`) | `canScrollVertically()` → `false` outside `onMeasure`/`onLayout` (blocks touch drag, fling, smoothScroll, snap, wheel, keyboard, focusSearch while keeping child measurement 100% stock); `scrollVerticallyBy()` → `0` (zero pixels can scroll by any path); programmatic jumps (`scrollToPosition*` / `smoothScrollToPosition`) blocked after initial reel settles (600 ms after first content layout or on first user touch, so tapping Reel #N in a profile grid still opens Reel #N) |
| **2. RecyclerView touch / scroll / input gate** | `onInterceptTouchEvent`, `onTouchEvent`, `scrollBy`, `scrollTo`, `onGenericMotionEvent`, `dispatchKeyEvent` | Swallows vertical-dominant drags (`dy > touchSlop && dy >= dx`), shows the toast once per visit, calls `parent.requestDisallowInterceptTouchEvent(true)`, and cancels the original gesture. Taps (like, comment, pause, share) and horizontal swipes (seekbar scrubbing, tab switching) pass through cleanly. Blocks wheel/trackpad and D-pad/PageUp/PageDown/Space paging while keeping Back and volume keys working |
| **3. Pull-to-refresh barrier** | `SwipeRefreshLayout` (`onInterceptTouchEvent`, `onTouchEvent`, `onStartNestedScroll`) | Refused **only** on the `SwipeRefreshLayout` ancestor of a tracked Reels pager — stops downward pull-to-refresh from cycling to a new Reel while leaving Home/Profile/Groups pull-to-refresh untouched |
| **4. SnapHelper fling barrier** | Attached `OnFlingListener` (`(int, int) -> boolean` resolved structurally) | Returns `true` (consumed) so no snap fling can initiate |

### Session / toast semantics

- Each tracked Reels pager keeps its own per-visit state (`toastShown`, gesture
  tracking, settle timestamp, linked `LayoutManager`, `OnFlingListener`, and
  `SwipeRefreshLayout` ancestor).
- Detaching a pager removes only that pager's entry.
- Touching another `RecyclerView` outside all tracked pagers (Home feed,
  profile, friends, …) resets `toastShown` on tracked pagers so returning to
  the Reels tab counts as a new visit for the once-per-visit toast.

## Files

- Hook code: `app/src/main/java/io/github/sfsakhawat999/reelsblock/xposed/ReelsBlockHook.kt`
  (`installFacebookHooks`, `fbResolveReflectionAnchors`,
  `fbInstallLayoutManagerHooks`, `fbInstallSwipeRefreshHooks`, `fbGateTouch`,
  `fbLooksLikeReelPager`).
- Scope: `app/src/main/resources/META-INF/xposed/scope.list` includes
  `com.facebook.katana`.

## Diagnostics

```bash
adb logcat -s ReelsBlock
```

- `ReelsBlock: active in com.facebook.katana` — module injected and running.
- `... not found (version drift)` — anchor changed; check which reflection
  anchor failed to resolve.
- No toast and free scrolling usually means the Reels pager failed the semantic
  check (or the module is not injected at all).

### After reinstalling Facebook

Uninstalling/reinstalling Facebook assigns a **new UID**. Vector's running
daemon can keep the old UID→scope cache, so it hands the new process the
injection binder but never loads the module (no `active in ...` line). Fix:
toggle ReelsBlock off/on in the manager, or reboot.

```bash
# CLI equivalent (root)
su -c "/data/adb/lspd/cli modules disable io.github.sfsakhawat999.reelsblock"
su -c "/data/adb/lspd/cli modules enable io.github.sfsakhawat999.reelsblock"
```

## Known gaps

- Because identification no longer uses screen-size or pixel-height checks,
  tablets, foldables, split-screen, and landscape layouts work as long as
  Facebook renders Reels in a vertical `RecyclerView` with a Reels
  `LayoutManager` or `SnapHelper`.
- Future builds that replace `RecyclerView` with a completely different paging
  widget (e.g. a custom `ViewGroup`) would need a re-probe.

No resource id or obfuscated `X.*` class name is used anywhere in the Facebook
gate.

## Re-probing checklist

When a version changes or a new player needs an anchor:

1. Pull Facebook's `base.apk` and inspect `androidx.recyclerview.widget.RecyclerView`,
   `androidx.recyclerview.widget.LinearLayoutManager`, `com.facebook.litho.LithoView`,
   and `androidx.swiperefreshlayout.widget.SwipeRefreshLayout` with `dexdump`,
   or install a temporary probe build that logs `mLayout` class name,
   `mOnFlingListener`, ancestor/child `LithoView.getRootComponent().getSimpleName()`,
   and orientation on `RecyclerView.onAttachedToWindow` / `onLayout`.
2. Ask the user to open the target player and swipe once (do not script UI
   actions on the device).
3. `adb logcat -d -s ReelsBlock` and compare with the anchors above.
4. Update `fbLooksLikeReelPager` / `fbResolveReflectionAnchors` and retest.
