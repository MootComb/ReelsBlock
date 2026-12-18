# Changelog

## 1.2.1 — 2026-12-18

### Changed

- **Facebook Reels:** replaced screen-size/placeholder heuristics with semantic
  pager detection (`FbShortsReelsTabLayoutManager`, vertical `SnapHelper`, and
  Litho root components such as `VideoHomeRootComponent` / `FbShortsViewer*`)
  so blocking works across phones, tablets, foldables, split-screen, and
  landscape layouts (verified on Facebook 590.1.0.55.111).
- **Facebook Reels:** strengthened blocking to four independent layers —
  `LinearLayoutManager` / `LayoutManager` scroll lock (`canScrollVertically`,
  `scrollVerticallyBy`, post-settle `scrollToPosition` /
  `smoothScrollToPosition`), `RecyclerView` + concrete `LithoRecyclerView`
  touch/wheel/keyboard gates, ancestor `SwipeRefreshLayout` pull-to-refresh
  barrier, and `SnapHelper` fling barrier.
- Track multiple concurrent Facebook Reels pagers independently so opening and
  closing a feed Reel (`ImmersiveActivity`) no longer disarms the Reels tab.

### Fixed

- Allow horizontal-dominant swipes (tab switching, seekbar scrubbing) to pass
  through cleanly on Facebook Reels while keeping vertical paging locked.
- Fall back to the target view's `Context` when posting the feedback toast if
  `Application` creation was not captured before injection.

## 1.2.0 — 2026-11-09

### Added

- Support for Morphe-patched YouTube (`app.morphe.android.youtube`) and
  YouTube Music (`app.morphe.android.apps.youtube.music`). The patched builds
  keep the stock reel pager class names, so they use the same Shorts / Samples
  hooks as the stock apps.
- Both Morphe packages are included in the module's fixed scope.

### Changed

- Removed the redundant `SUMMARY` file.

## 1.1.0 — 2026-11-08

### Added

- Shorts/Reels URL blocking in Firefox for Android (GeckoView).
- Shorts/Reels URL blocking in the 1DM / 1DM+ built-in browser.

## 1.0.1 — 2026-11-08

### Changed

- README and in-app about page now point at the module repository.

## 1.0.0 — 2026-11-04

- First release: blocks swiping to the next short video in YouTube Shorts,
  YouTube Music Samples, Instagram Reels and Facebook Reels, plus Shorts/Reels
  URL blocking in Chromium-based browsers.
