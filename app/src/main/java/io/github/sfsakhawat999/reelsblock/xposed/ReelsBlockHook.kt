package io.github.sfsakhawat999.reelsblock.xposed

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.webkit.WebView
import android.widget.Toast
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Executable
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.LinkedHashSet

/**
 * ReelsBlock — allow exactly ONE Short/Reel per visit, then freeze the
 * vertical pager until the user leaves the player screen.
 *
 * Headless module: blocking and the feedback toast are always ON; the app
 * is not visible in the launcher. Module metadata lives in META-INF/xposed.
 *
 * Targets (verified live on-device):
 *
 *  YouTube 21.42.243 / YouTube Music 9.41.53 / Android 16:
 *    Shorts (YouTube) and Samples (YT Music) pager =
 *      com.google.android.libraries.youtube.reel.internal.pager.ReelRecyclerView
 *      (id "reel_recycler", child of androidx.swiperefreshlayout.SwipeRefreshLayout
 *       "reel_watch_refresher", inside Shell$HomeActivity / MusicActivity).
 *    Morphe-patched builds (app.morphe.android.youtube and
 *      app.morphe.android.apps.youtube.music) ship the identical pager and class
 *      names, so they use the same hooks.
 *
 *  Instagram (single-activity app; everything obfuscated EXCEPT androidx):
 *    Reels player =
 *      androidx.viewpager2.widget.ViewPager2  with id "clips_viewer_view_pager"
 *      under instagram.features.clips.viewer.ui.ClipsSwipeRefreshLayout.
 *      IG renames its own classes every build, so we anchor ONLY on the stable
 *      androidx names + the resource id, and register the pager lazily.
 *
 *  Facebook 538.0.0.53.70 / 585.0.0.47.54 / 587.0.0.0.29 / 590.1.0.55.111
 *  (Redex renames RecyclerView's non-framework methods and shifts resource ids
 *  between builds, while LinearLayoutManager, SwipeRefreshLayout, and Litho's
 *  Component.getSimpleName() survive):
 *    Reels player = an outermost vertical RecyclerView identified semantically
 *    (zero screen-size or pixel-height checks):
 *      - explicit Reels LayoutManager (FbShortsReelsTabLayoutManager), OR
 *      - vertical snapping pager (non-null OnFlingListener / SnapHelper) inside
 *        a LithoView whose root/child component is VideoHomeRootComponent /
 *        FbShortsViewer / Reels / UnifiedPlayer / Warion (with a pager-relative
 *        child-fill fallback if Litho names are ever stripped).
 *    Blocking operates at four independent layers:
 *      1. LinearLayoutManager / LayoutManager (canScrollVertically,
 *         scrollVerticallyBy, smoothScrollToPosition, scrollToPosition,
 *         scrollToPositionWithOffset — all un-obfuscated),
 *      2. RecyclerView touch/scroll/key/motion gates (vertical-dominant swipe
 *         swallow with toast; horizontal swipes and taps pass through),
 *      3. SwipeRefreshLayout ancestor barrier (no pull-to-refresh cycle),
 *      4. OnFlingListener / SnapHelper fling barrier.
 *    Multiple concurrent Reels pagers (e.g. Reels tab + feed-opened
 *    ImmersiveActivity) are tracked independently.
 *
 *  Chromium browsers (com.android.chrome, com.brave.browser,
 *    com.microsoft.emmx, …) — browser support at the URL layer:
 *    a web page is not a pager we control, so there is no freeze rule here.
 *    Instead the tab delegate's URL-update callback is hooked, TabImpl.getUrl
 *    is watched for SPA pushState changes, and a 2 s poller re-checks every
 *    seen tab; the offender is simply NAVIGATED to a self-contained blocked
 *    data: page (no script runs on the target site, so Trusted Types /
 *    CSP — youtube.com — cannot refuse it; anchor discovery adapted from
 *    ChromeXt, JingMatrix, GPL-3.0). YouTube Shorts are treated exactly
 *    like reels: a hard block, no redirect.
 *
 *  1DM / 1DM+ (idm.internet.download.manager[.plus]) — WebView browser:
 *    both bundle Lightning Browser, whose WebViewClient
 *    (acr.browser.lightning.view.LightningWebClient) reports every
 *    main-frame navigation. A blocked URL gets a full-screen overlay
 *    painted into the current document (CSP/Trusted-Types safe), and a
 *    2 s getUrl() poller catches History-API changes.
 *
 *  Firefox (org.mozilla.firefox / _beta / fenix) — GeckoView engine:
 *    Fenix installs its navigation/progress listeners through the public
 *    GeckoView SDK (GeckoSession.setNavigationDelegate /
 *    setProgressDelegate). The module wraps those listeners in proxies, so
 *    every main-frame load (+ redirect) is denied before the reel document
 *    commits, History-API (SPA) URL changes are caught on
 *    onLocationChange, and a self-contained blocked page is loaded in its
 *    place. No Gecko internals or Fenix class names are relied on.
 *
 * Enforcement (interceptor style — blocked = do not chain.proceed()):
 *   - Session = player attached → armed; detached → disarmed.
 *   - While armed, for the tracked pager (and its inner RecyclerView):
 *       onInterceptTouchEvent / onTouchEvent → false (human swipes die)
 *       setCurrentItem / scrollToPosition / smoothScrollToPosition → skipped
 *       SwipeRefresh-like parent → cannot intercept (no pull cycle)
 *   - Taps (like/comment/pause) still work: children receive touches normally;
 *     only the pager's own paging machinery is refused.
 */
class ReelsBlockHook : XposedModule() {

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        val target = Engine.targetFor(param.packageName) ?: return
        // Main process only.
        if (!param.isFirstPackage) return
        Engine.bootstrap(
            module = this,
            classLoader = param.classLoader,
            target = target,
        )
    }
}

/** Sentinel: the wrapped Firefox delegate call is not ours, forward it. */
private val GECKO_FORWARD = Any()

/**
 * Forwards a wrapped GeckoView delegate call to Firefox's real listener
 * unless the module handled it (a blocked reel URL).
 */
private class GeckoDelegateHandler(
    private val delegate: Any,
) : InvocationHandler {
    override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? {
        return try {
            val decision = Engine.geckoDelegateCall(method.name, args)
            if (decision !== GECKO_FORWARD) {
                decision
            } else {
                method.invoke(delegate, *(args ?: emptyArray<Any?>()))
            }
        } catch (t: Throwable) {
            Engine.log("ReelsBlock: Firefox delegate forward failed: $t")
            null
        }
    }
}

/**
 * Callback adapter for the libxposed interceptor model: one Kotlin class per
 * hook with a simple (Chain) -> Any? body.
 */
private class GateInterceptor(
    private val body: (XposedInterface.Chain) -> Any?,
) : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        try {
            return body(chain)
        } catch (t: Throwable) {
            Engine.log("ReelsBlock: intercept error: $t")
            return try {
                chain.proceed()
            } catch (t2: Throwable) {
                null
            }
        }
    }
}

internal object Engine {

    const val YOUTUBE_PACKAGE = "com.google.android.youtube"
    const val YOUTUBE_MUSIC_PACKAGE = "com.google.android.apps.youtube.music"

    /**
     * Morphe-patched builds. The patch changes only the package name and
     * launcher label; the reel pager and everything around it keep the
     * stock YouTube class names, so the same hooks apply unchanged.
     */
    const val MORPHE_YOUTUBE_PACKAGE = "app.morphe.android.youtube"
    const val MORPHE_YOUTUBE_MUSIC_PACKAGE = "app.morphe.android.apps.youtube.music"

    val YOUTUBE_PACKAGES = setOf(YOUTUBE_PACKAGE, MORPHE_YOUTUBE_PACKAGE)
    val YOUTUBE_MUSIC_PACKAGES = setOf(YOUTUBE_MUSIC_PACKAGE, MORPHE_YOUTUBE_MUSIC_PACKAGE)

    const val INSTAGRAM_PACKAGE = "com.instagram.android"
    const val FACEBOOK_PACKAGE = "com.facebook.katana"

    /** 1DM (free) and 1DM+ — both ship the Lightning Browser WebView engine. */
    const val IDM_PACKAGE = "idm.internet.download.manager"
    const val IDM_PLUS_PACKAGE = "idm.internet.download.manager.plus"

    /**
     * Firefox for Android (all release channels). Fenix is not a Chromium
     * fork and not a WebView shell: it renders through GeckoView, whose
     * public Java SDK (GeckoSession delegates) is the hook surface.
     */
    const val FIREFOX_PACKAGE = "org.mozilla.firefox"
    const val FIREFOX_BETA_PACKAGE = "org.mozilla.firefox_beta"
    const val FIREFOX_NIGHTLY_PACKAGE = "org.mozilla.fenix"
    const val FIREFOX_NIGHTLY_CHANNEL_PACKAGE = "org.mozilla.firefox_nightly"
    const val FIREFOX_FOCUS_PACKAGE = "org.mozilla.focus"
    const val FIREFOX_FOCUS_BETA_PACKAGE = "org.mozilla.focus.beta"
    const val FIREFOX_FOCUS_NIGHTLY_PACKAGE = "org.mozilla.focus.nightly"
    const val FIREFOX_KLAR_PACKAGE = "org.mozilla.klar"
    const val FIREFOX_KLAR_BETA_PACKAGE = "org.mozilla.klar.beta"
    const val FIREFOX_KLAR_NIGHTLY_PACKAGE = "org.mozilla.klar.nightly"
    const val FIREFOX_REFERENCE_PACKAGE = "org.mozilla.reference.browser"
    const val FIREFOX_TV_PACKAGE = "org.mozilla.tv.firefox"
    const val FIREFOX_FOCUS_TV_PACKAGE = "org.mozilla.focus.tv"

    /**
     * Chromium-based browsers that keep the engine Java layer the browser
     * hooks target. Heavily modified forks (Opera, Samsung Internet, Yandex,
     * Aloha) rename or hide it, so they are not in scope. Anything else
     * (Firefox, WebView shells) lacks it entirely.
     */
    val CHROMIUM_PACKAGES = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "com.brave.browser",
        "com.microsoft.emmx",
        "com.vivaldi.browser",
        "com.kiwibrowser.browser",
        "com.ecosia.android",
        "org.chromium.chrome",
        "com.chromium.browser",
        "org.cromite.cromite",
        "org.bromite.bromite",
        "com.android.chrome.beta",
        "com.android.chrome.dev",
        "com.android.chrome.canary",
        "com.google.android.apps.chrome",
        "com.opera.browser",
        "com.opera.browser.beta",
        "com.sec.android.app.sbrowser",
        "com.sec.android.app.sbrowser.beta",
        "com.yandex.browser",
        "com.yandex.browser.beta",
        "com.boatbrowser.free",
        "com.boat.browser",
        "com.quark.browser",
        "com.aloha.browser",
        "com.uc.browser.en",
        "com.uc.browser",
    )

    /**
     * WebView-based browsers with a different hook surface than Chromium.
     * 1DM and 1DM+ bundle Lightning Browser
     * (acr.browser.lightning.view.LightningWebClient), which installs an
     * ordinary android.webkit.WebViewClient, so the module watches
     * WebViewClient navigations instead of Chromium's tab delegate.
     */
    val WEBVIEW_BROWSER_PACKAGES = setOf(
        IDM_PACKAGE,
        IDM_PLUS_PACKAGE,
        "com.duckduckgo.mobile.android",
        "com.kgb.browser",
        "com.kgb.browser.pro",
        "com.ksmobile.cb",
        "com.apusapps.browser",
        "com.browser.browser",
        "com.browser.intl",
        "com.jaistudio.browser",
        "mobi.mgeek.TunnyBrowser",
        "com.puffin.browser",
        "com.cloudmosa.puffinFree",
        "com.opera.mini.native",
        "com.qihoo.browser",
        "com.qihoo.contents",
        "com.tencent.mtt",
        "com.tencent.mtt.intl",
    )

    /** Firefox channels — GeckoView engine, hooked through the GeckoSession SDK. */
    val FIREFOX_PACKAGES = setOf(
        FIREFOX_PACKAGE,
        FIREFOX_BETA_PACKAGE,
        FIREFOX_NIGHTLY_PACKAGE,
        FIREFOX_NIGHTLY_CHANNEL_PACKAGE,
        FIREFOX_FOCUS_PACKAGE,
        FIREFOX_FOCUS_BETA_PACKAGE,
        FIREFOX_FOCUS_NIGHTLY_PACKAGE,
        FIREFOX_KLAR_PACKAGE,
        FIREFOX_KLAR_BETA_PACKAGE,
        FIREFOX_KLAR_NIGHTLY_PACKAGE,
        FIREFOX_REFERENCE_PACKAGE,
        FIREFOX_TV_PACKAGE,
        FIREFOX_FOCUS_TV_PACKAGE,

        "org.mozilla.fenix.nightly",
        "org.mozilla.reference.browser.nightly",
    )

    // -------- target model --------

    enum class TargetType {
        YOUTUBE,
        YOUTUBE_MUSIC,
        INSTAGRAM,
        FACEBOOK,
        BROWSER,
        WEBVIEW_BROWSER,
        FIREFOX,
    }

    class Target(
        val type: TargetType,
        val packageName: String,
        val toastText: String,
    )

    fun targetFor(packageName: String): Target? = when (packageName) {
        in YOUTUBE_PACKAGES -> Target(TargetType.YOUTUBE, packageName,
            "That's your Short for now. Press back to leave.")
        in YOUTUBE_MUSIC_PACKAGES -> Target(TargetType.YOUTUBE_MUSIC, packageName,
            "That's your Sample for now. Press back to leave.")
        INSTAGRAM_PACKAGE -> Target(TargetType.INSTAGRAM, packageName,
            "That's your Reel for now. Press back to leave.")
        FACEBOOK_PACKAGE -> Target(TargetType.FACEBOOK, packageName,
            "That's your Reel for now. Press back to leave.")
        // The blocked page itself is the feedback; no toast for the browser.
        in CHROMIUM_PACKAGES -> Target(TargetType.BROWSER, packageName, "")
        in WEBVIEW_BROWSER_PACKAGES -> Target(TargetType.WEBVIEW_BROWSER, packageName, "")
        in FIREFOX_PACKAGES -> Target(TargetType.FIREFOX, packageName, "")
        else -> null
    }

    // -------- immutable behavior flags (headless module) --------

    private const val TAG = "ReelsBlock"

    /** Master blocking switch — always on by design. */
    private const val BLOCKING_ENABLED = true

    /** Gentle toast when a blocked swipe is attempted — always on by design. */
    private val SHOW_TOAST = true

    // -------- per-process framework access + session state --------

    private var xposed: XposedInterface? = null

    @Volatile private var shortsSessionActive = false
    private var trackedPager: WeakReference<Any>? = null
    private var trackedInner: WeakReference<Any>? = null

    @Volatile private var blockToastShownThisSession = false
    @Volatile private var appContext: Context? = null

    fun currentAppContext(): Context? = appContext

    private val mainHandler = Handler(Looper.getMainLooper())

    /** True when this particular call must be refused. */
    private fun blockedFor(instance: Any?): Boolean =
        BLOCKING_ENABLED && shortsSessionActive && instance != null &&
            (trackedPager?.get() === instance || trackedInner?.get() === instance)

    private fun beginSession(pager: Any, includeInner: Boolean = true) {
        trackedPager = WeakReference(pager)
        trackedInner = if (!includeInner) {
            null
        } else {
            (pager as? android.view.ViewGroup)?.let { vg ->
                (0 until vg.childCount)
                    .asSequence()
                    .map(vg::getChildAt)
                    .firstOrNull()
                    ?.takeIf { it is android.view.ViewGroup }
                    ?.let { WeakReference<Any>(it) }
            }
        }
        shortsSessionActive = true
        blockToastShownThisSession = false
    }

    private fun endSession() {
        if (!shortsSessionActive) return
        shortsSessionActive = false
        trackedPager = null
        trackedInner = null
    }

    private fun onBlockedAttempt(target: Target, fallbackContext: Context? = null) {
        if (!SHOW_TOAST || blockToastShownThisSession) return
        blockToastShownThisSession = true
        postBlockedToast(target, fallbackContext)
    }

    private fun postBlockedToast(target: Target, fallbackContext: Context? = null) {
        val ctx = appContext ?: fallbackContext?.applicationContext ?: fallbackContext
        if (ctx == null) {
            log("ReelsBlock: toast skipped (no context)")
            return
        }
        if (appContext == null) {
            appContext = ctx.applicationContext ?: ctx
        }
        mainHandler.post {
            runCatching {
                Toast.makeText(ctx, target.toastText, Toast.LENGTH_SHORT).show()
            }.onFailure { log("ReelsBlock: toast failed: ${it.message}") }
        }
    }

    /** Single log channel (logcat: `adb logcat -s ReelsBlock`) — warnings/errors only. */
    fun log(message: String) {
        try {
            Log.w(TAG, message)
        } catch (_: Throwable) {
        }
    }

    // -------- bootstrap --------

    fun bootstrap(
        module: XposedModule,
        classLoader: ClassLoader,
        target: Target,
    ) {
        xposed = module
        log("ReelsBlock: active in ${target.packageName}")

        runCatching { hookApplicationCreation(classLoader) }
            .onFailure { log("ReelsBlock: application hook failed: $it") }

        when (target.type) {
            TargetType.YOUTUBE, TargetType.YOUTUBE_MUSIC ->
                runCatching { installYoutubeHooks(classLoader, target) }
                    .onFailure { log("ReelsBlock: youtube hooks failed: $it") }
            TargetType.INSTAGRAM -> runCatching { installInstagramHooks(classLoader, target) }
                .onFailure { log("ReelsBlock: instagram hooks failed: $it") }
            TargetType.FACEBOOK -> runCatching { installFacebookHooks(classLoader, target) }
                .onFailure { log("ReelsBlock: facebook hooks failed: $it") }
            TargetType.BROWSER -> runCatching { installBrowserHooks(classLoader, target) }
                .onFailure { log("ReelsBlock: browser hooks failed: $it") }
            TargetType.WEBVIEW_BROWSER ->
                runCatching { installWebViewBrowserHooks(classLoader, target) }
                    .onFailure { log("ReelsBlock: WebView browser hooks failed: $it") }
            TargetType.FIREFOX ->
                runCatching { installFirefoxHooks(classLoader, target) }
                    .onFailure { log("ReelsBlock: Firefox hooks failed: $it") }
        }
    }

    /** Capture the application context (needed for the feedback toast). */
    private fun hookApplicationCreation(classLoader: ClassLoader) {
        val instrumentationClass = Class.forName("android.app.Instrumentation", false, classLoader)
        val method = findDeclaredUpward(instrumentationClass, "callApplicationOnCreate", 1)
            ?: throw IllegalArgumentException("Instrumentation.callApplicationOnCreate not found")

        hookMethod(method, GateInterceptor { chain ->
            val result = chain.proceed()
            val app = chain.getArg(0) as? Application
            if (app != null && appContext == null) {
                appContext = app
                runCatching { CssFilterEngine.load(app) }
                    .onFailure { log("ReelsBlock: css filter load failed: $it") }
            }
            result
        })
    }

    // =====================================================================
    // YouTube — explicit, name-anchored hooks (unchanged from v0.2)
    // =====================================================================

    private const val YT_REEL_PAGER_CLASS =
        "com.google.android.libraries.youtube.reel.internal.pager.ReelRecyclerView"
    private const val YT_RECYCLER_VIEW_CLASS = "androidx.recyclerview.widget.RecyclerView"
    private const val YT_SWIPE_REFRESH_LAYOUT_CLASS =
        "androidx.swiperefreshlayout.widget.SwipeRefreshLayout"
    private fun installYoutubeHooks(classLoader: ClassLoader, target: Target) {
        val pagerClass = runCatching { Class.forName(YT_REEL_PAGER_CLASS, false, classLoader) }
            .onFailure { log("ReelsBlock: ReelRecyclerView not found in this build: ${it.message}") }
            .getOrNull() ?: return

        ytHookSessionLifecycle(pagerClass)
        ytSetupGate(pagerClass, target, "onInterceptTouchEvent", 1, blockValue = false, toast = true)
        ytSetupGate(pagerClass, target, "onTouchEvent", 1, blockValue = false, toast = true)
        ytSetupGate(pagerClass, target, "fling", 2, blockValue = false, toast = false)
        ytSetupGate(pagerClass, target, "scrollToPosition", 1, blockValue = null, toast = false)
        ytSetupGate(pagerClass, target, "smoothScrollToPosition", 1, blockValue = null, toast = false)
        ytHookRefreshBarrier(classLoader)
    }

    /** attach → arm session, detach → disarm. */
    private fun ytHookSessionLifecycle(pagerClass: Class<*>) {
        hookMethodAtOn(pagerClass, "onAttachedToWindow", 0) { m ->
            hookAfter(m, pagerClass.name) { beginSession(it) }
        }
        hookMethodAtOn(pagerClass, "onDetachedFromWindow", 0) { m ->
            hookAfter(m, pagerClass.name) { endSession() }
        }
    }

    private inline fun hookAfter(
        m: Method,
        pagerClassName: String,
        crossinline action: (Any) -> Unit,
    ) {
        hookMethod(m, GateInterceptor { chain ->
            val result = chain.proceed()
            val v = chain.thisObject
            if (v != null && v.javaClass.name == pagerClassName) action(v)
            result
        })
    }

    /**
     * Hook [name] resolved from the pager class (walking up), plus the
     * RecyclerView base implementation when it is a different Method.
     * Interceptors no-op unless inside an armed session and the call
     * targets the tracked pager instance.
     */
    private fun ytSetupGate(
        pagerClass: Class<*>,
        target: Target,
        name: String,
        paramCount: Int,
        blockValue: Any?,
        toast: Boolean,
    ) {
        val methods = LinkedHashSet<Method>()
        findDeclaredUpward(pagerClass, name, paramCount)?.let { methods.add(it) }
        resolveBaseClass(pagerClass)?.let { base ->
            findDeclaredUpward(base, name, paramCount)?.let { methods.add(it) }
        }
        if (methods.isEmpty()) {
            log("ReelsBlock: '$name' not found (version drift)")
            return
        }
        for (m in methods) {
            val isBase = m.declaringClass.name != pagerClass.name
            hookMethod(m, GateInterceptor { chain ->
                val unrelated = isBase && chain.thisObject?.javaClass?.name != pagerClass.name
                if (blockedFor(chain.thisObject) && !unrelated) {
                    if (toast) {
                        onBlockedAttempt(target, (chain.thisObject as? android.view.View)?.context)
                    }
                    blockValue
                } else {
                    chain.proceed()
                }
            })
        }
    }

    private fun resolveBaseClass(pagerClass: Class<*>): Class<*>? {
        var c = pagerClass.superclass
        while (c != null) {
            if (c.name == YT_RECYCLER_VIEW_CLASS) return c
            c = c.superclass
        }
        return null
    }

    /** The shorts SwipeRefreshLayout wrapper must not catch refused swipes. */
    private fun ytHookRefreshBarrier(classLoader: ClassLoader) {
        val srl = runCatching { Class.forName(YT_SWIPE_REFRESH_LAYOUT_CLASS, false, classLoader) }
            .onFailure { log("ReelsBlock: SwipeRefreshLayout missing: ${it.message}") }
            .getOrNull() ?: return
        val m = findDeclaredUpward(srl, "onInterceptTouchEvent", 1) ?: return
        hookMethod(m, GateInterceptor { chain ->
            if (BLOCKING_ENABLED && shortsSessionActive) {
                false
            } else {
                chain.proceed()
            }
        })
    }

    // =====================================================================
    // Facebook — semantic anchors + multi-layer engine-level blocking
    // =====================================================================
    //
    // Facebook rebuilds AndroidX with Redex, which renames RecyclerView's
    // non-framework methods and shifts resource ids across builds. However,
    // AndroidX's LinearLayoutManager / LayoutManager scroll methods
    // (canScrollVertically, scrollVerticallyBy, scrollToPosition,
    // scrollToPositionWithOffset, smoothScrollToPosition), SwipeRefreshLayout
    // framework callbacks, RecyclerView.mLayout, and Litho's
    // LithoView.getRootComponent() / Component.getSimpleName() all survive.
    //
    // Identification is semantic and completely screen-size-independent:
    //   1. Outermost vertical RecyclerView (no RecyclerView ancestor; vertical
    //      LinearLayoutManager / LayoutManager).
    //   2. Matches any of:
    //      - Explicit Reels LayoutManager (e.g. FbShortsReelsTabLayoutManager),
    //      - Vertical snapping pager (non-null RecyclerView$OnFlingListener /
    //        SnapHelper) under a Litho surface whose ancestor or child root
    //        component is the Reels / Unified Video Player
    //        (VideoHomeRootComponent, FbShortsViewer*, ReelsViewer*, etc.),
    //      - Version-drift fallback: vertical snapping pager under Litho whose
    //        children fill the pager's own height (pager-relative, never screen
    //        height or hardcoded pixels).
    //
    // Enforcement uses four layers so no swipe, fling, snap, pull-to-refresh,
    // keyboard/wheel scroll, or post-settle auto-advance can escape:
    //   1. LayoutManager lock (canScrollVertically -> false outside measure /
    //      layout, scrollVerticallyBy -> 0, programmatic scrollTo/smoothScroll
    //      blocked after initial reel settles),
    //   2. RecyclerView touch/scroll/key/motion gates (vertical-dominant drags
    //      swallowed with toast; taps, seekbar scrubs and horizontal tab swipes
    //      pass through),
    //   3. Ancestor SwipeRefreshLayout barrier (blocks pull-to-refresh only on
    //      the Reels pager, leaving Home/Profile pull-to-refresh intact),
    //   4. Attached OnFlingListener / SnapHelper fling barrier.
    //
    // Multiple concurrent Reels pagers (e.g. Reels tab kept alive in
    // FbMainTabActivity's ViewPager while a feed Reel opens in
    // ImmersiveActivity) are tracked independently so closing one never
    // disarms another.

    private const val FB_RECYCLER_VIEW_CLASS = "androidx.recyclerview.widget.RecyclerView"
    private const val FB_LINEAR_LM_CLASS = "androidx.recyclerview.widget.LinearLayoutManager"
    private const val FB_LITHO_VIEW_CLASS = "com.facebook.litho.LithoView"
    private const val FB_SWIPE_REFRESH_CLASS = "androidx.swiperefreshlayout.widget.SwipeRefreshLayout"

    /**
     * Grace period after a Reels pager lays out its first real item before
     * programmatic scrollToPosition / smoothScrollToPosition calls are locked,
     * so tapping Reel #N in a profile grid still lands on Reel #N. Human
     * swipes, flings, snaps, and scrollVerticallyBy are blocked immediately.
     */
    private const val FB_INITIAL_SETTLE_MS = 600L

    private class FbPagerEntry(
        val pager: WeakReference<android.view.ViewGroup>,
        var layoutManager: WeakReference<Any>?,
        var flingListener: WeakReference<Any>?,
        var refreshLayout: WeakReference<android.view.ViewGroup>?,
        var firstContentAtMs: Long = 0L,
        var userInteracted: Boolean = false,
        var activePointerId: Int = android.view.MotionEvent.INVALID_POINTER_ID,
        var downX: Float = 0f,
        var downY: Float = 0f,
        var swallowGesture: Boolean = false,
        var toastShown: Boolean = false,
    )

    private var fbRvClass: Class<*>? = null
    private var fbLlmClass: Class<*>? = null
    private var fbLmBaseClass: Class<*>? = null
    private var fbLithoViewClass: Class<*>? = null
    private var fbSrlClass: Class<*>? = null

    private var fbRvLayoutField: Field? = null
    private var fbRvFlingListenerField: Field? = null
    private var fbLlmOrientationField: Field? = null
    private var fbLmCanScrollVertically: Method? = null
    private var fbLmCanScrollHorizontally: Method? = null
    private var fbLithoGetRootComponent: Method? = null
    private var fbComponentGetSimpleName: Method? = null

    private val fbTrackedPagers = ArrayList<FbPagerEntry>()
    private val fbHookedMethods = LinkedHashSet<Method>()

    /** Re-entrancy guards (UI thread): keep layout/measure identical to stock. */
    private var fbInLayoutOrMeasureDepth = 0
    private var fbCheckingOrientation = false
    private var fbGateTouchDepth = 0
    private var fbTarget: Target? = null

    private fun installFacebookHooks(classLoader: ClassLoader, target: Target) {
        fbTarget = target
        val rvClass = runCatching { Class.forName(FB_RECYCLER_VIEW_CLASS, false, classLoader) }
            .onFailure { log("ReelsBlock: FB RecyclerView missing: ${it.message}") }
            .getOrNull() ?: return
        fbRvClass = rvClass
        fbLlmClass = runCatching { Class.forName(FB_LINEAR_LM_CLASS, false, classLoader) }
            .onFailure { log("ReelsBlock: FB LinearLayoutManager missing: ${it.message}") }
            .getOrNull()
        fbLmBaseClass = fbLlmClass?.superclass?.takeIf { it != Object::class.java }
        fbLithoViewClass = runCatching { Class.forName(FB_LITHO_VIEW_CLASS, false, classLoader) }
            .getOrNull()
        fbSrlClass = runCatching { Class.forName(FB_SWIPE_REFRESH_CLASS, false, classLoader) }
            .getOrNull()

        fbResolveReflectionAnchors(rvClass)
        fbInstallRecyclerViewHooks(rvClass, target)
        fbLlmClass?.let { fbInstallLayoutManagerHooks(it) }
        fbSrlClass?.let { fbInstallSwipeRefreshHooks(it) }
    }

    /** Resolve all structural reflection anchors once (zero obfuscated names). */
    private fun fbResolveReflectionAnchors(rvClass: Class<*>) {
        // 1. RecyclerView.mLayout (exact name, or unique field of type LayoutManager)
        fbRvLayoutField = runCatching { rvClass.getDeclaredField("mLayout") }.getOrNull()
            ?: fbLmBaseClass?.let { lmBase ->
                rvClass.declaredFields.filter {
                    !Modifier.isStatic(it.modifiers) && it.type == lmBase
                }.singleOrNull()
            }
        fbRvLayoutField?.isAccessible = true
        if (fbRvLayoutField == null) {
            log("ReelsBlock: FB RecyclerView.mLayout not found (version drift)")
        }

        // 2. RecyclerView.mOnFlingListener (exact name, or unique field whose type
        //    is an abstract non-interface class extending Object with a (int, int) -> boolean method)
        fbRvFlingListenerField = runCatching { rvClass.getDeclaredField("mOnFlingListener") }
            .getOrNull()
            ?: rvClass.declaredFields.filter { f ->
                !Modifier.isStatic(f.modifiers) && fbLooksLikeOnFlingListenerType(f.type)
            }.singleOrNull()
        fbRvFlingListenerField?.isAccessible = true
        if (fbRvFlingListenerField == null) {
            log("ReelsBlock: FB RecyclerView.mOnFlingListener not found (version drift)")
        }

        // 3. LinearLayoutManager.mOrientation (1 = VERTICAL, 0 = HORIZONTAL)
        fbLlmClass?.let { llm ->
            fbLlmOrientationField = runCatching { llm.getDeclaredField("mOrientation") }
                .getOrNull()
                ?.takeIf { it.type == Int::class.javaPrimitiveType }
            fbLlmOrientationField?.isAccessible = true
            fbLmCanScrollVertically = findDeclaredUpward(llm, "canScrollVertically", 0)
                ?.apply { isAccessible = true }
            fbLmCanScrollHorizontally = findDeclaredUpward(llm, "canScrollHorizontally", 0)
                ?.apply { isAccessible = true }
        }

        // 4. LithoView.getRootComponent() -> Component.getSimpleName()
        fbLithoViewClass?.let { litho ->
            val getRoot = findDeclaredUpward(litho, "getRootComponent", 0)
            if (getRoot != null) {
                getRoot.isAccessible = true
                fbLithoGetRootComponent = getRoot
                fbComponentGetSimpleName = findDeclaredUpward(
                    getRoot.returnType,
                    "getSimpleName",
                    0,
                )?.apply { isAccessible = true }
            }
        }
    }

    private fun fbLooksLikeOnFlingListenerType(type: Class<*>): Boolean {
        if (type.isPrimitive || type.isInterface || type.isArray) return false
        if (!Modifier.isAbstract(type.modifiers)) return false
        if (type.superclass != Object::class.java) return false
        val methods = type.declaredMethods.filter { !it.isSynthetic && !it.isBridge }
        if (methods.size != 1) return false
        val m = methods[0]
        return m.returnType == Boolean::class.javaPrimitiveType &&
            m.parameterCount == 2 &&
            m.parameterTypes[0] == Int::class.javaPrimitiveType &&
            m.parameterTypes[1] == Int::class.javaPrimitiveType
    }

    private fun fbInstallRecyclerViewHooks(rvClass: Class<*>, target: Target) {
        // Attach -> arm immediately if explicit Reels LayoutManager / SnapHelper is already wired.
        val attach = findDeclaredUpward(rvClass, "onAttachedToWindow", 0)
        if (attach != null) {
            hookMethod(attach, GateInterceptor { chain ->
                val result = chain.proceed()
                val v = chain.thisObject as? android.view.ViewGroup
                if (v != null) fbTryTrackPager(v)
                result
            })
        }

        // Measure / layout: keep canScrollVertically() stock while measuring/laying out
        // children, and re-evaluate pager detection & content settle after layout.
        val onMeasure = findDeclaredUpward(rvClass, "onMeasure", 2)
        if (onMeasure != null) {
            hookMethod(onMeasure, GateInterceptor { chain ->
                fbInLayoutOrMeasureDepth++
                try {
                    chain.proceed()
                } finally {
                    fbInLayoutOrMeasureDepth--
                }
            })
        }

        val onLayout = findDeclaredUpward(rvClass, "onLayout", 5)
        if (onLayout != null) {
            hookMethod(onLayout, GateInterceptor { chain ->
                fbInLayoutOrMeasureDepth++
                val result = try {
                    chain.proceed()
                } finally {
                    fbInLayoutOrMeasureDepth--
                }
                val v = chain.thisObject as? android.view.ViewGroup
                if (v != null) fbOnRecyclerLayout(v)
                result
            })
        } else {
            log("ReelsBlock: FB onLayout not found (version drift)")
        }

        // Detach -> disarm only this specific pager (preserves background Reels tab).
        val detach = findDeclaredUpward(rvClass, "onDetachedFromWindow", 0)
        if (detach != null) {
            hookMethod(detach, GateInterceptor { chain ->
                val v = chain.thisObject
                val result = chain.proceed()
                if (v != null) fbUntrackPager(v)
                result
            })
        } else {
            log("ReelsBlock: FB onDetachedFromWindow not found (version drift)")
        }

        // Touch gates: swallow vertical-dominant drags with toast; let taps and
        // horizontal gestures (seekbar, tab switching) pass through.
        fbHookTouchOnClass(rvClass, target, logMissing = true)

        // Programmatic scrollBy / scrollTo on the frozen pager.
        for (name in listOf("scrollBy", "scrollTo")) {
            val m = findDeclaredUpward(rvClass, name, 2) ?: continue
            hookMethod(m, GateInterceptor { chain ->
                if (BLOCKING_ENABLED && fbFindEntryByPager(chain.thisObject) != null) {
                    null
                } else {
                    chain.proceed()
                }
            })
        }

        // Mouse wheel / trackpad scroll on the frozen pager.
        val genericMotion = findDeclaredUpward(rvClass, "onGenericMotionEvent", 1)
        if (genericMotion != null) {
            hookMethod(genericMotion, GateInterceptor { chain ->
                if (BLOCKING_ENABLED && fbFindEntryByPager(chain.thisObject) != null) {
                    false
                } else {
                    chain.proceed()
                }
            })
        }

        // Hardware keyboard / D-pad paging on the frozen pager (Back, volume, etc. pass through).
        val dispatchKey = findDeclaredUpward(rvClass, "dispatchKeyEvent", 1)
        if (dispatchKey != null) {
            hookMethod(dispatchKey, GateInterceptor { chain ->
                val entry = if (BLOCKING_ENABLED) fbFindEntryByPager(chain.thisObject) else null
                val ke = chain.getArg(0) as? android.view.KeyEvent
                if (entry != null && ke != null && fbIsVerticalNavKey(ke.keyCode)) {
                    if (ke.action == android.view.KeyEvent.ACTION_DOWN) {
                        entry.userInteracted = true
                        fbOnBlockedAttempt(
                            entry,
                            target,
                            (chain.thisObject as? android.view.View)?.context,
                        )
                    }
                    true
                } else {
                    chain.proceed()
                }
            })
        }
    }

    private fun fbHookTouchOnClass(clazz: Class<*>, target: Target, logMissing: Boolean) {
        for (name in listOf("onInterceptTouchEvent", "onTouchEvent")) {
            val m = findDeclaredUpward(clazz, name, 1)
            if (m == null) {
                if (logMissing) log("ReelsBlock: FB '$name' not found (version drift)")
                continue
            }
            if (Modifier.isAbstract(m.modifiers) || !fbHookedMethods.add(m)) continue
            val intercept = name == "onInterceptTouchEvent"
            hookMethod(m, GateInterceptor { chain -> fbGateTouch(chain, intercept, target) })
        }
    }

    /**
     * Hook LayoutManager scroll primitives on [lmClass] (initially LinearLayoutManager,
     * and dynamically on any concrete subclass override discovered at runtime).
     */
    private fun fbInstallLayoutManagerHooks(lmClass: Class<*>) {
        // 1. canScrollVertically() -> false outside measure/layout (blocks touch drag,
        //    fling, smoothScrollBy, wheel, keyboard, focusSearch, and PagerSnapHelper).
        findDeclaredUpward(lmClass, "canScrollVertically", 0)?.let { m ->
            if (!Modifier.isAbstract(m.modifiers) && fbHookedMethods.add(m)) {
                hookMethod(m, GateInterceptor { chain ->
                    if (BLOCKING_ENABLED &&
                        fbInLayoutOrMeasureDepth == 0 &&
                        !fbCheckingOrientation &&
                        fbFindEntryByLayoutManager(chain.thisObject) != null
                    ) {
                        false
                    } else {
                        chain.proceed()
                    }
                })
            }
        }

        // 2. scrollVerticallyBy(dy, recycler, state) -> 0 (hard engine-level backstop:
        //    zero pixels of vertical scroll can execute from any path).
        findDeclaredUpward(lmClass, "scrollVerticallyBy", 3)?.let { m ->
            if (!Modifier.isAbstract(m.modifiers) && fbHookedMethods.add(m)) {
                hookMethod(m, GateInterceptor { chain ->
                    if (BLOCKING_ENABLED &&
                        fbFindEntryByLayoutManager(chain.thisObject) != null
                    ) {
                        0
                    } else {
                        chain.proceed()
                    }
                })
            }
        }

        // 3. Programmatic jumps (auto-advance / next-reel triggers) once the
        //    initial opened reel has settled.
        findDeclaredUpward(lmClass, "smoothScrollToPosition", 3)?.let { m ->
            if (!Modifier.isAbstract(m.modifiers) && fbHookedMethods.add(m)) {
                hookMethod(m, GateInterceptor { chain ->
                    val entry = if (BLOCKING_ENABLED) {
                        fbFindEntryByLayoutManager(chain.thisObject)
                    } else {
                        null
                    }
                    if (fbIsProgrammaticScrollLocked(entry)) null else chain.proceed()
                })
            }
        }
        findDeclaredUpward(lmClass, "scrollToPosition", 1)?.let { m ->
            if (!Modifier.isAbstract(m.modifiers) && fbHookedMethods.add(m)) {
                hookMethod(m, GateInterceptor { chain ->
                    val entry = if (BLOCKING_ENABLED) {
                        fbFindEntryByLayoutManager(chain.thisObject)
                    } else {
                        null
                    }
                    if (fbIsProgrammaticScrollLocked(entry)) null else chain.proceed()
                })
            }
        }
        findDeclaredUpward(lmClass, "scrollToPositionWithOffset", 2)?.let { m ->
            if (!Modifier.isAbstract(m.modifiers) && fbHookedMethods.add(m)) {
                hookMethod(m, GateInterceptor { chain ->
                    val entry = if (BLOCKING_ENABLED) {
                        fbFindEntryByLayoutManager(chain.thisObject)
                    } else {
                        null
                    }
                    if (fbIsProgrammaticScrollLocked(entry)) null else chain.proceed()
                })
            }
        }
    }

    /** Hook the SnapHelper / OnFlingListener's (int, int) -> boolean fling handler. */
    private fun fbEnsureFlingListenerHooked(listener: Any) {
        val m = fbFindOnFlingMethod(listener.javaClass) ?: return
        if (!fbHookedMethods.add(m)) return
        hookMethod(m, GateInterceptor { chain ->
            if (BLOCKING_ENABLED && fbFindEntryByFlingListener(chain.thisObject) != null) {
                true // consumed: refuse snap fling
            } else {
                chain.proceed()
            }
        })
    }

    private fun fbFindOnFlingMethod(clazz: Class<*>): Method? {
        var c: Class<*>? = clazz
        while (c != null && c != Object::class.java) {
            val found = c.declaredMethods.firstOrNull { m ->
                !m.isSynthetic && !m.isBridge &&
                    !Modifier.isStatic(m.modifiers) &&
                    !Modifier.isAbstract(m.modifiers) &&
                    m.returnType == Boolean::class.javaPrimitiveType &&
                    m.parameterCount == 2 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    m.parameterTypes[1] == Int::class.javaPrimitiveType
            }
            if (found != null) return found
            c = c.superclass
        }
        return null
    }

    /**
     * Block pull-to-refresh ONLY on SwipeRefreshLayout ancestors of a tracked
     * Reels pager (Home feed, Profile, Groups, Notifications stay untouched).
     */
    private fun fbInstallSwipeRefreshHooks(srlClass: Class<*>) {
        for (name in listOf("onInterceptTouchEvent", "onTouchEvent")) {
            val m = findDeclaredUpward(srlClass, name, 1) ?: continue
            hookMethod(m, GateInterceptor { chain ->
                if (BLOCKING_ENABLED && fbIsTrackedRefreshLayout(chain.thisObject)) {
                    false
                } else {
                    chain.proceed()
                }
            })
        }
        val nestedStart = findDeclaredUpward(srlClass, "onStartNestedScroll", 3)
        if (nestedStart != null) {
            hookMethod(nestedStart, GateInterceptor { chain ->
                if (BLOCKING_ENABLED && fbIsTrackedRefreshLayout(chain.thisObject)) {
                    false
                } else {
                    chain.proceed()
                }
            })
        }
    }

    // -------- Facebook pager tracking --------

    private fun fbOnRecyclerLayout(view: android.view.ViewGroup) {
        val entry = fbTryTrackPager(view) ?: return
        fbUpdateContentSettled(entry, view)
    }

    private fun fbTryTrackPager(view: android.view.ViewGroup): FbPagerEntry? {
        val existing = fbFindEntryByPager(view)
        if (existing != null) {
            fbSyncEntryHelpers(existing, view)
            return existing
        }
        if (!fbLooksLikeReelPager(view)) return null

        val lm = fbLayoutManagerOf(view)
        val fling = fbFlingListenerOf(view)
        val srl = fbFindSwipeRefreshAncestor(view)
        val entry = FbPagerEntry(
            pager = WeakReference(view),
            layoutManager = lm?.let { WeakReference(it) },
            flingListener = fling?.let { WeakReference(it) },
            refreshLayout = srl?.let { WeakReference(it) },
        )
        fbTrackedPagers.add(entry)
        // Hook concrete RecyclerView subclass overrides (e.g. LithoRecyclerView's
        // onInterceptTouchEvent can return early without calling super).
        fbTarget?.let { fbHookTouchOnClass(view.javaClass, it, logMissing = false) }
        if (lm != null) fbInstallLayoutManagerHooks(lm.javaClass)
        if (fling != null) fbEnsureFlingListenerHooked(fling)
        fbUpdateContentSettled(entry, view)
        return entry
    }

    /** Keep LayoutManager / SnapHelper / SwipeRefreshLayout links fresh if attached lazily. */
    private fun fbSyncEntryHelpers(entry: FbPagerEntry, view: android.view.ViewGroup) {
        val lm = fbLayoutManagerOf(view)
        if (lm != null && entry.layoutManager?.get() !== lm) {
            entry.layoutManager = WeakReference(lm)
            fbInstallLayoutManagerHooks(lm.javaClass)
        }
        val fling = fbFlingListenerOf(view)
        if (fling != null && entry.flingListener?.get() !== fling) {
            entry.flingListener = WeakReference(fling)
            fbEnsureFlingListenerHooked(fling)
        }
        if (entry.refreshLayout?.get() == null) {
            fbFindSwipeRefreshAncestor(view)?.let { entry.refreshLayout = WeakReference(it) }
        }
    }

    private fun fbUntrackPager(instance: Any) {
        val iter = fbTrackedPagers.iterator()
        while (iter.hasNext()) {
            val p = iter.next().pager.get()
            if (p == null || p === instance) iter.remove()
        }
    }

    private fun fbUpdateContentSettled(entry: FbPagerEntry, view: android.view.ViewGroup) {
        if (entry.firstContentAtMs != 0L || view.height <= 0) return
        val minChildHeight = view.height / 4
        for (i in 0 until view.childCount) {
            if (view.getChildAt(i).height > minChildHeight) {
                entry.firstContentAtMs = SystemClock.uptimeMillis()
                return
            }
        }
    }

    private fun fbIsProgrammaticScrollLocked(entry: FbPagerEntry?): Boolean {
        if (entry == null) return false
        if (entry.userInteracted) return true
        val firstContent = entry.firstContentAtMs
        return firstContent > 0L &&
            (SystemClock.uptimeMillis() - firstContent) >= FB_INITIAL_SETTLE_MS
    }

    private fun fbFindEntryByPager(instance: Any?): FbPagerEntry? {
        if (instance == null || fbTrackedPagers.isEmpty()) return null
        val iter = fbTrackedPagers.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            val p = e.pager.get()
            if (p == null) {
                iter.remove()
            } else if (p === instance) {
                return e
            }
        }
        return null
    }

    private fun fbFindEntryByLayoutManager(lm: Any?): FbPagerEntry? {
        if (lm == null || fbTrackedPagers.isEmpty()) return null
        val iter = fbTrackedPagers.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (e.pager.get() == null) {
                iter.remove()
            } else if (e.layoutManager?.get() === lm) {
                return e
            }
        }
        return null
    }

    private fun fbFindEntryByFlingListener(listener: Any?): FbPagerEntry? {
        if (listener == null || fbTrackedPagers.isEmpty()) return null
        val iter = fbTrackedPagers.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (e.pager.get() == null) {
                iter.remove()
            } else if (e.flingListener?.get() === listener) {
                return e
            }
        }
        return null
    }

    private fun fbIsTrackedRefreshLayout(srl: Any?): Boolean {
        if (srl == null || fbTrackedPagers.isEmpty()) return false
        val iter = fbTrackedPagers.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (e.pager.get() == null) {
                iter.remove()
            } else if (e.refreshLayout?.get() === srl) {
                return true
            }
        }
        return false
    }

    private fun fbIsInsideAnyTrackedPager(view: android.view.View): Boolean {
        if (fbTrackedPagers.isEmpty()) return false
        var parent: android.view.ViewParent? = view.parent
        var depth = 0
        while (parent != null && depth < 32) {
            for (e in fbTrackedPagers) {
                if (e.pager.get() === parent) return true
            }
            parent = parent.parent
            depth++
        }
        return false
    }

    private fun fbOnBlockedAttempt(
        entry: FbPagerEntry,
        target: Target,
        fallbackContext: Context? = null,
    ) {
        if (!SHOW_TOAST || entry.toastShown) return
        entry.toastShown = true
        postBlockedToast(target, fallbackContext)
    }

    private fun fbIsVerticalNavKey(keyCode: Int): Boolean = when (keyCode) {
        android.view.KeyEvent.KEYCODE_DPAD_UP,
        android.view.KeyEvent.KEYCODE_DPAD_DOWN,
        android.view.KeyEvent.KEYCODE_PAGE_UP,
        android.view.KeyEvent.KEYCODE_PAGE_DOWN,
        android.view.KeyEvent.KEYCODE_SPACE -> true
        else -> false
    }

    // -------- Facebook touch gating --------

    private fun fbGateTouch(
        chain: XposedInterface.Chain,
        intercept: Boolean,
        target: Target,
    ): Any? {
        // Guard against double-handling when a RecyclerView subclass override
        // (e.g. LithoRecyclerView) calls super.onInterceptTouchEvent / onTouchEvent.
        if (fbGateTouchDepth > 0) return chain.proceed()
        fbGateTouchDepth++
        return try {
            fbGateTouchInner(chain, intercept, target)
        } finally {
            fbGateTouchDepth--
        }
    }

    private fun fbGateTouchInner(
        chain: XposedInterface.Chain,
        intercept: Boolean,
        target: Target,
    ): Any? {
        val view = chain.thisObject as? android.view.ViewGroup ?: return chain.proceed()
        val event = chain.getArg(0) as? android.view.MotionEvent ?: return chain.proceed()
        val action = event.actionMasked
        var entry = fbFindEntryByPager(view)

        if (entry == null) {
            if (action == android.view.MotionEvent.ACTION_DOWN) {
                // Touching another feed/list means returning to Reels is a new visit,
                // so the (once per visit) toast is allowed again.
                if (fbTrackedPagers.isNotEmpty() && !fbIsInsideAnyTrackedPager(view)) {
                    for (e in fbTrackedPagers) e.toastShown = false
                }
                if (intercept) {
                    entry = fbTryTrackPager(view)
                }
            }
            if (entry == null) return chain.proceed()
        }

        if (!BLOCKING_ENABLED) return chain.proceed()

        when (action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                entry.userInteracted = true
                entry.activePointerId = event.getPointerId(0)
                entry.downX = event.x
                entry.downY = event.y
                entry.swallowGesture = false
                val res = chain.proceed()
                // When canScrollVertically() is locked to false, RecyclerView.onTouchEvent
                // returns false on ACTION_DOWN. Claiming it (without disallowing parent
                // intercept) lets vertical ACTION_MOVE reach us to show the toast while
                // horizontal parent ViewPager tab swipes still intercept normally.
                return if (!intercept) true else res
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (entry.swallowGesture) return true
                val idx = event.findPointerIndex(entry.activePointerId).let {
                    if (it >= 0) it else 0
                }
                val dx = kotlin.math.abs(event.getX(idx) - entry.downX)
                val dy = kotlin.math.abs(event.getY(idx) - entry.downY)
                // Only block vertical-dominant drags so taps, seekbar scrubs,
                // and horizontal tab switches pass through cleanly.
                if (dy > fbTouchSlop(view) && dy >= dx) {
                    entry.swallowGesture = true
                    fbOnBlockedAttempt(entry, target, view.context)
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    fbCancelOriginal(chain, event)
                    return true
                }
                return chain.proceed()
            }
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> {
                val wasSwallowed = entry.swallowGesture
                entry.swallowGesture = false
                entry.activePointerId = android.view.MotionEvent.INVALID_POINTER_ID
                return if (wasSwallowed) true else chain.proceed()
            }
            else -> return if (entry.swallowGesture) true else chain.proceed()
        }
    }

    /** Deliver a CANCEL so the frozen pager drops any half-started drag. */
    private fun fbCancelOriginal(chain: XposedInterface.Chain, event: android.view.MotionEvent) {
        runCatching {
            val cancel = android.view.MotionEvent.obtain(event)
            cancel.action = android.view.MotionEvent.ACTION_CANCEL
            try {
                chain.proceed(arrayOf<Any?>(cancel))
            } finally {
                cancel.recycle()
            }
        }
    }

    private fun fbTouchSlop(view: android.view.View): Int =
        android.view.ViewConfiguration.get(view.context).scaledTouchSlop

    // -------- Facebook semantic pager identification --------

    private fun fbLayoutManagerOf(rv: android.view.ViewGroup): Any? {
        val f = fbRvLayoutField ?: return null
        return runCatching { f.get(rv) }.getOrNull()
    }

    private fun fbFlingListenerOf(rv: android.view.ViewGroup): Any? {
        val f = fbRvFlingListenerField ?: return null
        return runCatching { f.get(rv) }.getOrNull()
    }

    private fun fbFindSwipeRefreshAncestor(view: android.view.View): android.view.ViewGroup? {
        val srlClass = fbSrlClass ?: return null
        var parent: android.view.ViewParent? = view.parent
        var depth = 0
        while (parent != null && depth < 12) {
            if (parent is android.view.ViewGroup && srlClass.isInstance(parent)) {
                return parent
            }
            parent = parent.parent
            depth++
        }
        return null
    }

    private fun fbIsVerticalLayoutManager(lm: Any): Boolean {
        val llmClass = fbLlmClass
        val orientField = fbLlmOrientationField
        if (llmClass != null && orientField != null && llmClass.isInstance(lm)) {
            val orientation = runCatching { orientField.getInt(lm) }.getOrNull()
            if (orientation != null) return orientation == 1 // LinearLayoutManager.VERTICAL
        }
        val canV = fbLmCanScrollVertically ?: return false
        val canH = fbLmCanScrollHorizontally
        fbCheckingOrientation = true
        return try {
            val v = runCatching { canV.invoke(lm) as? Boolean }.getOrNull() == true
            val h = canH?.let { runCatching { it.invoke(lm) as? Boolean }.getOrNull() } == true
            v && !h
        } finally {
            fbCheckingOrientation = false
        }
    }

    private fun fbLithoRootComponentName(view: android.view.View): String? {
        val lithoClass = fbLithoViewClass ?: return null
        val getRoot = fbLithoGetRootComponent ?: return null
        val getName = fbComponentGetSimpleName ?: return null
        if (!lithoClass.isInstance(view)) return null
        val root = runCatching { getRoot.invoke(view) }.getOrNull() ?: return null
        return runCatching { getName.invoke(root) as? String }.getOrNull()
    }

    private fun fbIsReelsLayoutManagerName(className: String): Boolean =
        className.contains("FbShorts", ignoreCase = true) ||
            className.contains("ReelsTab", ignoreCase = true) ||
            className.contains("ReelsViewer", ignoreCase = true)

    private fun fbIsReelsAncestorComponentName(name: String): Boolean =
        name.contains("VideoHomeRoot", ignoreCase = true) ||
            name.contains("FbShorts", ignoreCase = true) ||
            name.contains("Reels", ignoreCase = true) ||
            name.contains("UnifiedPlayer", ignoreCase = true) ||
            name.contains("Warion", ignoreCase = true)

    private fun fbIsReelsChildComponentName(name: String): Boolean =
        name.contains("FbShortsViewer", ignoreCase = true) ||
            name.contains("ReelsViewer", ignoreCase = true) ||
            name.contains("Warion", ignoreCase = true)

    private fun fbHasReelsChildComponent(rv: android.view.ViewGroup): Boolean {
        val limit = minOf(rv.childCount, 6)
        for (i in 0 until limit) {
            if (fbSubtreeHasReelsComponent(rv.getChildAt(i), maxDepth = 3)) return true
        }
        return false
    }

    private fun fbSubtreeHasReelsComponent(view: android.view.View, maxDepth: Int): Boolean {
        val name = fbLithoRootComponentName(view)
        if (name != null && fbIsReelsChildComponentName(name)) return true
        if (maxDepth <= 0 || view !is android.view.ViewGroup) return false
        val limit = minOf(view.childCount, 6)
        for (i in 0 until limit) {
            if (fbSubtreeHasReelsComponent(view.getChildAt(i), maxDepth - 1)) return true
        }
        return false
    }

    /**
     * Fallback when a snapping vertical Litho RecyclerView has no recognized
     * component/LayoutManager name: checks only whether a child fills the
     * RecyclerView's own viewport (never compares against screen/root size).
     */
    private fun fbHasPagerFillingChild(rv: android.view.ViewGroup): Boolean {
        val h = rv.height
        val w = rv.width
        if (h <= 0 || w <= 0 || rv.childCount !in 1..8) return false
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            val ch = child.height
            if (ch >= h * 0.75f && ch <= h + 4 && child.width == w) {
                return true
            }
        }
        return false
    }

    /**
     * Semantic, screen-size-independent Reels pager detector.
     *
     * Fast path for all scrolling feeds (Home, Profile, Groups, Comments,
     * Notifications, Marketplace) and horizontal carousels (Stories, feed Reels
     * tray, photo galleries): returns false after two field reads (vertical
     * LayoutManager + non-null OnFlingListener/SnapHelper).
     *
     * Matches:
     *  1. Outermost vertical RecyclerView using an explicit Reels LayoutManager
     *     (e.g. FbShortsReelsTabLayoutManager), OR
     *  2. Outermost vertical snapping RecyclerView (non-null SnapHelper) under a
     *     LithoView whose ancestor/child root component belongs to Facebook's
     *     Reels / Unified Video Player (VideoHomeRootComponent, FbShortsViewer*,
     *     ReelsViewer*, etc.), with a pager-relative child-fill fallback if
     *     Litho component names are ever stripped.
     */
    private fun fbLooksLikeReelPager(view: android.view.ViewGroup): Boolean {
        val rvClass = fbRvClass ?: return false
        val lm = fbLayoutManagerOf(view) ?: return false
        if (!fbIsVerticalLayoutManager(lm)) return false

        val explicitReelsLm = fbIsReelsLayoutManagerName(lm.javaClass.name)
        val hasSnapHelper = fbFlingListenerOf(view) != null
        if (!explicitReelsLm && !hasSnapHelper) return false

        // Walk ancestors: must be an outermost RecyclerView (excludes inner
        // lists inside feed cards). Also inspect LithoView root components.
        val lithoClass = fbLithoViewClass
        var parent: android.view.ViewParent? = view.parent
        var hasLitho = false
        var hasReelsLithoAncestor = false
        var depth = 0
        while (parent != null && depth < 40) {
            if (parent is android.view.View) {
                if (rvClass.isInstance(parent)) return false
                if (lithoClass != null && lithoClass.isInstance(parent)) {
                    hasLitho = true
                    if (!hasReelsLithoAncestor) {
                        val name = fbLithoRootComponentName(parent)
                        if (name != null && fbIsReelsAncestorComponentName(name)) {
                            hasReelsLithoAncestor = true
                        }
                    }
                }
            }
            parent = parent.parent
            depth++
        }

        if (explicitReelsLm) return true
        if (!hasLitho) return false
        if (hasReelsLithoAncestor || fbHasReelsChildComponent(view)) return true
        return fbHasPagerFillingChild(view)
    }

    // =====================================================================
    // Instagram — androidx + resource-id anchored (survives IG obfuscation)
    // =====================================================================

    private const val IG_PAGER_TITLE_ID = "clips_viewer_view_pager"
    private const val IG_VIEW_PAGER2_CLASS = "androidx.viewpager2.widget.ViewPager2"
    private const val IG_VIEW_PAGER2_INNER_CLASS =
        "androidx.viewpager2.widget.ViewPager2\$RecyclerViewImpl"
    private const val IG_RECYCLER_VIEW_CLASS = "androidx.recyclerview.widget.RecyclerView"
    private const val IG_CLIPS_SRL_CLASS =
        "instagram.features.clips.viewer.ui.ClipsSwipeRefreshLayout"

    @Volatile private var instaPagerId: Int = -1

    /** Resolve the player pager's resource id inside the IG process (cached). */
    private fun resolveInstaPagerId(): Int {
        if (instaPagerId >= 0) return instaPagerId
        val ctx = appContext ?: return -1
        val id = runCatching {
            ctx.resources.getIdentifier(IG_PAGER_TITLE_ID, "id", INSTAGRAM_PACKAGE)
        }.getOrDefault(0)
        if (id == 0) {
            log("ReelsBlock: '$IG_PAGER_TITLE_ID' unresolved (version drift)")
            instaPagerId = 0
            return 0
        }
        instaPagerId = id
        return id
    }

    private fun installInstagramHooks(classLoader: ClassLoader, target: Target) {
        val pagerClass = runCatching { Class.forName(IG_VIEW_PAGER2_CLASS, false, classLoader) }
            .onFailure { log("ReelsBlock: ViewPager2 missing in this build: ${it.message}") }
            .getOrNull() ?: return

        // session lifecycle: any ViewPager2 with the clips_viewer_view_pager id
        val viewClass = Class.forName("android.view.View", false, classLoader)
        hookMethodAtOn(viewClass, "onAttachedToWindow", 0) { m ->
            hookMethod(m, GateInterceptor { chain ->
                val result = chain.proceed()
                val v = chain.thisObject
                val pagerId = resolveInstaPagerId()
                if (pagerId > 0 && v != null && pagerClass.isInstance(v) &&
                    (v as android.view.View).id == pagerId &&
                    trackedPager?.get() !== v
                ) {
                    beginSession(v)
                }
                result
            })
        }
        hookMethodAtOn(viewClass, "onDetachedFromWindow", 0) { m ->
            hookMethod(m, GateInterceptor { chain ->
                val result = chain.proceed()
                val v = chain.thisObject
                if (v != null && trackedPager != null && trackedPager?.get() === v) {
                    endSession()
                }
                // also ends if a detached view is the tracked inner recycler
                if (v != null && shortsSessionActive && trackedInner?.get() === v) {
                    endSession()
                }
                result
            })
        }

        // touch gates on the ViewPager2 itself
        for (name in listOf("onInterceptTouchEvent", "onTouchEvent")) {
            val m = findDeclaredUpward(pagerClass, name, 1)
            if (m == null) {
                log("ReelsBlock: '$name' not found on ViewPager2 (version drift)")
                continue
            }
            hookMethod(m, GateInterceptor { chain ->
                val v = chain.thisObject
                val pagerId = resolveInstaPagerId()
                val isPlayerPager = pagerId > 0 && v != null &&
                    pagerClass.isInstance(v) && (v as android.view.View).id == pagerId
                if (shortsSessionActive && isPlayerPager) {
                    if (name == "onInterceptTouchEvent") {
                        onBlockedAttempt(target, (v as? android.view.View)?.context)
                    }
                    false
                } else {
                    chain.proceed()
                }
            })
        }

        // paging gate on the inner RecyclerView (parent === tracked pager).
        // Hook BOTH the androidx base class and VP2's inner subclass, since
        // the inner impl overrides the touch methods.
        val rvClass = runCatching { Class.forName(IG_RECYCLER_VIEW_CLASS, false, classLoader) }
            .getOrNull()
        val innerImplClass = runCatching { Class.forName(IG_VIEW_PAGER2_INNER_CLASS, false, classLoader) }
            .getOrNull()
        if (rvClass == null) {
            log("ReelsBlock: androidx RecyclerView missing (unexpected)")
            return
        }
        val rvGateTargets = LinkedHashSet<Method>()
        for (name in listOf("onInterceptTouchEvent", "onTouchEvent")) {
            findDeclaredUpward(rvClass, name, 1)?.let { rvGateTargets.add(it) }
            innerImplClass?.let { cls ->
                findDeclaredUpward(cls, name, 1)?.let { rvGateTargets.add(it) }
            }
        }
        for (m in rvGateTargets) {
            hookMethod(m, GateInterceptor { chain ->
                val v = chain.thisObject
                val parent = v?.let { (it as? android.view.View)?.parent }
                val isInnerOfPlayerPager =
                    shortsSessionActive && parent != null && parent === trackedPager?.get()
                if (isInnerOfPlayerPager) {
                    false
                } else {
                    chain.proceed()
                }
            })
        }

        // programmatic page switching must die too
        val setCurrent = pagerClass.declaredMethods.filter {
            it.name == "setCurrentItem" || it.name == "fakeDragBy" || it.name == "beginFakeDrag"
        }
        if (setCurrent.isEmpty()) {
            log("ReelsBlock: no programmatic paging methods found (version drift)")
        }
        for (m in setCurrent) {
            hookMethod(m, GateInterceptor { chain ->
                val v = chain.thisObject
                val pagerId = resolveInstaPagerId()
                val isPlayerPager = pagerId > 0 && v != null &&
                    pagerClass.isInstance(v) && (v as android.view.View).id == pagerId
                if (shortsSessionActive && isPlayerPager) {
                    null
                } else {
                    chain.proceed()
                }
            })
        }

        // pull-refresh barrier of the clips viewer must not catch verticals
        val srlGate = runCatching { Class.forName(IG_CLIPS_SRL_CLASS, false, classLoader) }
            .getOrNull()?.let { findDeclaredUpward(it, "onInterceptTouchEvent", 1) }
        if (srlGate != null) {
            hookMethod(srlGate, GateInterceptor { chain ->
                if (BLOCKING_ENABLED && shortsSessionActive) false else chain.proceed()
            })
        } else {
            log("ReelsBlock: ClipsSwipeRefreshLayout gate unresolved (version drift)")
        }
    }

    // =====================================================================
    // Chrome — URL-level hard block (no pager to freeze in a web page)
    //
    // Chromium keeps the Java-layer names we need (same anchors ChromeXt
    // uses), so we hook the tab delegate's URL-update callback and NAVIGATE
    // the tab to a self-contained data: page. Navigation happens in the
    // browser process, so no script needs to run on the target site and
    // Trusted Types / CSP (youtube.com) cannot refuse the block.
    // Injection mechanism adapted from ChromeXt (JingMatrix, GPL-3.0).
    // =====================================================================

    private const val CHROME_DELEGATE_CLASS =
        "org.chromium.chrome.browser.tab.TabWebContentsDelegateAndroidImpl"
    private const val CHROME_TAB_CLASS = "org.chromium.chrome.browser.tab.TabImpl"
    private const val CHROME_LOAD_PARAMS_CLASS =
        "org.chromium.content_public.browser.LoadUrlParams"
    private const val CHROME_GURL_CLASS = "org.chromium.url.GURL"
    private const val CHROME_WINDOW_CLASS = "org.chromium.ui.base.WindowAndroid"

    /** Set once the URL hooks are in place (per process). */
    @Volatile private var browserHooked = false

    // Resolved reflection anchors shared by the hooks and the SPA poller.
    @Volatile private var browserTabLoadUrl: Method? = null
    @Volatile private var browserTabGetUrl: Method? = null
    @Volatile private var browserReplaceField: java.lang.reflect.Field? = null
    @Volatile private var browserBackSteps = 2
    @Volatile private var browserLoadParamsCtor: Constructor<*>? = null
    @Volatile private var browserLoadParamsIntFirst = false

    /** Live TabImpl instances seen so far (UI thread only). */
    private val liveTabs = ArrayList<WeakReference<Any>>()
    private val lastInjectMs = HashMap<Int, Long>()
    private val lastInjectUrl = HashMap<Int, String?>()
    @Volatile private var browserPollerStarted = false

    private val BROWSER_SHORTS_RE =
        Regex("""^https?://(?:www\.|m\.)?youtube\.com/shorts/""")
    private val BROWSER_REEL_RE =
        Regex("""^https?://(?:[a-z0-9.-]+\.)?(?:instagram|facebook)\.com/reels?(?:[/?#]|$)""")

    private fun installBrowserHooks(classLoader: ClassLoader, target: Target) {
        // Fast path: older Chrome builds expose the tab classes through the
        // plain package classloader.
        if (browserTryInstall(classLoader, quiet = true)) return

        // Chrome 156+ keeps the browser code in split_chrome.apk behind a
        // lazily wired classloader, so the classloader seen at module init
        // cannot resolve the tab classes yet. ChromeXt's proven anchor:
        // WindowAndroid's Context-taking constructors fire once the browser
        // is up — resolve from the live context's classloader then.
        val windowClass = runCatching {
            Class.forName(CHROME_WINDOW_CLASS, false, classLoader)
        }.onFailure {
            log("ReelsBlock: Chrome WindowAndroid not found (version drift): ${it.message}")
        }.getOrNull() ?: return

        val ctors = windowClass.declaredConstructors.filter {
            val first = it.parameterTypes.firstOrNull()
            first != null && Context::class.java.isAssignableFrom(first)
        }
        if (ctors.isEmpty()) {
            log("ReelsBlock: WindowAndroid has no Context constructor (version drift)")
            return
        }
        for (ctor in ctors) {
            hookMethod(ctor, GateInterceptor { chain ->
                val result = chain.proceed()
                if (!browserHooked) {
                    val ctx = chain.getArg(0) as? Context
                    if (ctx != null) {
                        runCatching { browserTryInstall(ctx.classLoader, quiet = false) }
                            .onFailure { log("ReelsBlock: browser resolve failed: $it") }
                    }
                }
                result
            })
        }
    }

    /** Resolves the Chromium anchors and installs the URL hooks; false if anything is missing. */
    private fun browserTryInstall(classLoader: ClassLoader, quiet: Boolean): Boolean {
        val delegateClass =
            runCatching { Class.forName(CHROME_DELEGATE_CLASS, false, classLoader) }
                .onFailure {
                    if (!quiet) {
                        log("ReelsBlock: Chrome tab delegate not found (version drift): ${it.message}")
                    }
                }
                .getOrNull() ?: return false
        val tabClass = runCatching { Class.forName(CHROME_TAB_CLASS, false, classLoader) }
            .onFailure {
                if (!quiet) {
                    log("ReelsBlock: Chrome TabImpl not found (version drift): ${it.message}")
                }
            }
            .getOrNull() ?: return false
        val loadParamsClass =
            runCatching { Class.forName(CHROME_LOAD_PARAMS_CLASS, false, classLoader) }
                .onFailure {
                    if (!quiet) {
                        log("ReelsBlock: Chrome LoadUrlParams not found (version drift): ${it.message}")
                    }
                }
                .getOrNull() ?: return false

        // delegate -> tab: the delegate keeps exactly one TabImpl field.
        val tabField = delegateClass.declaredFields
            .firstOrNull { it.type == tabClass }
            ?.apply { isAccessible = true } ?: run {
            if (!quiet) log("ReelsBlock: delegate has no TabImpl field (version drift)")
            return false
        }

        // data: payload delivery — resolve once into fields so the
        // interceptor closures and the poller can share them:
        // TabImpl.loadUrl(LoadUrlParams) (signature-matched, name-independent)
        // and the shortest String-taking LoadUrlParams constructor
        // (LoadUrlParams(url, loaderType) wants 0).
        val loadParamsCtor = loadParamsClass.declaredConstructors
            .filter { it.parameterTypes.contains(String::class.java) }
            .minByOrNull { it.parameterTypes.size } ?: run {
            if (!quiet) log("ReelsBlock: LoadUrlParams has no String constructor (version drift)")
            return false
        }
        loadParamsCtor.isAccessible = true
        val ctorTypes = loadParamsCtor.parameterTypes
        if (ctorTypes.size > 2) {
            if (!quiet) log("ReelsBlock: unexpected LoadUrlParams constructor (version drift)")
            return false
        }
        browserLoadParamsCtor = loadParamsCtor
        browserLoadParamsIntFirst = ctorTypes.size == 2 && ctorTypes[0] == Int::class.java

        // LoadUrlParams.setShouldReplaceCurrentEntry(boolean) — R8 inlines the
        // setter on current Chrome, so reach for its backing field instead.
        // When exactly ONE boolean instance field survives on the class it is
        // the replace flag (everything else is inlined away); the blocked page
        // then REPLACES the Short's history entry, so Chrome's own back button
        // bypasses it. Otherwise the page's Back button jumps two entries.
        val boolFields = loadParamsClass.declaredFields.filter {
            !Modifier.isStatic(it.modifiers) && it.type == Boolean::class.javaPrimitiveType
        }
        if (boolFields.size == 1) {
            boolFields[0].isAccessible = true
            browserReplaceField = boolFields[0]
            browserBackSteps = 1
        }

        val tabLoadUrl = tabClass.declaredMethods
            .filter { it.parameterTypes contentEquals arrayOf(loadParamsClass) }
            .let { overloads ->
                overloads.firstOrNull { it.returnType != Void.TYPE } ?: overloads.firstOrNull()
            } ?: run {
            if (!quiet) log("ReelsBlock: TabImpl.loadUrl not found (version drift)")
            return false
        }
        tabLoadUrl.isAccessible = true
        browserTabLoadUrl = tabLoadUrl

        // TabImpl.getUrl(), returning a GURL: both the fallback URL source for
        // empty callback payloads and a live check that native triggers (the
        // omnibox polls it after SPA pushState URL changes too).
        val gurlClass = runCatching { Class.forName(CHROME_GURL_CLASS, false, classLoader) }
            .getOrNull()
        val tabGetUrl = gurlClass?.let { gurl ->
            tabClass.methods
                .firstOrNull { it.name == "getUrl" && it.returnType == gurl && it.parameterCount == 0 }
                ?: tabClass.methods.firstOrNull { it.returnType == gurl && it.parameterCount == 0 }
        }?.apply { isAccessible = true }
        browserTabGetUrl = tabGetUrl

        // URL-update callback: "onUpdateUrl(String)" on older builds,
        // "onUpdateTargetUrl(GURL)" on current Chromium (both survive R8
        // because native code calls them by name). Hook every one present —
        // repeated injections are idempotent.
        val urlCallbacks = LinkedHashSet<Method>()
        findDeclaredUpward(delegateClass, "onUpdateUrl", 1)?.let { urlCallbacks.add(it) }
        findDeclaredUpward(delegateClass, "onUpdateTargetUrl", 1)?.let { urlCallbacks.add(it) }
        if (urlCallbacks.isEmpty()) {
            if (!quiet) {
                log("ReelsBlock: no onUpdateUrl/onUpdateTargetUrl on tab delegate (version drift)")
            }
            return false
        }

        if (browserHooked) return true
        for (m in urlCallbacks) {
            hookMethod(m, GateInterceptor { chain ->
                val result = chain.proceed() // never swallow the navigation itself
                try {
                    val tab = tabField.get(chain.thisObject)
                    if (tab != null && browserTabGetUrl != null) {
                        rememberTab(tab)
                        var urlText = browserUrlText(chain.getArg(0))
                        if (urlText.isNullOrEmpty()) {
                            // Chrome hands the initial update an empty GURL;
                            // the current page URL lives on the tab instead.
                            urlText = runCatching {
                                browserUrlText(browserTabGetUrl!!.invoke(tab))
                            }.getOrNull()
                        }
                        if (!urlText.isNullOrEmpty()) {
                            val js = browserBlockScriptFor(urlText)
                            if (js != null) {
                                browserInject(tab, urlText, js)
                            } else {
                                cssInjectIntoChromeTab(tab, urlText)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    log("ReelsBlock: browser inject failed: $t")
                }
                result
            })
        }

        // SPA navigations (History API push/replaceState) never reach the
        // URL-update callbacks, but they do change the tab's visible URL —
        // hook the native-polled getter as a live trigger and run a light
        // poller over seen tabs so nothing slips through between calls.
        if (tabGetUrl != null) {
            hookMethod(tabGetUrl, GateInterceptor { chain ->
                val result = chain.proceed()
                try {
                    val tab = chain.thisObject
                    if (tab != null) {
                        rememberTab(tab)
                        val spec = browserUrlText(result)
                        if (!spec.isNullOrEmpty()) {
                            val js = browserBlockScriptFor(spec)
                            if (js != null) {
                                browserInject(tab, spec, js)
                            } else {
                                cssInjectIntoChromeTab(tab, spec)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    log("ReelsBlock: browser url check failed: $t")
                }
                result
            })
            startBrowserPoller()
        }

        browserHooked = true
        log("ReelsBlock: Chromium reel URLs are being blocked")
        return true
    }

    /** Tracks a live tab instance for the poller (UI thread only). */
    private fun rememberTab(tab: Any) {
        for (ref in liveTabs) if (ref.get() === tab) return
        liveTabs.add(WeakReference(tab))
    }

    /** Loads the payload on [tab] for [url], throttled against self-fighting. */
    private fun browserInject(tab: Any, url: String, js: String) {
        val now = SystemClock.uptimeMillis()
        val key = System.identityHashCode(tab)
        val last = lastInjectMs[key] ?: 0L
        if (now - last < 2500) return
        // Same-URL repeats are the poller's retry for a first injection that
        // was dropped mid-page-load — keep the retry quick (the payload is
        // self-guarded and idempotent, so repeats are invisible).
        if (lastInjectUrl[key] == url && now - last < 5_000) return
        lastInjectMs[key] = now
        lastInjectUrl[key] = url
        // Delivery: a full navigation to a self-contained data: page. Browser
        // process navigations always work — no script is executed on the
        // target page, so Trusted Types / CSP (youtube.com) cannot refuse it.
        val loadUrl = browserTabLoadUrl ?: return
        val ctor = browserLoadParamsCtor ?: return
        val params = runCatching {
            if (ctor.parameterTypes.size == 1) {
                ctor.newInstance(js)
            } else if (browserLoadParamsIntFirst) {
                ctor.newInstance(0, js)
            } else {
                ctor.newInstance(js, 0)
            }
        }.getOrNull() ?: return
        // Never navigate from inside the callback: getUrl/onUpdateUrl run on
        // Chromium's navigation observer path, and a re-entrant loadUrl
        // trips a native CHECK (Chrome dies with SIGTRAP). One main-loop hop
        // moves the navigation out of that window.
        mainHandler.post {
            runCatching {
                browserReplaceField?.let { it.set(params, true) } // Back must skip the Short
                loadUrl.invoke(tab, params)
            }.onFailure { log("ReelsBlock: browser inject failed: ${it.cause ?: it}") }
        }
    }

    /**
     * Re-checks every known live tab on the main thread. UI thread only.
     */
    private fun startBrowserPoller() {
        if (browserPollerStarted) return
        browserPollerStarted = true
        val poll = object : Runnable {
            override fun run() {
                try {
                    val iter = liveTabs.iterator()
                    while (iter.hasNext()) {
                        val tab = iter.next().get()
                        if (tab == null) {
                            iter.remove()
                            continue
                        }
                        val spec =
                            runCatching { browserUrlText(browserTabGetUrl?.invoke(tab)) }.getOrNull()
                        if (!spec.isNullOrEmpty()) {
                            val js = browserBlockScriptFor(spec)
                            if (js != null) {
                                browserInject(tab, spec, js)
                            } else {
                                cssInjectIntoChromeTab(tab, spec)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    log("ReelsBlock: browser poll failed: $t")
                }
                mainHandler.postDelayed(this, 2000)
            }
        }
        mainHandler.postDelayed(poll, 3000)
    }

    /** GURL hides its text in a String field ("mSpec"); plain strings pass through. */
    private fun browserUrlText(arg: Any?): String? {
        if (arg is String) return arg
        if (arg == null) return null
        val fields = arg.javaClass.declaredFields.filter {
            !Modifier.isStatic(it.modifiers) && it.type == String::class.java
        }
        val field = fields.firstOrNull { it.name == "mSpec" } ?: fields.firstOrNull()
            ?: return null
        field.isAccessible = true
        return field.get(arg) as? String
    }

    /**
     * HTML for the blocked page that replaces a shorts/reel URL.
     * When [fallbackRoot] is set, Back opens that page instead of doing
     * nothing on a visit that has no history (a direct URL open).
     */
    private fun browserBlockPageFor(
        url: String,
        backSteps: Int,
        fallbackRoot: String? = null,
    ): String {
        val isShorts = BROWSER_SHORTS_RE.containsMatchIn(url)
        var host = ""
        try {
            host = java.net.URI(url).host?.removePrefix("www.") ?: ""
        } catch (_: Exception) {}
        val title = if (isShorts) "Shorts are blocked here" else "Reels are blocked here"
        val sub = if (host.isNotEmpty()) "ReelsBlock \u00b7 $host" else "ReelsBlock"
        // Single-quoted host is safe: it comes from a parsed URL, not the page.
        val backAction = if (fallbackRoot != null) {
            "if(history.length>1){history.go(-$backSteps)}" +
                "else{location.href='$fallbackRoot'}"
        } else {
            "history.go(-$backSteps)"
        }
        return (
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                "<meta name=\"color-scheme\" content=\"light dark\">" +
                "<title>ReelsBlock</title><style>" +
                ":root{color-scheme:light dark;--rb-bg:#f8f9fa;--rb-fg:#1a1c1e;" +
                "--rb-sub:#5f6368;--rb-btn:#1f6feb;--rb-btn-fg:#fff}" +
                "@media (prefers-color-scheme: dark){:root{--rb-bg:#101418;--rb-fg:#e8eaed;" +
                "--rb-sub:#9aa0a6}}" +
                "html,body{height:100%;margin:0;overflow:hidden;background:var(--rb-bg);" +
                "color:var(--rb-fg)}" +
                ".rb-overlay{position:fixed;inset:0;background:var(--rb-bg);color:var(--rb-fg);" +
                "display:flex;flex-direction:column;align-items:center;justify-content:center;" +
                "gap:10px;font-family:system-ui,Roboto,sans-serif;text-align:center;padding:24px}" +
                ".rb-title{font-size:20px;font-weight:600}" +
                ".rb-sub{font-size:13px;color:var(--rb-sub)}" +
                ".rb-back{margin-top:14px;padding:10px 22px;border:0;border-radius:999px;" +
                "background:var(--rb-btn);color:var(--rb-btn-fg);font-size:14px}" +
                "</style></head><body><div class=\"rb-overlay\">" +
                "<div class=\"rb-title\">$title</div>" +
                "<div class=\"rb-sub\">$sub</div>" +
                "<button class=\"rb-back\" onclick=\"$backAction\">Back</button>" +
                "</div></body></html>"
            )
    }

    private fun browserUrlBlocked(url: String): Boolean =
        BROWSER_SHORTS_RE.containsMatchIn(url) || BROWSER_REEL_RE.containsMatchIn(url)

    /** URL (a self-contained data: page) to navigate to, or null to leave it alone. */
    private fun browserBlockScriptFor(url: String): String? {
        if (!browserUrlBlocked(url)) return null
        return "data:text/html;charset=utf-8," +
            Uri.encode(browserBlockPageFor(url, browserBackSteps))
    }

    // =====================================================================
    // 1DM / 1DM+ — Lightning Browser WebView
    //
    // Lightning ships an ordinary android.webkit.WebViewClient
    // (acr.browser.lightning.view.LightningWebClient), so Chromium's tab
    // classes do not exist here. Every main-frame navigation reaches
    // onPageStarted / doUpdateVisitedHistory / onPageFinished; SPA
    // pushState changes that skip those callbacks are caught by a light
    // getUrl() poller, same idea as the Chromium path.
    //
    // Delivery differs from Chromium: instead of navigating to a data:
    // page (which would show a huge data: URL in Lightning's address bar
    // and corrupt its back history), paint a full-screen overlay into the
    // current document with evaluateJavascript. The overlay is built with
    // createElement/textContent, so Trusted Types does not block it, and
    // the Back button leaves the Short through normal history.
    // =====================================================================

    private const val LIGHTNING_WEB_CLIENT =
        "acr.browser.lightning.view.LightningWebClient"

    @Volatile private var webViewHooked = false
    private val liveWebViews = ArrayList<WeakReference<Any>>()
    private val lastWebViewInjectMs = HashMap<Int, Long>()
    private val lastWebViewInjectUrl = HashMap<Int, String?>()
    @Volatile private var webViewPollerStarted = false

    private fun installWebViewBrowserHooks(classLoader: ClassLoader, target: Target) {
        val clientClass = runCatching {
            Class.forName(LIGHTNING_WEB_CLIENT, false, classLoader)
        }.onFailure {
            log("ReelsBlock: 1DM WebViewClient not found (version drift): ${it.message}")
        }.getOrNull() ?: return

        if (webViewHooked) return

        var installed = 0
        for (m in clientClass.declaredMethods) {
            if (m.isBridge || m.isSynthetic) continue
            val isPageEvent = when (m.name) {
                "onPageStarted", "onPageFinished", "doUpdateVisitedHistory" ->
                    m.parameterCount >= 2
                else -> false
            }
            if (!isPageEvent) continue
            hookMethod(m, GateInterceptor(::webViewPageEvent))
            installed++
        }
        if (installed == 0) {
            log("ReelsBlock: 1DM navigation callbacks not found (version drift)")
            return
        }

        startWebViewPoller()
        webViewHooked = true
        log("ReelsBlock: 1DM/1DM+ reel URLs are being blocked")
    }

    /** WebViewClient callbacks: (WebView, String, …) with the URL at index 1. */
    private fun webViewPageEvent(chain: XposedInterface.Chain): Any? {
        val result = chain.proceed()
        try {
            val view = chain.getArg(0) as? WebView ?: return result
            // Track every WebView, not only blocked ones: the poller needs
            // the instance to catch a later SPA pushState navigation.
            rememberWebView(view)
            val url = chain.getArg(1) as? String
            if (!url.isNullOrEmpty() && browserUrlBlocked(url)) {
                webViewInject(view, url)
            } else if (!url.isNullOrEmpty()) {
                runCatching { cssInjectIntoWebView(view, url) }
                    .onFailure { log("ReelsBlock: 1DM css inject failed: $it") }
            }
        } catch (t: Throwable) {
            log("ReelsBlock: 1DM url check failed: $t")
        }
        return result
    }

    /** Tracks a live WebView for the poller (UI thread only). */
    private fun rememberWebView(view: WebView) {
        for (ref in liveWebViews) if (ref.get() === view) return
        liveWebViews.add(WeakReference(view))
    }

    /** Paints the blocked overlay on [view] for [url], throttled. */
    private fun webViewInject(view: WebView, url: String) {
        val js = webViewBlockJsFor(url) ?: return
        val now = SystemClock.uptimeMillis()
        val key = System.identityHashCode(view)
        val last = lastWebViewInjectMs[key] ?: 0L
        if (now - last < 2500) return
        if (lastWebViewInjectUrl[key] == url && now - last < 5000) return
        lastWebViewInjectMs[key] = now
        lastWebViewInjectUrl[key] = url
        mainHandler.post {
            runCatching { view.evaluateJavascript(js, null) }
                .onFailure { log("ReelsBlock: 1DM block failed: $it") }
        }
    }

    /** Re-checks every known WebView on the main thread (SPA url changes). */
    private fun startWebViewPoller() {
        if (webViewPollerStarted) return
        webViewPollerStarted = true
        val poll = object : Runnable {
            override fun run() {
                try {
                    val iter = liveWebViews.iterator()
                    while (iter.hasNext()) {
                        val view = iter.next().get() as? WebView
                        if (view == null) {
                            iter.remove()
                            continue
                        }
                        val url = runCatching { view.url }.getOrNull()
                        if (!url.isNullOrEmpty() && browserUrlBlocked(url)) {
                            webViewInject(view, url)
                        }
                    }
                } catch (t: Throwable) {
                    log("ReelsBlock: 1DM poll failed: $t")
                }
                mainHandler.postDelayed(this, 2000)
            }
        }
        mainHandler.postDelayed(poll, 3000)
    }

    private fun cssInjectIntoChromeTab(tab: Any, url: String) {
        val host = CssFilterEngine.hostOf(url) ?: return
        if (!CssFilterEngine.hasRulesFor(host)) return
        val js = CssFilterEngine.buildJs(host) ?: return
        val loadUrl = browserTabLoadUrl ?: return
        val ctor = browserLoadParamsCtor ?: return
        val payload = "javascript:" + Uri.encode(js)
        val params = runCatching {
            if (ctor.parameterTypes.size == 1) {
                ctor.newInstance(payload)
            } else if (browserLoadParamsIntFirst) {
                ctor.newInstance(0, payload)
            } else {
                ctor.newInstance(payload, 0)
            }
        }.getOrNull() ?: return
        mainHandler.post {
            runCatching { loadUrl.invoke(tab, params) }
                .onFailure { log("ReelsBlock: chrome css inject failed: $it") }
        }
    }

    private fun cssInjectIntoFirefox(session: Any, url: String) {
        val host = CssFilterEngine.hostOf(url) ?: return
        if (!CssFilterEngine.hasRulesFor(host)) return
        val js = CssFilterEngine.buildJs(host) ?: return
        val loadUri = geckoSessionLoadUri ?: run {
            log("ReelsBlock: GeckoSession.loadUri not resolved")
            return
        }
        val payload = "javascript:" + Uri.encode(js)
        mainHandler.post {
            runCatching { loadUri.invoke(session, payload) }
                .onFailure { log("ReelsBlock: firefox css inject failed: $it") }
        }
    }

    private fun cssInjectIntoWebView(view: WebView, url: String) {
        val host = CssFilterEngine.hostOf(url) ?: return
        if (!CssFilterEngine.hasRulesFor(host)) return
        val js = CssFilterEngine.buildJs(host) ?: return
        log("ReelsBlock: css inject webview host=$host len=${js.length}")
        mainHandler.post {
            runCatching { view.evaluateJavascript(js, null) }
                .onFailure { log("ReelsBlock: css inject failed: $it") }
        }
    }


    /**
     * Self-contained overlay for a WebView page. Repeated calls are
     * harmless: the marker id makes the script a no-op once installed.
     */
    private fun webViewBlockJsFor(url: String): String? {
        if (!browserUrlBlocked(url)) return null
        val isShorts = BROWSER_SHORTS_RE.containsMatchIn(url)
        val host = runCatching {
            java.net.URI(url).host?.removePrefix("www.") ?: ""
        }.getOrDefault("")
        val root = if (host.isNotEmpty()) "https://$host/" else "about:blank"
        val title = if (isShorts) "Shorts are blocked here" else "Reels are blocked here"
        val sub = if (host.isNotEmpty()) "ReelsBlock \u00b7 $host" else "ReelsBlock"
        return """
            (function(){
              try{
                var media=document.querySelectorAll('video,audio');
                for(var i=0;i<media.length;i++){
                  try{media[i].pause();media[i].muted=true;}catch(e){}
                }
              }catch(e){}
              var id='reelsblock-block';
              if(document.getElementById(id)) return;
              var dark=!!(window.matchMedia&&window.matchMedia('(prefers-color-scheme: dark)').matches);
              var bg=dark?'#101418':'#f8f9fa';
              var fg=dark?'#e8eaed':'#1a1c1e';
              var subc=dark?'#9aa0a6':'#5f6368';
              var o=document.createElement('div');
              o.id=id;
              o.style.cssText='position:fixed;inset:0;z-index:2147483647;background:'+bg+';color:'+fg+';display:flex;flex-direction:column;align-items:center;justify-content:center;gap:10px;font-family:system-ui,Roboto,sans-serif;text-align:center;padding:24px;overflow:hidden';
              var t=document.createElement('div');
              t.textContent='$title';
              t.style.cssText='font-size:20px;font-weight:600';
              var s=document.createElement('div');
              s.textContent='$sub';
              s.style.cssText='font-size:13px;color:'+subc;
              var b=document.createElement('button');
              b.textContent='Back';
              b.style.cssText='margin-top:14px;padding:10px 22px;border:0;border-radius:999px;background:#1f6feb;color:#fff;font-size:14px';
              b.onclick=function(){
                var x=document.getElementById(id); if(x) x.remove();
                if(history.length>1){history.back();}else{location.href='$root';}
              };
              o.appendChild(t);o.appendChild(s);o.appendChild(b);
              (document.documentElement||document.body).appendChild(o);
            })();
        """.trimIndent()
    }

    // =====================================================================
    // Firefox — GeckoView (Fenix)
    //
    // Firefox is neither Chromium (no tab delegate / TabImpl) nor a WebView
    // shell (no android.webkit.WebViewClient): Fenix renders with GeckoView
    // and installs its listeners through the public GeckoView SDK —
    // GeckoSession.setNavigationDelegate(NavigationDelegate) and
    // setProgressDelegate(ProgressDelegate). Both setters are hooked and the
    // incoming listener is wrapped in a java.lang.reflect.Proxy, which gives
    // us every main-frame load (onLoadRequest), redirect, History-API SPA URL
    // change (onLocationChange) and committed page start (onPageStart) without
    // relying on any Fenix class name.
    //
    // A blocked load is DENIED before the reel document commits, then a
    // self-contained data: page is loaded with REPLACE_HISTORY so Back skips
    // the reel, and with BYPASS_LOAD_URI_DELEGATE so Fenix's own URL policy
    // cannot refuse the data: document.
    // =====================================================================

    private const val GECKO_SESSION_CLASS = "org.mozilla.geckoview.GeckoSession"
    private const val GECKO_LOADER_CLASS = "org.mozilla.geckoview.GeckoSession\$Loader"
    private const val GECKO_RESULT_CLASS = "org.mozilla.geckoview.GeckoResult"
    private const val GECKO_NAV_DELEGATE_CLASS =
        "org.mozilla.geckoview.GeckoSession\$NavigationDelegate"
    private const val GECKO_PROGRESS_DELEGATE_CLASS =
        "org.mozilla.geckoview.GeckoSession\$ProgressDelegate"
    private const val GECKO_REQUEST_CLASS =
        "org.mozilla.geckoview.GeckoSession\$NavigationDelegate\$LoadRequest"

    /** GeckoSession.Loader flags (GeckoView public SDK constants). */
    private const val GECKO_LOAD_FLAGS_REPLACE_HISTORY = 64
    private const val GECKO_LOAD_FLAGS_BYPASS_LOAD_URI_DELEGATE = 128

    @Volatile private var geckoLoaderCtor: Constructor<*>? = null
    @Volatile private var geckoLoaderData: Method? = null
    @Volatile private var geckoLoaderFlags: Method? = null
    @Volatile private var geckoSessionLoad: Method? = null
    @Volatile private var geckoSessionLoadUri: Method? = null
    @Volatile private var geckoDeny: Method? = null
    @Volatile private var geckoRequestUri: Field? = null
    @Volatile private var firefoxHooked = false

    private val geckoLastInjectMs = HashMap<Int, Long>()
    private val geckoLastInjectUrl = HashMap<Int, String?>()

    private fun installFirefoxHooks(classLoader: ClassLoader, target: Target) {
        val sessionClass = runCatching {
            Class.forName(GECKO_SESSION_CLASS, false, classLoader)
        }.onFailure {
            log("ReelsBlock: GeckoSession not found (version drift): ${it.message}")
        }.getOrNull() ?: return

        val navDelegate = runCatching {
            Class.forName(GECKO_NAV_DELEGATE_CLASS, false, classLoader)
        }.onFailure {
            log("ReelsBlock: GeckoView NavigationDelegate missing (version drift): ${it.message}")
        }.getOrNull() ?: return
        val progressDelegate = runCatching {
            Class.forName(GECKO_PROGRESS_DELEGATE_CLASS, false, classLoader)
        }.getOrNull()

        resolveGeckoAnchors(sessionClass, classLoader)

        if (firefoxHooked) return

        // Every main-frame load, redirect and SPA URL change flows through
        // the navigation delegate Fenix installs here.
        val setNav = findDeclaredUpward(sessionClass, "setNavigationDelegate", 1)
        if (setNav != null) {
            hookMethod(setNav, GateInterceptor { chain ->
                val delegate = chain.getArg(0)
                if (delegate == null || isGeckoProxy(delegate)) {
                    chain.proceed()
                } else {
                    chain.proceed(arrayOf<Any?>(wrapGeckoDelegate(delegate, navDelegate)))
                }
            })
        } else {
            log("ReelsBlock: GeckoSession.setNavigationDelegate not found (version drift)")
        }

        // Backstop for paths that commit without a navigation decision.
        if (progressDelegate != null) {
            val setProgress = findDeclaredUpward(sessionClass, "setProgressDelegate", 1)
            if (setProgress != null) {
                hookMethod(setProgress, GateInterceptor { chain ->
                    val delegate = chain.getArg(0)
                    if (delegate == null || isGeckoProxy(delegate)) {
                        chain.proceed()
                    } else {
                        chain.proceed(
                            arrayOf<Any?>(wrapGeckoDelegate(delegate, progressDelegate)),
                        )
                    }
                })
            }
        }

        firefoxHooked = true
        log("ReelsBlock: Firefox reel URLs are being blocked")
    }

    /** Resolves the reflection anchors once per process. */
    private fun resolveGeckoAnchors(sessionClass: Class<*>, classLoader: ClassLoader) {
        runCatching {
            val loaderClass = Class.forName(GECKO_LOADER_CLASS, false, classLoader)
            geckoLoaderCtor = loaderClass.getDeclaredConstructor()
            // The byte overload base64-encodes the payload: the text overload
            // emits the raw HTML, and the first '#' of the CSS in the page is
            // then parsed as the data: URL fragment (the document truncates).
            geckoLoaderData = loaderClass.getMethod(
                "data", ByteArray::class.java, String::class.java,
            )
            geckoLoaderFlags = loaderClass.getMethod("flags", Int::class.javaPrimitiveType)
            geckoSessionLoad = sessionClass.getMethod("load", loaderClass)
            geckoSessionLoadUri = sessionClass.getMethod("loadUri", String::class.java)
        }.onFailure { log("ReelsBlock: GeckoView loader anchors missing (version drift): $it") }

        runCatching {
            val resultClass = Class.forName(GECKO_RESULT_CLASS, false, classLoader)
            geckoDeny = resultClass.declaredMethods.firstOrNull {
                it.name == "deny" && it.parameterCount == 0 &&
                    Modifier.isStatic(it.modifiers)
            }
        }.onFailure { log("ReelsBlock: GeckoResult.deny missing (version drift): $it") }
        if (geckoDeny == null) {
            log("ReelsBlock: GeckoResult.deny missing (version drift)")
        }

        runCatching {
            val requestClass = Class.forName(GECKO_REQUEST_CLASS, false, classLoader)
            geckoRequestUri = requestClass.getField("uri")
        }.onFailure { log("ReelsBlock: GeckoView LoadRequest.uri missing (version drift): $it") }
    }

    /** True when [delegate] is already one of our wrappers. */
    private fun isGeckoProxy(delegate: Any): Boolean =
        Proxy.isProxyClass(delegate.javaClass) &&
            Proxy.getInvocationHandler(delegate) is GeckoDelegateHandler

    private fun wrapGeckoDelegate(delegate: Any, iface: Class<*>): Any {
        return Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface),
            GeckoDelegateHandler(delegate),
        )
    }

    /**
     * Routes a wrapped GeckoView delegate call through the block check.
     * Returns [GECKO_FORWARD] when the call must reach Firefox's own listener.
     */
    fun geckoDelegateCall(methodName: String, args: Array<out Any?>?): Any? {
        val session = args?.getOrNull(0) ?: return GECKO_FORWARD
        when (methodName) {
            "onLoadRequest" -> {
                val url = geckoRequestUrl(args.getOrNull(1))
                if (url != null && browserUrlBlocked(url)) {
                    geckoShowBlockedPage(session, url)
                    return geckoDeny?.let { runCatching { it.invoke(null) }.getOrNull() }
                        ?: GECKO_FORWARD
                }
            }
            "onLocationChange", "onPageStart" -> {
                val url = args.getOrNull(1) as? String
                if (!url.isNullOrEmpty() && browserUrlBlocked(url)) {
                    geckoShowBlockedPage(session, url)
                    // Swallow the reel URL update; the next location event is
                    // the blocked page queued on the main thread.
                    return null
                }
                if (!url.isNullOrEmpty()) {
                    runCatching { cssInjectIntoFirefox(session, url) }
                        .onFailure { log("ReelsBlock: firefox css inject failed: $it") }
                }
            }
        }
        return GECKO_FORWARD
    }

    private fun geckoRequestUrl(request: Any?): String? {
        if (request == null) return null
        val field = geckoRequestUri ?: return null
        return runCatching { field.get(request) as? String }.getOrNull()
    }

    /** Replaces a blocked reel URL with the self-contained block page. */
    private fun geckoShowBlockedPage(session: Any, url: String) {
        val now = SystemClock.uptimeMillis()
        val key = System.identityHashCode(session)
        val last = geckoLastInjectMs[key] ?: 0L
        if (now - last < 2_500) return
        if (geckoLastInjectUrl[key] == url && now - last < 5_000) return
        geckoLastInjectMs[key] = now
        geckoLastInjectUrl[key] = url

        val root = runCatching {
            java.net.URI(url).host?.removePrefix("www.")?.let { "https://$it/" }
        }.getOrNull()
        val html = browserBlockPageFor(url, backSteps = 1, fallbackRoot = root)
        mainHandler.post {
            runCatching { loadGeckoBlockPage(session, html) }
                .onFailure { log("ReelsBlock: Firefox block failed: $it") }
        }
    }

    /**
     * Loads [html] through GeckoSession.Loader. REPLACE_HISTORY makes Back
     * skip the blocked reel; BYPASS_LOAD_URI_DELEGATE keeps Firefox's own URL
     * policy from refusing the data: document.
     */
    private fun loadGeckoBlockPage(session: Any, html: String) {
        val ctor = geckoLoaderCtor
        val data = geckoLoaderData
        val flags = geckoLoaderFlags
        val load = geckoSessionLoad
        if (ctor != null && data != null && flags != null && load != null) {
            val loader = ctor.newInstance()
            data.invoke(loader, html.toByteArray(Charsets.UTF_8), "text/html")
            flags.invoke(
                loader,
                GECKO_LOAD_FLAGS_REPLACE_HISTORY or
                    GECKO_LOAD_FLAGS_BYPASS_LOAD_URI_DELEGATE,
            )
            load.invoke(session, loader)
            return
        }
        // Fallback: plain data: URL navigation (no history replacement).
        session.javaClass
            .getMethod("loadUri", String::class.java)
            .invoke(session, "data:text/html;charset=utf-8," + Uri.encode(html))
    }

    // -------- hook helpers --------

    private fun hookMethod(m: Executable, interceptor: XposedInterface.Hooker) {
        runCatching {
            xposed?.hook(m)?.intercept(interceptor)
        }.onFailure { log("ReelsBlock: hook failed on ${m.name}: $it") }
    }

    private fun hookMethodAtOn(
        clazz: Class<*>,
        name: String,
        paramCount: Int,
        attach: (Method) -> Unit,
    ) {
        val m = findDeclaredUpward(clazz, name, paramCount)
        if (m == null) {
            log("ReelsBlock: '$name' hook unavailable on ${clazz.name}")
            return
        }
        attach(m)
    }

    // -------- reflective helpers --------

    /** First declared method with [name] and [paramCount], walking up the hierarchy. */
    private fun findDeclaredUpward(clazz: Class<*>, name: String, paramCount: Int): Method? {
        var c: Class<*>? = clazz
        while (c != null && c != Object::class.java) {
            val found = c!!.declaredMethods.firstOrNull {
                it.name == name && it.parameterCount == paramCount
            }
            if (found != null) return found
            c = c.superclass
        }
        return null
    }
}
