package app.movy.shell;

import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.os.SystemClock;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Toast;

import android.graphics.Color;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;

import androidx.activity.OnBackPressedCallback;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.getcapacitor.BridgeActivity;

import app.movy.adblock.AdblockEngine;
import app.movy.adblock.AdblockSwitch;
import app.movy.adblock.AdblockWebViewClient;
import app.movy.adblock.BlockStats;
import app.movy.adblock.CosmeticBridge;

public class MainActivity extends BridgeActivity {
    private ShellConfig cfg;
    private NavRules rules;
    private BlockStats stats;
    private ShellWebChromeClient chrome;
    /** TV: "Exit Movy?" (BACK at the root); focus starts on Stay, a second BACK or OK on Exit leaves. */
    private IosAlert exitAlert;
    private volatile long lastUserFsExitMs = -10_000;
    private String fallbackScript;
    private Prefs prefs;
    private SourceRepository repo;
    private LaunchController launch;
    private LoadingUi loadingUi;
    private boolean clearHistoryOnFinish;
    /** A switch cover never stays longer than this without a paint signal. */
    private static final long SCREEN_CAP_MS = 15_000;
    private final LeavePlayerGate leaveGate = new LeavePlayerGate();
    private final Runnable screenGiveUp = () -> { if (loadingUi != null) loadingUi.hideScreen(); };
    private CookiePersistence cookies;
    private SourceHealth health;
    private Failover failover;
    private IslandController island;
    private TvDrawerController drawer;
    private TvSearchController search;
    private SettingsSheet settings;
    private TvController tvKeys;
    private TvHint tvHint;
    private TvIdle tvIdle;
    private SourcePreloader preloader;
    private android.content.BroadcastReceiver volumeReceiver;
    private TvLifecycle lifecycle;
    private app.movy.shell.AssetCacheInterceptor assetCache;
    private ShellInterceptor shell;
    /** TV: refreshes the other sources' shells while a video plays smoothly. */
    private PlaybackWarmup warmup;
    /** TV: Movy's own watch records and the open Watch History screen. */
    private WatchRecorder watch;
    private WatchHistoryView historyView;
    private String shellUpdatePending;
    private final java.util.Set<String> shellRefreshed = new java.util.HashSet<>();
    /** Top-level URL of the page, readable from WebView binder threads (TvBridge). */
    private volatile String pageUrl = "";
    /** 32-bit, low-RAM or quad-core TVs: no hidden pages in parallel with the visible one, longer stall window. */
    private boolean lowEnd;

    private static boolean detectLowEnd(android.content.Context ctx) {
        android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(ACTIVITY_SERVICE);
        boolean lowRam = am != null && am.isLowRamDevice();
        return PreloadPolicy.isLowEnd(lowRam, android.os.Process.is64Bit(), Runtime.getRuntime().availableProcessors());
    }

    /** True for a page of one of the configured sources (never the shell's local start page). */
    private boolean isSourcePage(String url) {
        return PreloadPolicy.isSourcePage(url, url != null && repo.config().sourceForUrl(url) != null);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        cfg = ShellConfig.load(this);
        lowEnd = cfg.tv && detectLowEnd(this);
        if (cfg.tv) Log.i("MovySourcePreload", "device class: " + (lowEnd ? "low-end (serial warm-up)" : "standard"));
        if (cfg.tv) TvLifecycle.trimColdStart(this); // before the WebView exists: stream segments never pile up
        applyRestOrientation();
        stats = new BlockStats(cfg.debug);
        prefs = new Prefs(this);
        AdblockSwitch.set(cfg.adblockEnabled && prefs.adblockEnabled());
        LiveConfig defaults = Defaults.load(this);
        LiveConfig initial = defaults;
        String lastGood = prefs.lastGoodRemote();
        if (lastGood != null) {
            try {
                initial = LiveConfig.merge(defaults, lastGood, UrlDecoder.IDENTITY);
            } catch (IllegalArgumentException e) {
                Log.i("MovyRemote", "cached remote config ignored: " + e.getMessage());
            }
        }
        repo = new SourceRepository(prefs, initial);
        if (cfg.tv && prefs.tvResumeId() != null) {
            repo.seedResume(prefs.tvResumeId(), prefs.tvResumeUrl());
            prefs.clearTvResume();
        }
        String[] link = WatchRecorder.parseLink(getIntent());
        if (cfg.tv && link != null && repo.urlFor(link[0], link[1]) != null) repo.seedResume(link[0], repo.urlFor(link[0], link[1]));
        rules = new NavRules(initial.recommended().url, initial.allAllowedHosts(), cfg.authHosts, cfg.externalLinks);
        applyHosts(initial);
        repo.addListener(new SourceRepository.Listener() {
            @Override public void onConfigChanged(LiveConfig config) {
                applyHosts(config);
                reloadTvProfile();
            }
            @Override public void onActiveSourceChanged(Source active) { }
        });
        RemoteApplier applier = new RemoteApplier(defaults, repo::config, repo::update, prefs::setLastGoodRemote,
                line -> Log.i("MovyRemote", line));
        if (cfg.adblockEnabled) AdblockEngine.load(this); // background thread; never blocks startup
        Fonts.init(getAssets()); // Geist (design system) before any native view is built
        super.onCreate(savedInstanceState);
        if (BuildConfig.MOVY_REMOTE) RemoteBackends.start(this, applier, BuildConfig.MOVY_REMOTE_PARAM, cfg.tv, cfg.debug, prefs.instanceId());
    }

    /** Phones are portrait outside fullscreen video; tablets follow the rotation setting; TV keeps its manifest orientation. */
    private void applyRestOrientation() {
        if (cfg == null || cfg.tv) return;
        boolean phone = OrientationPolicy.isPhone(getResources().getConfiguration().smallestScreenWidthDp);
        setRequestedOrientation(OrientationPolicy.forState(phone, false));
    }

    /** Navigation allowlist = union of all enabled sources' hosts + extraAllowedHosts (live). */
    private void applyHosts(LiveConfig c) {
        rules.update(c.allAllowedHosts(), c.startHosts(), c.authHosts);
        DohRescue.setHosts(c.dohHosts);
        if (cfg.tv) DohRescue.warm();
    }

    /** Source API for the Island (W5b). */
    public SourceRepository sources() {
        return repo;
    }

    public Prefs prefs() {
        return prefs;
    }

    public StorageManager storage() {
        return new StorageManager(this);
    }

    public ErrorPanel errorPanel() {
        return launch.errorPanel();
    }

    @Override
    public void setContentView(int layoutResID) {
        super.setContentView(layoutResID);
        // Earliest point where the WebView exists but Capacitor has not started loading yet.
        WebView wv = findViewById(com.getcapacitor.android.R.id.webview);
        if (wv != null && cfg != null) fallbackScript = CosmeticBridge.install(this, wv, cfg.cosmetic, cfg.tv, rules, stats, cfg.debug);
    }

    @Override
    protected void load() {
        super.load();
        WebView wv = bridge.getWebView();
        configureSettings(wv);
        // Capacitor installs a global java.net.CookieHandler that wraps the WebView's CookieManager (and drops session
        // cookies in its plugin load/destroy). The shell does not use it; it only gets in the way of HTTP clients such as Firebase.
        java.net.CookieHandler.setDefault(null);
        cookies = new CookiePersistence(this);
        cookies.restore(); // session cookies lost by a process kill, before the first load
        AdblockWebViewClient client = new AdblockWebViewClient(bridge, cfg, rules, stats);
        client.setFallbackScript(fallbackScript);
        assetCache = AssetCacheInterceptor.create(this, cfg);
        client.setAssetCache(assetCache);
        if (cfg.tv) {
            shell = ShellInterceptor.create(this, repo, assetCache, cfg.debug, (id, url) -> runOnUiThread(() -> onShellUpdateReady(id)));
            client.setShell(shell);
            if (shell != null && assetCache != null) assetCache.setOnClear(shell::clear);
        }
        bridge.setWebViewClient(client);
        wv.setBackgroundColor(Color.parseColor(cfg.backgroundColor));
        loadingUi = new LoadingUi(this);
        chrome = new ShellWebChromeClient(bridge, this, cfg, rules, stats, loadingUi);
        wv.setWebChromeClient(chrome);
        // TV has no offline or download features: without a listener the WebView ignores download requests.
        if (!cfg.tv) wv.setDownloadListener(new DownloadHandler(this));
        setupSystemBars();
        launch = new LaunchController(this, repo, prefs, getString(R.string.app_name), BuildConfig.MOVY_REMOTE, cfg.tv);
        health = new SourceHealth(repo);
        failover = new Failover(this, repo, health, launch, suggested -> {
            island.onFailureShown(suggested);
            if (drawer != null && suggested != null) drawer.openSourcesFor(suggested.id);
        });
        settings = new SettingsSheet(this, repo, prefs, stats, health, () -> bridge.getWebView(), cfg.adblockEnabled,
                getString(R.string.app_name), cfg.tv);
        island = new IslandController(this, repo, prefs, health, launch, cfg.tv, settings::show,
                () -> bridge.getWebView().requestFocus());
        if (cfg.tv) {
            preloader = new SourcePreloader(this, repo, prefs, assetCache, shell, wv.getSettings().getUserAgentString(),
                    () -> runOnUiThread(() -> launch.onWarmupDone()));
            // A low-end TV never loads hidden pages in parallel with the visible one, so it has no first-run warm-up wait.
            launch.setFirstRunWarmup(!lowEnd && assetCache != null && !prefs.everWarmed());
        }
        if (cfg.tv) failover.setLowEnd(lowEnd);
        chrome.setFullscreenListener(on -> {
            island.onFullscreen(on);
            if (drawer != null) drawer.refresh();
            if (preloader == null) return;
            if (on) preloader.pause(); // a player is starting: free the bandwidth and the hidden page
            else preloader.resumeWhenIdle();
        });
        if (cfg.tv) setupTv();
        loadingUi.setProgressListener(p -> {
            launch.onProgress(p);
            failover.onProgress(p);
        });
        client.setEvents(new PageEvents() {
            @Override public void onUrl(String url) {
                pageUrl = url;
                repo.rememberUrl(url);
                island.onUrl(url);
            }
            @Override public void onPageStarted(String url) {
                if (url != null) pageUrl = url;
                loadingUi.navigationStarted();
                failover.onLoadStarted();
                // A low-end TV gives the visible page the whole CPU and network while it loads.
                if (lowEnd && preloader != null && isSourcePage(url)) preloader.pause();
            }
            @Override public void onPageCommitVisible(String url) { failover.onAlive(); }
            @Override public void onPageFinished(String url) {
                loadingUi.navigationFinished();
                failover.onAlive();
                boolean sourcePage = isSourcePage(url);
                // The shell's own local start page finishing is not the source loading: the warm-up waits for the real page.
                if (preloader != null && sourcePage) {
                    preloader.onActivePageFinished(lowEnd);
                    if (lowEnd) preloader.resumeWhenIdle();
                }
                // A slow page that arrived after the watchdog fired: drop the stale "isn't responding" panel.
                if (sourcePage && launch.errorPanel().isShowing()) launch.errorPanel().hide();
                refreshActiveShell();
                if (cfg.debug && assetCache != null) Log.i("MovyAssetCache", assetCache.statsLine());
                if (tvIdle != null) {
                    tvIdle.touch();
                    if (tvIdle.isIdle()) setPageIdle(true);
                }
                if (tvHint != null) Log.i(KillLog.TAG, "tvhint: finished home=" + island.isHomeNow() + " exp=" + island.isExpanded());
                if (tvHint != null && island.isHomeNow() && !island.isExpanded() && !launch.isChooserShowing()) tvHint.onHomeLoaded();
                StorageManager.flushCookies();
                snapshotCookies();
                if (clearHistoryOnFinish) {
                    clearHistoryOnFinish = false;
                    bridge.getWebView().clearHistory();
                }
            }
            @Override public void onMainFrameError() { failover.onFailure(); }
        });
        repo.setLoader((source, url) -> {
            StorageManager.flushCookies();
            clearHistoryOnFinish = true;
            loadingUi.begin();
            if (cfg.tv && !launch.isStartFlow()) {
                loadingUi.showScreen(getString(R.string.movy_opening_source, source.name));
                bridge.getWebView().removeCallbacks(screenGiveUp);
                bridge.getWebView().postDelayed(screenGiveUp, SCREEN_CAP_MS);
            }
            failover.onLoadStarted();
            bridge.getWebView().loadUrl(url);
        });
        if (cfg.debug) launch.setDebugHold(getIntent().getLongExtra("movy_hold_splash", 0));
        launch.start();
        if (preloader != null && PreloadPolicy.warmInParallel(launch.isFirstRunWarmup(), lowEnd)) preloader.startNow();
        health.refreshNow(); // background; the dots fill in as results arrive
        handleDebugIntent(getIntent());
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                onBack();
            }
        });
    }

    /** Content sits below the system bars (status bar visible); TV is always immersive. */
    private void setupSystemBars() {
        View content = findViewById(android.R.id.content);
        int bg = Color.parseColor(cfg.backgroundColor);
        content.setBackgroundColor(bg);
        ViewCompat.setOnApplyWindowInsetsListener(content, (v, insets) -> {
            if (cfg.tv && insets.isVisible(WindowInsetsCompat.Type.systemBars())) v.post(this::applyImmersive);
            if (chrome != null && chrome.isFullscreen()) {
                v.setPadding(0, 0, 0, 0);
            } else {
                Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
                Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            }
            return WindowInsetsCompat.CONSUMED;
        });
        boolean dark = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)) < 128;
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        c.setAppearanceLightStatusBars(!dark);
        c.setAppearanceLightNavigationBars(!dark);
        if (cfg.tv) applyImmersive();
        ViewCompat.requestApplyInsets(content);
    }

    /** TV: no system bars, ever. Called on resume, focus, dialogs, IME close, fullscreen exit and whenever bars show up. */
    void applyImmersive() {
        if (cfg != null && cfg.tv) TvImmersive.apply(getWindow());
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();
    }

    @Override
    public void onResume() {
        super.onResume();
        applyImmersive();
    }

    public app.movy.shell.AssetCacheInterceptor assetCache() {
        return assetCache;
    }

    private void reloadTvProfile() {
        if (!cfg.tv || bridge == null || bridge.getWebView() == null) return;
        bridge.getWebView().evaluateJavascript("window.__movyTv&&window.__movyTv.reloadProfile&&window.__movyTv.reloadProfile()", null);
    }

    /** A new build of a source's site is stored locally with its assets: apply it when that cannot disturb anything. */
    private void onShellUpdateReady(String sourceId) {
        shellUpdatePending = sourceId;
        applyShellUpdateIfSafe();
    }

    /** Safe = this source's shell page is up, idle, not in a player and not in fullscreen. Otherwise it applies at the next load. */
    private void applyShellUpdateIfSafe() {
        String id = shellUpdatePending;
        Source active = repo.active();
        WebView wv = bridge == null ? null : bridge.getWebView();
        if (id == null || shell == null || wv == null || active == null || !id.equals(active.id)) return;
        if (chrome != null && chrome.isFullscreen()) return;
        if (!shell.isShellUrl(pageUrl) || tvIdle == null || !tvIdle.isIdle() || launch.isChooserShowing()) return;
        wv.evaluateJavascript("(window.__movyTv&&window.__movyTv.isPlayerActive)?window.__movyTv.isPlayerActive(false):false", v -> {
            if ("true".equals(v) || shellUpdatePending == null) return;
            shellUpdatePending = null;
            if (cfg.debug) Log.i(KillLog.TAG, "shell: applying new build of " + id + " (reload while idle)");
            wv.reload();
        });
    }

    /** Once per process and source: stores every shell route of the source the user is on (the others are done by the preloader). */
    private void refreshActiveShell() {
        Source a = repo.active();
        if (shell == null || a == null || !shellRefreshed.add(a.id)) return;
        shell.refreshSource(a);
    }

    /** tvshell.js reported how a page served from a local snapshot booted; a failed one is never served again and live loads. */
    private void onShellBoot(boolean ok) {
        if (shell == null || !shell.onBoot(ok)) return;
        Log.i(KillLog.TAG, "shell: snapshot failed its boot check, reloading from the live site");
        if (bridge != null && bridge.getWebView() != null) bridge.getWebView().reload();
    }

    /** tvpaint.js: the page at {@code url} painted its first content. Lifts the switch cover and lets the start screen open. */
    private void onPagePainted(String url) {
        if (bridge == null || bridge.getWebView() == null) return;
        String id = PaintLedger.accept(repo.config(), url, pageUrl); // not a late report of the previous page, not an ad frame
        if (id == null) return;
        bridge.getWebView().removeCallbacks(screenGiveUp);
        loadingUi.hideScreen();
        if (drawer != null) drawer.refresh();
        launch.onPagePainted(id);
    }

    private void setPageIdle(boolean idle) {
        if (idle) applyShellUpdateIfSafe();
        if (bridge == null || bridge.getWebView() == null) return;
        bridge.getWebView().evaluateJavascript("window.__movyTv&&window.__movyTv.idle&&window.__movyTv.idle(" + idle + ")", null);
    }

    private void configureSettings(WebView wv) {
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setAllowFileAccess(false);
        if (cfg.tv) {
            // TV renders the page at a wider layout width (profile viewportWidth, default 1280 CSS px) and scales it to fit.
            s.setUseWideViewPort(true);
            s.setLoadWithOverviewMode(true);
            wv.setVerticalScrollBarEnabled(false);
            wv.setHorizontalScrollBarEnabled(false);
        }
        s.setUserAgentString(cfg.userAgent != null ? cfg.userAgent : chromeLikeUserAgent(s.getUserAgentString()));
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(wv, true);
        wv.setFocusable(true);
        wv.requestFocus();
    }

    /** Drops the "; wv" marker and the "Version/x.y" token so sites treat the view like Chrome. */
    static String chromeLikeUserAgent(String ua) {
        return ua.replace("; wv", "").replaceAll("\\s*Version/\\d+(\\.\\d+)*", "");
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (chrome == null || !chrome.isFullscreen()) applyRestOrientation();
        if (chrome != null) chrome.onConfigurationChanged();
    }

    /** TV: the remote's keys are routed by {@link TvController} before the page sees them. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        // BACK in fullscreen is no longer marked as "user left" here: the page may consume it (close a menu), and the
        // real exit in backFromShell() records it.
        if (tvIdle != null && tvIdle.onKey(e)) return true; // first key after idle only wakes the screen
        if (cfg.tv && e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0
                && (e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP || e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN)
                && bridge != null && bridge.getWebView() != null) {
            // Volume keys wake a muted banner/trailer: the system still changes the volume, the page just stops being silent.
            bridge.getWebView().evaluateJavascript("window.__movyTv&&window.__movyTv.media&&window.__movyTv.media('unmute',0)", null);
        }
        if (search != null && search.handleKey(e)) return true; // the search keyboard owns the D-pad and BACK while it is up
        if (drawer != null && drawer.handleKey(e)) return true;
        if (tvKeys != null && tvKeys.dispatch(e)) return true;
        if (cfg.tv && e.getKeyCode() == KeyEvent.KEYCODE_BACK && chrome != null && chrome.isFullscreen()
                && tvKeys != null && !tvKeys.cursor().isActive() && !nativeOverlayOpen()) {
            // Chromium would exit fullscreen by itself on BACK, before the page can use it (close a menu, hide the controls).
            // The shell takes the key, acts on release, and asks the page first.
            if (e.getAction() == KeyEvent.ACTION_UP) onBack();
            return true;
        }
        if (tvKeys != null && tvKeys.trapPanelKeys(e)) return true;
        if (island != null && island.handleKey(e)) return true;
        return super.dispatchKeyEvent(e);
    }

    /** TV: the framework routes the remote's search key here when no view used it. */
    @Override
    public boolean onSearchRequested() {
        if (!cfg.tv) return super.onSearchRequested();
        if (!nativeOverlayOpen() && (chrome == null || !chrome.isFullscreen())) openSiteSearch();
        return true;
    }

    /**
     * Search key: the current site's search with the TV keyboard (tvdrawer.js). shortcut: one source only; the global
     * search overlay across all four (plan stage 6d) replaces this call once it exists.
     */
    private void openSiteSearch() {
        if (drawerBlocked() || bridge == null || bridge.getWebView() == null) return;
        bridge.getWebView().evaluateJavascript("window.__movyTv&&window.__movyTv.siteSearch&&window.__movyTv.siteSearch()", null);
    }

    /** Settings, the chooser, the error panel, the open drawer or the expanded Island is up: native views own BACK. */
    private boolean nativeOverlayOpen() {
        return exitShowing() || historyView != null || (settings != null && settings.isOpen()) || launch.isChooserShowing()
                || launch.errorPanel().isShowing() || (island != null && island.isExpanded())
                || (drawer != null && drawer.isOpen());
    }

    /** The native Watch History screen (drawer item on a source whose site has no history page). */
    private void showHistory() {
        if (watch == null || historyView != null) return;
        historyView = WatchHistoryView.show(findViewById(android.R.id.content), new WatchHistoryView(this,
                getString(R.string.movy_history), getString(R.string.movy_history_empty), watch.entries(),
                id -> { Source s = repo.config().find(id); return s == null ? null : s.name; },
                e -> {
                    hideHistory();
                    repo.openPath(e.source, e.path);
                }));
    }

    private void hideHistory() {
        if (historyView == null) return;
        historyView.close();
        historyView = null;
        if (bridge != null && bridge.getWebView() != null) bridge.getWebView().requestFocus();
    }

    private boolean exitShowing() {
        return exitAlert != null && !exitAlert.isDismissed();
    }

    /** Start screen, chooser, error panel, Settings or a source switch cover: the drawer's strip hides and it will not open. */
    private boolean drawerBlocked() {
        return launch.isChooserShowing() || launch.errorPanel().isShowing() || (settings != null && settings.isOpen())
                || (loadingUi != null && loadingUi.isScreenShown());
    }

    private void setupTv() {
        if (shell != null) warmup = new PlaybackWarmup(repo, shell::refreshSource, cfg.debug);
        watch = new WatchRecorder(this, prefs, repo, () -> pageUrl,
                () -> bridge == null || bridge.getWebView() == null ? null : bridge.getWebView().getTitle(), cfg.debug);
        ViewGroup content = findViewById(android.R.id.content);
        TvCursor cursor = new TvCursor(this, content, () -> bridge.getWebView());
        tvHint = new TvHint(this, prefs);
        tvKeys = new TvController(new TvController.Host() {
            @Override public boolean nativeOverlayActive() {
                return nativeOverlayOpen();
            }
            @Override public boolean isFullscreen() { return chrome != null && chrome.isFullscreen(); }
            @Override public void toggleIsland() {
                if (tvHint != null) tvHint.dismiss();
                if (settings != null && settings.isOpen()) return;
                drawer.menuKey();
            }
            @Override public void pickSlot(int slot) {
                if (launch.isChooserShowing() || (settings != null && settings.isOpen())) return;
                island.pickSlot(slot);
            }
            @Override public void media(String action, int seconds) {
                bridge.getWebView().evaluateJavascript("window.__movyTv&&window.__movyTv.media('" + action + "'," + seconds + ")", null);
            }
            @Override public boolean adjustBrightness(int dir) { return chrome != null && chrome.adjustBrightness(dir); }
            @Override public boolean trapKeys(KeyEvent ev) {
                if (exitShowing()) return TvFocusTrap.handle(ev, exitAlert);
                if (historyView != null) return TvFocusTrap.handle(ev, historyView);
                if (settings != null && settings.isOpen()) return settings.handleKey(ev);
                if (launch.isChooserShowing()) return TvFocusTrap.handle(ev, launch.chooserView());
                if (launch.errorPanel().isShowing()) return TvFocusTrap.handle(ev, launch.errorPanel());
                return false;
            }
            @Override public void search() { openSiteSearch(); }
            @Override public boolean deliver(KeyEvent ev) { return dispatchToPage(ev); }
        }, cursor, cfg.debug);
        TvBridge tvBridge = new TvBridge(repo::config, repo::active, () -> pageUrl,
                () -> runOnUiThread(this::injectGestureKey),
                json -> {
                    if (cfg.debug) Log.i("MovyMedia", json);
                    runOnUiThread(() -> {
                        if (warmup != null) warmup.onMedia(json);
                        if (watch != null) watch.onMedia(json);
                    });
                },
                () -> SystemClock.elapsedRealtime() - lastUserFsExitMs < 3000,
                () -> runOnUiThread(() -> launch.onAdapterReady()),
                () -> runOnUiThread(launch::debugShowChooser),
                sourceId -> runOnUiThread(() -> repo.openStart(sourceId)));
        setupDrawer(tvBridge);
        search = TvSearchController.install(this, repo, tvBridge, () -> bridge == null ? null : bridge.getWebView(), cfg.debug);
        tvBridge.setShellBoot(ok -> runOnUiThread(() -> onShellBoot(ok)));
        tvBridge.setDebug(cfg.debug);
        tvBridge.setSubtitleStyle(() -> prefs.subtitleSize() + "," + prefs.subtitleColour());
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_MESSAGE_LISTENER)) {
            // The paint signal is accepted from the main frame only: a frame cannot spoof it (the JS interface cannot tell frames apart).
            androidx.webkit.WebViewCompat.addWebMessageListener(bridge.getWebView(), "MovyTvPaint", java.util.Collections.singleton("*"),
                    (view, message, sourceOrigin, isMainFrame, reply) -> {
                        String url = message.getData();
                        if (isMainFrame && url != null && url.length() < 2048) onPagePainted(url);
                    });
        } else {
            tvBridge.setPainted(url -> runOnUiThread(() -> onPagePainted(url)));
        }
        tvBridge.setBuffering((token, on) -> runOnUiThread(() -> {
            loadingUi.setBuffering(token, on);
            if (warmup != null) warmup.onBuffering(on);
        }));
        bridge.getWebView().addJavascriptInterface(tvBridge, TvBridge.NAME);
        registerVolumeUnmute();
        lifecycle = new TvLifecycle(this, () -> bridge == null ? null : bridge.getWebView(), new TvLifecycle.Host() {
            @Override public void setBackgrounded(boolean bg) {
                if (bg) {
                    if (tvIdle != null) tvIdle.suspend();
                    if (tvHint != null) tvHint.dismiss();
                    if (tvKeys != null && tvKeys.cursor().isActive()) tvKeys.cursor().exit();
                } else if (tvIdle != null) {
                    tvIdle.resume();
                    applyImmersive();
                }
            }
            @Override public void saveResume() {
                Source a = repo.active();
                if (a != null) prefs.setTvResume(a.id, repo.lastUrl(a));
            }
            @Override public void flushCookies() {
                StorageManager.flushCookies();
                snapshotCookies();
            }
            @Override public void releaseRam() {
                if (assetCache != null) assetCache.releaseMemory();
                if (shell != null) shell.releaseMemory();
                DohRescue.releaseMemory();
            }
        });
        tvIdle = new TvIdle(new TvIdle.Host() {
            @Override public void setNativeIdle(boolean idle) {
                island.setIdle(idle);
                if (settings != null) settings.setAlpha(idle ? 0f : 1f);
                if (idle) {
                    if (tvHint != null) tvHint.dismiss();
                    if (tvKeys != null && tvKeys.cursor().isActive()) tvKeys.cursor().exit();
                }
            }
            @Override public void setPageIdle(boolean idle) { MainActivity.this.setPageIdle(idle); }
            @Override public boolean idleSuspended() {
                return launch.isChooserShowing() || launch.errorPanel().isShowing() || (drawer != null && drawer.isOpen()) || (search != null && search.isOpen());
            }
        });
    }

    /** The native drawer (above the WebView): its page-side reports come in through the TV bridge. */
    private void setupDrawer(TvBridge tvBridge) {
        drawer = new TvDrawerController(this, repo, new TvDrawerController.Host() {
            @Override public boolean blocked() { return drawerBlocked(); }
            @Override public boolean fullscreen() { return chrome != null && chrome.isFullscreen(); }
            @Override public void eval(String js) {
                if (bridge != null && bridge.getWebView() != null) bridge.getWebView().evaluateJavascript(js, null);
            }
            @Override public void switchSource(String sourceId) { repo.switchTo(sourceId); }
            @Override public void openSettings() { if (settings != null) settings.show(); }
            @Override public void openHistory() { showHistory(); }
        }, cfg.debug);
        tvBridge.setDrawer(new TvBridge.Drawer() {
            @Override public void edgeLeft() { runOnUiThread(() -> drawer.onEdgeLeft()); }
            @Override public void edgeState(boolean atEdge) { drawer.setAtEdge(atEdge); }
            @Override public void visible(boolean strip, boolean player) { runOnUiThread(() -> drawer.onVisible(strip, player)); }
            @Override public void state(String path) { runOnUiThread(() -> drawer.onState(path)); }
        });
        repo.addListener(new SourceRepository.Listener() {
            @Override public void onConfigChanged(LiveConfig config) { drawer.onConfigChanged(); }
            @Override public void onActiveSourceChanged(Source active) { drawer.onSourceChanged(); }
        });
    }

    /** Android TV handles the remote's volume keys in the system, so the app often never sees them: listen for the change itself. */
    private void registerVolumeUnmute() {
        if (volumeReceiver != null) return;
        volumeReceiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, Intent i) {
                if (bridge == null || bridge.getWebView() == null) return;
                bridge.getWebView().evaluateJavascript("window.__movyTv&&window.__movyTv.media&&window.__movyTv.media('unmute',0)", null);
            }
        };
        androidx.core.content.ContextCompat.registerReceiver(this, volumeReceiver,
                new android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    /** A real input event grants the page transient user activation (needed for requestFullscreen after a route change). */
    private void injectGestureKey() {
        WebView wv = bridge.getWebView();
        long t = SystemClock.uptimeMillis();
        wv.dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F1, 0));
        wv.dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F1, 0));
    }

    private boolean dispatchToPage(KeyEvent e) {
        return super.dispatchKeyEvent(e);
    }

    @Override
    public void onPause() {
        StorageManager.flushCookies();
        snapshotCookies();
        super.onPause();
    }

    @Override
    public void onStop() {
        StorageManager.flushCookies();
        snapshotCookies();
        super.onStop();
        if (lifecycle != null) lifecycle.onStop();
    }

    @Override
    public void onStart() {
        super.onStart();
        if (lifecycle != null) lifecycle.onStart();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (lifecycle != null) lifecycle.onTrimMemory(level);
    }

    @Override
    public void onDestroy() {
        if (volumeReceiver != null) {
            try { unregisterReceiver(volumeReceiver); } catch (IllegalArgumentException ignored) { /* not registered */ }
            volumeReceiver = null;
        }
        if (lifecycle != null) lifecycle.onDestroy();
        if (loadingUi != null) loadingUi.release();
        super.onDestroy();
    }

    /** TV: leaving the app ends the process so nothing lingers in RAM; other flavors just finish. */
    /** BACK in fullscreen: the WebView itself leaves fullscreen, so the page is told it was the user (no re-entry). */
    private void leaveApp() {
        if (cfg.tv && lifecycle != null) lifecycle.exitApp();
        else finish();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleDebugIntent(intent);
        String[] link = WatchRecorder.parseLink(intent);
        if (cfg.tv && link != null) {
            hideHistory();
            repo.openPath(link[0], link[1]); // Android home "Continue watching": the app was already running
        }
    }

    private void snapshotCookies() {
        if (cookies == null) return;
        java.util.List<String> urls = new java.util.ArrayList<>();
        for (Source s : repo.config().enabledSources()) urls.add(s.url);
        if (bridge != null && bridge.getWebView() != null) urls.add(bridge.getWebView().getUrl());
        cookies.snapshot(urls);
    }

    private void handleDebugIntent(Intent intent) {
        if (cfg.debug && bridge != null) DebugIntents.handle(intent, bridge.getWebView(), failover, launch, repo, search);
    }

    private void onBack() {
        WebView wv = bridge.getWebView();
        if (exitShowing()) {
            leaveApp(); // second BACK on "Exit Movy?"
            return;
        }
        if (historyView != null) {
            hideHistory();
            return;
        }
        if (cfg.tv && leaveGate.swallowsBack(SystemClock.elapsedRealtime())) return; // BACK just left fullscreen: the page is still leaving the player
        if (tvKeys != null && tvKeys.cursor().isActive()) {
            tvKeys.cursor().exit();
            return;
        }
        if (settings != null && settings.handleBack()) return;
        if (island != null && island.isExpanded()) {
            island.collapse();
            return;
        }
        if (cfg.tv && !launch.isChooserShowing()) {
            // The page gets the first chance (close a player menu, hide the controls); only when it declines does BACK
            // leave fullscreen / go back.
            wv.evaluateJavascript("(window.__movyTv&&window.__movyTv.back)?window.__movyTv.back():false",
                    v -> { if (!"true".equals(v)) backFromShell(wv); });
            return;
        }
        if (!cfg.tv && chrome != null && chrome.isFullscreen()) {
            // phone: the page's player controls get BACK first (unlock / leave the site menu)
            wv.evaluateJavascript("(window.__movyHud&&window.__movyHud.back)?window.__movyHud.back():false",
                    v -> { if (!"true".equals(v)) backFromShell(wv); });
            return;
        }
        backFromShell(wv);
    }

    private void backFromShell(WebView wv) {
        if (launch.isChooserShowing()) {
            leaveApp();
        } else if (chrome != null && chrome.isFullscreen()) {
            lastUserFsExitMs = SystemClock.elapsedRealtime();
            if (cfg.tv) wv.evaluateJavascript("window.__movyTv&&window.__movyTv.userExitFs&&window.__movyTv.userExitFs()", null);
            chrome.onHideCustomView();
            // One BACK leaves a playing player: after fullscreen is gone the page goes back to where the player was opened from.
            if (cfg.tv) {
                leaveGate.arm(pageUrl, SystemClock.elapsedRealtime());
                wv.postDelayed(() -> { if (leaveGate.mayRun(pageUrl)) wv.evaluateJavascript("window.__movyTv&&window.__movyTv.leavePlayer&&window.__movyTv.leavePlayer()", null); }, LeavePlayerGate.DELAY_MS);
            }
        } else if (wv.canGoBack()) {
            wv.goBack();
        } else if (cfg.tv) {
            exitAlert = IosAlert.show(findViewById(android.R.id.content), getString(R.string.movy_exit_title, getString(R.string.app_name)),
                    getString(R.string.movy_exit_msg), getString(R.string.movy_exit_stay), getString(R.string.movy_exit_confirm), true,
                    this::leaveApp, true);
        } else {
            finish();
        }
    }
}
