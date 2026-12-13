package jp.kinako.house;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.view.Gravity;
import android.view.KeyEvent;
import android.provider.MediaStore;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

// One tab = one activity in its own process, with its own WebView data
// directory (setDataDirectorySuffix). That is what keeps each tab's Muse
// login fully separate: cookies / storage never share a directory.
// There are eight tab slots; which of them are shown is a user-editable
// list (tabs.properties), defaulting to slots 1, 2 and 3.
public abstract class BaseTabActivity extends Activity {

    protected abstract int tabIndex(); // 1..8 (slot number)

    static final int MAX_SLOTS = 8;
    static final String EXTRA_WIPE_AND_FINISH = "jp.kinako.house.WIPE_AND_FINISH";

    private WebView webView;
    private boolean pendingExternalReturn;
    private boolean handoffWentBackground;
    private ValueCallback<Uri[]> filePathCallback;
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private static final int CHAT_BG_IMAGE_REQUEST = 1004;
    // Chat background layers behind the WebView (theme color / wallpaper,
    // ported from Park). bottomBar is tinted to match when active.
    private FrameLayout webContainer;
    private ImageView chatBgImage;
    private View chatBgOverlay;
    private ChatBgConfig chatBgCfg;
    private Bitmap chatBgBitmap;
    private long chatBgBitmapMtime = -1;
    private String chatBgCssKey = "";
    private TextView chatBgImageStatus;
    private volatile boolean chatBgImageProcessing;
    private LinearLayout bottomBar;
    private boolean chatBgTintActive;
    private int chatBgTintColor;
    private Button[] tabButtons = new Button[MAX_SLOTS + 1]; // by slot number
    private LinearLayout tabBarInner; // buttons strip inside the scrolling tab bar
    private List<Integer> currentSlots = new ArrayList<Integer>();
    private long tabBarSlotsMtime = Long.MIN_VALUE;
    private long tabBarSizeMtime = Long.MIN_VALUE;
    private static boolean suffixSet; // per-process static
    // Sign-in flow window (audit v1.6 S1): while a sign-in detour is in
    // progress, redirects through outside hosts may stay inside; at all
    // other times outside hosts always leave to the default browser.
    private long signInFlowUntil = 0;
    private boolean wipeDone;
    // Per-process token for the download bridge (audit v1.6 S3). It is
    // embedded only in the main frame's injected helper, so a
    // third-party iframe cannot call the bridge.
    private final String downloadBridgeToken =
            java.util.UUID.randomUUID().toString();

    private static Class<?> classForTab(int i) {
        switch (i) {
            case 2: return Tab2Activity.class;
            case 3: return Tab3Activity.class;
            case 4: return Tab4Activity.class;
            case 5: return Tab5Activity.class;
            case 6: return Tab6Activity.class;
            case 7: return Tab7Activity.class;
            case 8: return Tab8Activity.class;
            default: return Tab1Activity.class;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // v0.5: plain adjustResize, the standard browser behaviour. The
        // hand-rolled pans of v0.3/v0.4 hid the input entirely on the user's
        // Fold, so all manual shifting is gone.
        getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        // Must run before the first WebView exists in this process.
        // The suffix carries a generation number (audit v1.6 B2):
        // closing a tab bumps its generation, so a later tab reusing
        // the slot starts from a brand-new data directory even if the
        // old session wipe did not finish. Generation 0 keeps the
        // original "tabN" suffix, so existing sign-ins carry over.
        if (!suffixSet) {
            int gen = loadGeneration(tabIndex());
            String suffix = gen == 0 ? "tab" + tabIndex()
                    : "tab" + tabIndex() + "_g" + gen;
            cleanupOldDataDirs(suffix);
            try {
                WebView.setDataDirectorySuffix(suffix);
            } catch (IllegalStateException ignored) {
                // Already set in this process; that is the same suffix.
            }
            suffixSet = true;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        webView = new WebView(this);
        webContainer = new FrameLayout(this);
        chatBgImage = new ImageView(this);
        chatBgImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        chatBgImage.setVisibility(View.GONE);
        webContainer.addView(chatBgImage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        chatBgOverlay = new View(this);
        chatBgOverlay.setVisibility(View.GONE);
        webContainer.addView(chatBgOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        webContainer.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(webContainer, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom tab bar: one tap switches tabs, long press renames a
        // tab (or closes it). The visible tabs are the slot list from
        // tabs.properties, so the buttons sit in a horizontally scrolling
        // strip and are (re)built by buildTabBar() whenever the list
        // changes. Only the ⋮ menu stays fixed at the right end, outside
        // the scroll area; reload lives inside that menu (v1.4.1, user report:
        // on the closed Fold the fixed reload button crushed the tabs).
        LinearLayout barRow = new LinearLayout(this);
        bottomBar = barRow;
        barRow.setOrientation(LinearLayout.HORIZONTAL);
        barRow.setBackgroundColor(Color.parseColor("#F3E9D7"));
        barRow.setGravity(Gravity.CENTER_VERTICAL);
        HorizontalScrollView tabScroll = new HorizontalScrollView(this);
        tabBarInner = new LinearLayout(this);
        tabBarInner.setOrientation(LinearLayout.HORIZONTAL);
        tabBarInner.setGravity(Gravity.CENTER_VERTICAL);
        tabScroll.addView(tabBarInner);
        barRow.addView(tabScroll, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        buildTabBar();
        Button menu = new Button(this);
        menu.setFocusable(false);
        menu.setFocusableInTouchMode(false);
        menu.setText("\u22ee");
        menu.setTextSize(18f);
        menu.setMinWidth(0);
        menu.setMinimumWidth(0);
        menu.setMinHeight(0);
        menu.setMinimumHeight(0);
        menu.setPadding(24, 8, 24, 8);
        menu.setTextColor(Color.parseColor("#5B4636"));
        menu.setBackgroundColor(Color.TRANSPARENT);
        menu.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        menu.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showActionMenu(v); }
        });
        barRow.addView(menu);
        root.addView(barRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        applyChatBg(true);

        // Keyboard handling, take 3: no manual shifting at all. v0.5 uses
        // plain windowSoftInputMode=adjustResize (set in the manifest), the
        // standard browser way — the WebView shrinks and the page lays out
        // above the keyboard in both folded and unfolded states.
        // The v0.1 keyboard loop is believed to have been the tab-bar
        // buttons stealing focus on relayout; the buttons have been
        // non-focusable since v0.2, which also cured the loop under
        // adjustPan. The hand-rolled pans in v0.3/v0.4 mis-measured on
        // the user's Fold and hid the input entirely, so they are removed.

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        // Hardening (explicit, v0.6): pages in this app never need the
        // phone's files or content providers.
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setDatabaseEnabled(true);
        settings.setSupportMultipleWindows(false);

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(webView, true);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) {
                    return false;
                }
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    String host = uri.getHost();
                    String currentHost = view.getUrl() != null
                            ? Uri.parse(view.getUrl()).getHost() : null;
                    if (isMuseHost(host)) {
                        return false; // stay inside
                    }
                    if (isAuthHost(host)) {
                        // Auth hosts stay inside only as part of a
                        // sign-in detour: an auth-looking URL, a flow
                        // already in progress, or a hop from another
                        // auth host. A plain content link to e.g.
                        // facebook.com leaves to the default browser
                        // (audit v1.6 S1).
                        if (isAuthLikeUrl(uri) || signInFlowActive()
                                || isAuthHost(currentHost)) {
                            startSignInFlow();
                            return false;
                        }
                        return openOutside(uri);
                    }
                    // Outside host. Redirects may stay inside only
                    // during a sign-in detour that is currently on an
                    // auth host (the flow bounces through unknown
                    // hosts); every other outside navigation leaves
                    // to the default browser, redirect or not.
                    if (request.isRedirect() && signInFlowActive()
                            && isAuthHost(currentHost)) {
                        startSignInFlow();
                        return false;
                    }
                    return openOutside(uri);
                }
                // Non-http schemes: only a small allowlist may hand off
                // to other apps (audit v1.6 S5).
                if ("mailto".equals(scheme) || "tel".equals(scheme)
                        || "sms".equals(scheme) || "geo".equals(scheme)) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Exception ignored) {
                    }
                } else {
                    Toast.makeText(BaseTabActivity.this,
                            R.string.link_blocked, Toast.LENGTH_SHORT).show();
                }
                return true;
            }

            // Send an outside URL to the default browser. Returns true
            // when handled; false loads it inside as a last resort
            // when no browser is available.
            private boolean openOutside(Uri uri) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    // The muse.ai page reacts to the link tap by
                    // changing its own state, which left a blank page
                    // behind when returning from Chrome (v0.7/v0.8).
                    // Remember the handoff so onResume can repair it.
                    pendingExternalReturn = true;
                } catch (Exception ignored) {
                    return false; // no browser available: load inside
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url != null && isMuseHost(Uri.parse(url).getHost())
                        && !isAuthLikeUrl(Uri.parse(url))) {
                    signInFlowUntil = 0;
                }
                applyChatBg(true);
                injectKeyboardCloseHelper(view, url);
                injectBlobDownloadHelper(view, url);
                injectLongPressCopyHelper(view, url);
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url,
                                               boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                // SPA chat switches change the URL without a page load;
                // the background transparency may need re-applying.
                if (chatBgTintActive) {
                    webView.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (!isFinishing() && !isDestroyed()) {
                                applyChatBg(true);
                            }
                        }
                    }, 250);
                }
            }
        });

        // File uploads (v0.7): muse.ai's attach button uses a standard
        // file input. Without a WebChromeClient the tap did nothing at
        // all — uploads never worked in v0.1-v0.6. This is separate from
        // setAllowFileAccess(false), which only stops pages from reading
        // file:// content on their own; files the user picks here are
        // handed to the page through this callback, as intended.
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                if (params != null && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                try {
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        // Downloads (v1.5, ported from Park): ordinary file links go to
        // Android's DownloadManager; muse.ai blob attachments are read
        // in-page and saved by HouseDownloadBridge after confirmation.
        // Without this, tapping a download link did nothing at all.
        webView.setDownloadListener(createDownloadListener());
        webView.addJavascriptInterface(new HouseDownloadBridge(), "HouseDownload");
        webView.addJavascriptInterface(new HousePartialCopyBridge(),
                "HousePartialCopy");

        // A "close tab" request for a slot whose process was not running
        // starts this activity only to wipe its session: do that and
        // leave without loading anything.
        if (getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_WIPE_AND_FINISH, false)) {
            wipeSessionAndFinish();
            return;
        }

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl("https://muse.ai/");
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // Delivered when a running tab is told to close itself from
        // another tab's bar (reorder brings this instance forward).
        if (intent != null
                && intent.getBooleanExtra(EXTRA_WIPE_AND_FINISH, false)) {
            wipeSessionAndFinish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CHAT_BG_IMAGE_REQUEST) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                saveChatBgImage(data.getData());
            }
            return;
        }
        if (requestCode != FILE_CHOOSER_REQUEST || filePathCallback == null) {
            return;
        }
        Uri[] results = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                results = new Uri[n];
                for (int i = 0; i < n; i++) {
                    results[i] = data.getClipData().getItemAt(i).getUri();
                }
            } else if (data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
        }
        filePathCallback.onReceiveValue(results);
        filePathCallback = null;
    }

    // muse.ai itself (plus meta.ai) always stays inside. The sign-in
    // detour hosts stay inside only during a sign-in flow; see
    // shouldOverrideUrlLoading (audit v1.6 S1).
    private static boolean isMuseHost(String host) {
        if (host == null) return false;
        return host.equals("muse.ai") || host.endsWith(".muse.ai")
                || host.equals("meta.ai") || host.endsWith(".meta.ai");
    }

    private static boolean isAuthHost(String host) {
        if (host == null) return false;
        return host.equals("meta.com") || host.endsWith(".meta.com")
                || host.equals("facebook.com") || host.endsWith(".facebook.com")
                || host.equals("accounts.google.com")
                || host.equals("appleid.apple.com");
    }

    private static boolean isAuthLikeUrl(Uri uri) {
        if (uri == null) return false;
        String path = uri.getPath();
        if (path == null) return false;
        String p = path.toLowerCase(java.util.Locale.US);
        return p.contains("login") || p.contains("oauth")
                || p.contains("auth") || p.contains("dialog")
                || p.contains("consent") || p.contains("checkpoint")
                || p.contains("signin") || p.contains("sign-in");
    }

    private boolean signInFlowActive() {
        return System.currentTimeMillis() < signInFlowUntil;
    }

    private void startSignInFlow() {
        // Ten minutes is plenty for a sign-in detour, including
        // waiting for a verification code.
        signInFlowUntil = System.currentTimeMillis() + 10 * 60 * 1000L;
    }

    // Generation per slot, stored in tabs.properties as genN.
    private int loadGeneration(int slot) {
        try {
            String raw = loadSlotsProps().getProperty("gen" + slot);
            if (raw != null) {
                int n = Integer.parseInt(raw.trim());
                if (n >= 0) return n;
            }
        } catch (Exception ignored) {
        }
        return 0;
    }

    // Delete this slot's WebView data directories from older
    // generations. Runs in a fresh process before any WebView exists,
    // so no live process is using them (same process name).
    private void cleanupOldDataDirs(String keepSuffix) {
        try {
            java.io.File dataDir = getDataDir();
            java.io.File[] entries = dataDir.listFiles();
            if (entries == null) return;
            String prefix = "app_webview_tab" + tabIndex();
            String keep = "app_webview_" + keepSuffix;
            for (java.io.File entry : entries) {
                String name = entry.getName();
                if (!name.startsWith(prefix) || name.equals(keep)) continue;
                String rest = name.substring(prefix.length());
                if (!rest.isEmpty() && !rest.matches("_g[0-9]+")) continue;
                deleteRecursively(entry);
            }
        } catch (Exception ignored) {
        }
    }

    private static void deleteRecursively(java.io.File f) {
        if (f.isDirectory()) {
            java.io.File[] children = f.listFiles();
            if (children != null) {
                for (java.io.File child : children) deleteRecursively(child);
            }
        }
        f.delete();
    }

    // Tab names live in one shared file: every tab process reads/writes the
    // same file, so a rename shows up in the other tabs' bars too.
    private File namesFile() {
        return new File(getFilesDir(), "tabnames.properties");
    }

    // The visible tabs are a list of slot numbers in another shared file
    // (tabs.properties, key "slots", e.g. "1,2,3"), read and written with
    // the same mtime-cache pattern as the tab names, so a tab added or
    // closed in one process shows up in the other tabs' bars too.
    private File slotsFile() {
        return new File(getFilesDir(), "tabs.properties");
    }

    private static Properties cachedSlots;
    private static long cachedSlotsMtime = -1;

    private Properties loadSlotsProps() {
        File f = slotsFile();
        long mtime = f.exists() ? f.lastModified() : -1;
        if (cachedSlots != null && mtime == cachedSlotsMtime) {
            return cachedSlots;
        }
        Properties p = new Properties();
        if (f.exists()) {
            try {
                FileInputStream in = new FileInputStream(f);
                p.load(in);
                in.close();
            } catch (Exception ignored) {
            }
        }
        cachedSlots = p;
        cachedSlotsMtime = mtime;
        return p;
    }

    private List<Integer> visibleSlots() {
        List<Integer> out = new ArrayList<Integer>();
        String raw = loadSlotsProps().getProperty("slots");
        if (raw != null) {
            String[] parts = raw.split(",");
            for (int k = 0; k < parts.length; k++) {
                try {
                    int n = Integer.parseInt(parts[k].trim());
                    Integer v = Integer.valueOf(n);
                    if (n >= 1 && n <= MAX_SLOTS && !out.contains(v)) {
                        out.add(v);
                    }
                } catch (Exception ignored) {
                }
            }
        }
        if (out.isEmpty()) {
            // Default (and the fallback for a missing or unreadable
            // file): the classic three tabs.
            out.add(Integer.valueOf(1));
            out.add(Integer.valueOf(2));
            out.add(Integer.valueOf(3));
        }
        return out;
    }

    // Write a properties file atomically (audit v1.6 B3): write a
    // temp file in the same directory, then rename over the target,
    // so another tab process never reads a half-written empty file.
    static void writePropertiesAtomic(File target, Properties props,
                                      String comment) {
        File tmp = new File(target.getParentFile(),
                target.getName() + ".tmp." + android.os.Process.myPid());
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            props.store(out, comment);
            out.close();
            if (!tmp.renameTo(target)) {
                // Rename failed (rare); fall back to a direct write.
                FileOutputStream direct = new FileOutputStream(target);
                props.store(direct, comment);
                direct.close();
                tmp.delete();
            }
        } catch (Exception ignored) {
            tmp.delete();
        }
    }

    private void saveSlots(List<Integer> slots) {
        try {
            Properties p = loadSlotsProps();
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < slots.size(); k++) {
                if (k > 0) sb.append(',');
                sb.append(slots.get(k).intValue());
            }
            p.setProperty("slots", sb.toString());
            writePropertiesAtomic(slotsFile(), p,
                    "Muse house visible tab slots");
            cachedSlots = p;
            cachedSlotsMtime = slotsFile().lastModified();
        } catch (Exception ignored) {
        }
    }

    // Tab names are read on every onResume via refreshTabLabels(); cache
    // them and only re-read when the file actually changed (another tab
    // process may have renamed). Audit fix v1.0 (was: 3 file reads per
    // refresh on the UI thread).
    private static Properties cachedNames;
    private static long cachedNamesMtime = -1;

    private Properties loadNames() {
        File f = namesFile();
        long mtime = f.exists() ? f.lastModified() : -1;
        if (cachedNames != null && mtime == cachedNamesMtime) {
            return cachedNames;
        }
        Properties p = new Properties();
        if (f.exists()) {
            try {
                FileInputStream in = new FileInputStream(f);
                p.load(in);
                in.close();
            } catch (Exception ignored) {
            }
        }
        cachedNames = p;
        cachedNamesMtime = mtime;
        return p;
    }

    private String tabName(int i) {
        String name = loadNames().getProperty("tab" + i);
        if (name == null || name.trim().isEmpty()) {
            return getString(R.string.tab_default, i);
        }
        return name;
    }

    private void saveTabName(int i, String name) {
        try {
            Properties p = loadNames();
            p.setProperty("tab" + i, name);
            writePropertiesAtomic(namesFile(), p, "Muse house tab names");
            cachedNames = p;
            cachedNamesMtime = namesFile().lastModified();
        } catch (Exception ignored) {
        }
    }

    private void removeTabName(int i) {
        try {
            Properties p = loadNames();
            p.remove("tab" + i);
            writePropertiesAtomic(namesFile(), p, "Muse house tab names");
            cachedNames = p;
            cachedNamesMtime = namesFile().lastModified();
        } catch (Exception ignored) {
        }
    }

    // (Re)build the tab buttons from the current slot list. Called from
    // onCreate, from onResume when another process changed the list,
    // and right after this process adds or closes a tab.
    private void buildTabBar() {
        if (tabBarInner == null) return;
        tabBarInner.removeAllViews();
        for (int s = 1; s <= MAX_SLOTS; s++) {
            tabButtons[s] = null;
        }
        currentSlots = visibleSlots();
        for (int k = 0; k < currentSlots.size(); k++) {
            final int target = currentSlots.get(k).intValue();
            Button b = new Button(this);
            // Bar buttons must never steal focus from the chat input.
            b.setFocusable(false);
            b.setFocusableInTouchMode(false);
            b.setSingleLine(true);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setMinHeight(0);
            b.setMinimumHeight(0);
            applyTabButtonSize(b, loadTabSize());
            b.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            if (target != tabIndex()) {
                b.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { switchTab(target); }
                });
            }
            b.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    showRenameDialog(target);
                    return true;
                }
            });
            tabButtons[target] = b;
            tabBarInner.addView(b);
        }
        File f = slotsFile();
        tabBarSlotsMtime = f.exists() ? f.lastModified() : -1;
        File zf = tabSizeFile();
        tabBarSizeMtime = zf.exists() ? zf.lastModified() : -1;
        refreshTabLabels();
    }

    private void refreshTabLabels() {
        for (int k = 0; k < currentSlots.size(); k++) {
            int i = currentSlots.get(k).intValue();
            Button b = tabButtons[i];
            if (b == null) continue;
            if (i == tabIndex()) {
                b.setText("● " + tabName(i));
                b.setTypeface(null, Typeface.BOLD);
                b.setTextColor(Color.parseColor("#5B4636"));
                b.setBackgroundColor(chatBgTintActive
                        ? pastelStrong(chatBgTintColor)
                        : Color.parseColor("#E7CD9F"));
            } else {
                b.setText(tabName(i));
                b.setTypeface(null, Typeface.NORMAL);
                b.setTextColor(Color.parseColor("#5B4636"));
                b.setBackgroundColor(Color.TRANSPARENT);
            }
        }
    }

    // Add the smallest unused slot to the end of the list and switch
    // to it, so the new tab opens ready for its own sign-in.
    private void addTab() {
        List<Integer> slots = visibleSlots();
        if (slots.size() >= MAX_SLOTS) return;
        int fresh = -1;
        for (int n = 1; n <= MAX_SLOTS; n++) {
            if (!slots.contains(Integer.valueOf(n))) {
                fresh = n;
                break;
            }
        }
        if (fresh < 0) return;
        slots.add(Integer.valueOf(fresh));
        saveSlots(slots);
        buildTabBar();
        switchTab(fresh);
    }

    // Close a tab: drop the slot from the visible list, forget its
    // name, and have the slot's own process wipe its session and
    // finish (cookies / web storage live under that process's WebView
    // data directory, so only that process can clear them reliably).
    // Closing the current tab switches to a neighbour first.
    private void closeTab(final int target) {
        List<Integer> slots = visibleSlots();
        if (slots.size() < 2) return;
        int at = slots.indexOf(Integer.valueOf(target));
        if (at < 0) return;
        slots.remove(at);
        // Bump the slot generation so a future tab reusing this slot
        // starts from a fresh data directory (audit v1.6 B2).
        Properties props = loadSlotsProps();
        props.setProperty("gen" + target,
                String.valueOf(loadGeneration(target) + 1));
        saveSlots(slots);
        removeTabName(target);
        ChatBgConfig.delete(this, target);
        if (target == tabIndex()) {
            // Neighbour: the tab that slid into this place in the list,
            // else the previous one.
            int neighbor = (at < slots.size())
                    ? slots.get(at).intValue()
                    : slots.get(slots.size() - 1).intValue();
            switchTab(neighbor);
            wipeSessionAndFinish();
        } else {
            buildTabBar();
            Intent wipe = new Intent(this, classForTab(target));
            wipe.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            wipe.putExtra(EXTRA_WIPE_AND_FINISH, true);
            try {
                startActivity(wipe);
            } catch (Exception ignored) {
            }
        }
    }

    // Erase this tab's sign-in state and leave. The sign-in state lives
    // in cookies and web storage (localStorage / IndexedDB), so those
    // two stores are emptied; the WebView's history, cache and form
    // data in this data directory are cleared as well.
    private void wipeSessionAndFinish() {
        try {
            WebStorage.getInstance().deleteAllData();
        } catch (Exception ignored) {
        }
        if (webView != null) {
            try {
                webView.clearHistory();
                webView.clearCache(true);
                webView.clearFormData();
            } catch (Exception ignored) {
            }
        }
        // removeAllCookies is asynchronous: wait for its callback
        // before finishing (audit v1.6 B2), with a timeout fallback.
        try {
            CookieManager.getInstance().removeAllCookies(
                    new ValueCallback<Boolean>() {
                        @Override
                        public void onReceiveValue(Boolean value) {
                            finishWipe();
                        }
                    });
        } catch (Exception ignored) {
            finishWipe();
            return;
        }
        new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(new Runnable() {
                    @Override public void run() { finishWipe(); }
                }, 2000);
    }

    private void finishWipe() {
        if (wipeDone) return;
        wipeDone = true;
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {
        }
        finish();
        // Kill this tab's process so the next use of the slot starts
        // fresh and picks up the bumped data-directory generation.
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    private void showRenameDialog(final int target) {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(tabName(target));
        input.setSelectAllOnFocus(true);
        // Reorder buttons (v1.6.1, user request): swap this slot with
        // its neighbour in the visible list. The slot keeps its own
        // sign-in and settings; only the display order changes. The
        // dialog stays open so the tab can be moved several steps.
        float density = getResources().getDisplayMetrics().density;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * density);
        form.setPadding(pad, Math.round(8 * density), pad, 0);
        form.addView(input);
        LinearLayout moveRow = new LinearLayout(this);
        moveRow.setOrientation(LinearLayout.HORIZONTAL);
        final Button moveLeft = new Button(this);
        moveLeft.setText(R.string.move_tab_left);
        final Button moveRight = new Button(this);
        moveRight.setText(R.string.move_tab_right);
        moveRow.addView(moveLeft, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        moveRow.addView(moveRight, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        form.addView(moveRow);
        final Runnable refreshMoveButtons = new Runnable() {
            @Override
            public void run() {
                List<Integer> slots = visibleSlots();
                int at = slots.indexOf(Integer.valueOf(target));
                moveLeft.setEnabled(at > 0);
                moveRight.setEnabled(at >= 0 && at < slots.size() - 1);
            }
        };
        View.OnClickListener moveListener = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int delta = v == moveLeft ? -1 : 1;
                List<Integer> slots = visibleSlots();
                int at = slots.indexOf(Integer.valueOf(target));
                int to = at + delta;
                if (at < 0 || to < 0 || to >= slots.size()) return;
                Integer other = slots.get(to);
                slots.set(to, Integer.valueOf(target));
                slots.set(at, other);
                saveSlots(slots);
                buildTabBar();
                refreshMoveButtons.run();
            }
        };
        moveLeft.setOnClickListener(moveListener);
        moveRight.setOnClickListener(moveListener);
        refreshMoveButtons.run();
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.rename_title, target))
                .setView(form)
                .setPositiveButton(R.string.rename_ok, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        String name = input.getText().toString().trim();
                        if (!name.isEmpty()) {
                            // Truncate by code points so an emoji's
                            // surrogate pair is never split (audit v1.0).
                            if (name.codePointCount(0, name.length()) > 12) {
                                name = name.substring(0, name.offsetByCodePoints(0, 12));
                            }
                            saveTabName(target, name);
                            refreshTabLabels();
                        }
                    }
                })
                .setNegativeButton(R.string.cancel, null);
        if (visibleSlots().size() >= 2) {
            // Closing is offered only while at least one other tab
            // stays visible; the message carries the warning that the
            // tab's sign-in information is erased.
            builder.setMessage(getString(R.string.rename_message) + "\n\n"
                    + getString(R.string.close_tab_message));
            builder.setNeutralButton(R.string.close_tab, new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface dialog, int which) {
                    closeTab(target);
                }
            });
        } else {
            builder.setMessage(R.string.rename_message);
        }
        builder.show();
    }

    private void switchTab(int target) {
        // REORDER_TO_FRONT brings the existing tab forward without
        // destroying the tabs above it in the stack (audit v1.6 B1;
        // CLEAR_TOP used to finish them).
        Intent intent = new Intent(this, classForTab(target));
        intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
    }


    // ------------------------------------------------------------------
    // Ported from Park v3.0.16: Enter-to-newline, chat background
    // (theme color / wallpaper), and partial copy. The bridge-only
    // parts of Park are not included; House stays a plain muse.ai
    // browser with per-tab sign-in separation.
    // ------------------------------------------------------------------

    private void showActionMenu(View anchor) {
        PopupMenu popup = new PopupMenu(this, anchor);
        final int ID_RELOAD = 1;
        final int ID_ADD_TAB = 2;
        final int ID_PARTIAL_COPY = 3;
        final int ID_CHAT_BG = 4;
        final int ID_TAB_SIZE = 5;
        popup.getMenu().add(0, ID_RELOAD, 0, R.string.reload);
        if (visibleSlots().size() < MAX_SLOTS) {
            popup.getMenu().add(0, ID_ADD_TAB, 1, R.string.add_tab);
        }
        popup.getMenu().add(0, ID_PARTIAL_COPY, 2, R.string.menu_partial_copy);
        popup.getMenu().add(0, ID_CHAT_BG, 3, R.string.menu_chat_bg);
        popup.getMenu().add(0, ID_TAB_SIZE, 4, R.string.menu_tab_size);
        popup.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                switch (item.getItemId()) {
                    case ID_RELOAD:
                        if (webView != null) webView.reload();
                        return true;
                    case ID_ADD_TAB:
                        addTab();
                        return true;
                    case ID_PARTIAL_COPY:
                        openPartialCopyDialog();
                        return true;
                    case ID_CHAT_BG:
                        showChatBgDialog();
                        return true;
                    case ID_TAB_SIZE:
                        showTabSizeDialog();
                        return true;
                    default:
                        return false;
                }
            }
        });
        popup.show();
    }

    /** 文章を部分コピー: 吹き出し本文をネイティブ画面で選択可能に表示。
     *  Ported from Park v3.0.16 (dialog only; the long-press CSS unlock
     *  was dropped there because it collided with reactions). */
    private void openPartialCopyDialog() {
        if (webView == null) return;
        String js = "(function(){"
                + "var out=[];"
                + "var els=document.querySelectorAll('[class*=\"bubble\"]');"
                + "for(var i=els.length-1;i>=0&&out.length<15;i--){"
                + "var el=els[i];"
                + "if(el.querySelector('[class*=\"bubble\"]')) continue;"
                + "var t=(el.innerText||'').trim();"
                + "if(t) out.push(t.substring(0,30000));}"
                + "if(!out.length){"
                + "var b=document.body?document.body.innerText.trim():'';"
                + "if(b) out.push(b.substring(0,30000));}"
                + "return JSON.stringify(out);})()";
        webView.evaluateJavascript(js, new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                try {
                    String json = value;
                    if (json == null || json.equals("null")) {
                        throw new IllegalArgumentException("empty");
                    }
                    // evaluateJavascript returns a JSON-quoted string.
                    json = new org.json.JSONTokener(json).nextValue().toString();
                    org.json.JSONArray arr = new org.json.JSONArray(json);
                    java.util.List<String> texts =
                            new java.util.ArrayList<String>();
                    for (int i = 0; i < arr.length(); i++) {
                        String t = arr.optString(i, "").trim();
                        if (!t.isEmpty()) texts.add(t);
                    }
                    if (texts.isEmpty()) {
                        throw new IllegalArgumentException("empty");
                    }
                    showPartialCopyDialog(texts);
                } catch (Exception e) {
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(BaseTabActivity.this,
                                R.string.partial_copy_not_found,
                                Toast.LENGTH_SHORT).show();
                    }
                }
            }
        });
    }

    private void showPartialCopyDialog(final java.util.List<String> texts) {
        if (isFinishing() || isDestroyed()) return;
        final int[] index = {0};
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        final android.widget.TextView counter =
                new android.widget.TextView(this);
        final android.widget.TextView body =
                new android.widget.TextView(this);
        body.setTextIsSelectable(true);
        body.setTextSize(15f);
        body.setLineSpacing(0f, 1.25f);
        body.setPadding(pad, pad, pad, pad);

        final android.widget.ScrollView scroll =
                new android.widget.ScrollView(this);
        if (texts.size() >= 2) {
            LinearLayout bar = new LinearLayout(this);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(android.view.Gravity.CENTER);
            android.widget.Button prev = new android.widget.Button(this);
            prev.setText(R.string.partial_copy_prev);
            counter.setGravity(android.view.Gravity.CENTER);
            counter.setPadding(pad, 0, pad, 0);
            android.widget.Button next = new android.widget.Button(this);
            next.setText(R.string.partial_copy_next);
            bar.addView(prev);
            bar.addView(counter);
            bar.addView(next);
            root.addView(bar);
            prev.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (index[0] < texts.size() - 1) index[0]++;
                    body.setText(texts.get(index[0]));
                    counter.setText((index[0] + 1) + " / " + texts.size());
                    scroll.scrollTo(0, 0);
                }
            });
            next.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (index[0] > 0) index[0]--;
                    body.setText(texts.get(index[0]));
                    counter.setText((index[0] + 1) + " / " + texts.size());
                    scroll.scrollTo(0, 0);
                }
            });
        }
        counter.setText("1 / " + texts.size());
        body.setText(texts.get(0));

        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.partial_copy_title)
                .setView(root)
                .setPositiveButton(R.string.partial_copy_all,
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(
                                    android.content.DialogInterface d, int w) {
                                android.content.ClipboardManager cm =
                                        (android.content.ClipboardManager)
                                                getSystemService(CLIPBOARD_SERVICE);
                                if (cm != null) {
                                    cm.setPrimaryClip(android.content.ClipData
                                            .newPlainText("house",
                                                    texts.get(index[0])));
                                }
                                Toast.makeText(BaseTabActivity.this,
                                        R.string.partial_copy_copied,
                                        Toast.LENGTH_SHORT).show();
                            }
                        })
                .setNegativeButton(R.string.close, null)
                .show();
    }


    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Fold open/close resizes the WebView; re-apply the background
        // transparency after the page settles into the new layout.
        if (webView != null) {
            Runnable reapply = new Runnable() {
                @Override
                public void run() {
                    if (!isFinishing() && !isDestroyed()) applyChatBg(true);
                }
            };
            webView.postDelayed(reapply, 300);
            webView.postDelayed(reapply, 1000);
        }
    }

    private void applyChatBg(boolean forceCss) {
        if (webContainer == null || webView == null) return;
        if (chatBgCfg == null) {
            chatBgCfg = ChatBgConfig.load(this, tabIndex());
        }
        boolean active = chatBgCfg.isActive();
        String key = active ? chatBgCfg.mode + "|" + chatBgCfg.color + "|"
                + chatBgCfg.overlayTone + "|" + chatBgCfg.overlayAlpha + "|"
                + ChatBgConfig.imageFile(this, tabIndex()).lastModified()
                : "off";
        if (active && ChatBgConfig.MODE_IMAGE.equals(chatBgCfg.mode)) {
            java.io.File img = ChatBgConfig.imageFile(this, tabIndex());
            if (img.exists()) {
                if (chatBgBitmap == null || chatBgBitmapMtime != img.lastModified()) {
                    Bitmap bmp = BitmapFactory.decodeFile(img.getAbsolutePath());
                    if (bmp != null) {
                        chatBgBitmap = bmp;
                        chatBgBitmapMtime = img.lastModified();
                        chatBgImage.setImageBitmap(bmp);
                    }
                }
                chatBgImage.setVisibility(View.VISIBLE);
                int base = "dark".equals(chatBgCfg.overlayTone)
                        ? Color.BLACK : Color.WHITE;
                chatBgOverlay.setBackgroundColor(Color.argb(
                        chatBgCfg.overlayAlpha * 255 / 100,
                        Color.red(base), Color.green(base), Color.blue(base)));
                chatBgOverlay.setVisibility(View.VISIBLE);
            } else {
                active = false;
                key = "off";
            }
        } else if (active) {
            chatBgImage.setVisibility(View.GONE);
            try {
                chatBgOverlay.setBackgroundColor(Color.parseColor(chatBgCfg.color));
            } catch (Exception e) {
                chatBgOverlay.setBackgroundColor(Color.parseColor("#F5ECD7"));
            }
            chatBgOverlay.setVisibility(View.VISIBLE);
        }
        if (!active) {
            chatBgImage.setVisibility(View.GONE);
            chatBgOverlay.setVisibility(View.GONE);
        }
        webView.setBackgroundColor(active ? Color.TRANSPARENT : Color.parseColor("#F3E9D7"));
        chatBgTintActive = active;
        // Theme colors are already pastel; wallpaper averages need softening.
        chatBgTintColor = chatBgCfg != null
                && ChatBgConfig.MODE_IMAGE.equals(chatBgCfg.mode)
                ? pastelOf(chatBgBaseColor()) : chatBgBaseColor();
        if (bottomBar != null) {
            bottomBar.setBackgroundColor(active ? chatBgTintColor : Color.parseColor("#F3E9D7"));
        }
        refreshTabLabels();
        if (forceCss || !key.equals(chatBgCssKey)) {
            chatBgCssKey = key;
            injectChatBgCss(active);
        }
    }

    /** Base color of the current chat background (theme color or the
     *  wallpaper's average color), used to tint the bottom tab bar. */
    private int chatBgBaseColor() {
        if (chatBgCfg != null
                && ChatBgConfig.MODE_IMAGE.equals(chatBgCfg.mode)
                && chatBgBitmap != null) {
            try {
                Bitmap small = Bitmap.createScaledBitmap(chatBgBitmap, 16, 16, true);
                long r = 0, g = 0, b = 0;
                for (int y = 0; y < 16; y++) {
                    for (int x = 0; x < 16; x++) {
                        int px = small.getPixel(x, y);
                        r += Color.red(px);
                        g += Color.green(px);
                        b += Color.blue(px);
                    }
                }
                if (small != chatBgBitmap) small.recycle();
                return Color.rgb((int) (r / 256), (int) (g / 256), (int) (b / 256));
            } catch (Exception ignored) {
            }
        }
        try {
            return Color.parseColor(chatBgCfg != null ? chatBgCfg.color : "#F5ECD7");
        } catch (Exception e) {
            return Color.parseColor("#F5ECD7");
        }
    }

    /** Slightly deeper version of a pastel tint, for the selected tab. */
    private static int pastelStrong(int pastel) {
        float k = 0.82f;
        return Color.rgb((int) (Color.red(pastel) * k),
                (int) (Color.green(pastel) * k),
                (int) (Color.blue(pastel) * k));
    }

    /** Mixes a color toward white to make a soft pastel tint. */
    private static int pastelOf(int color) {
        float white = 0.68f;
        int r = (int) (Color.red(color) * (1 - white) + 255 * white);
        int g = (int) (Color.green(color) * (1 - white) + 255 * white);
        int b = (int) (Color.blue(color) * (1 - white) + 255 * white);
        return Color.rgb(r, g, b);
    }

    private void injectChatBgCss(boolean active) {
        if (webView == null) return;
        String js;
        if (active) {
            // 3-point intersection (Gemini proposal): elements present at
            // all of 20%/45%/70% height along the composer's center line
            // are the true background containers; bubbles and images do
            // not span all three points.
            js = ""
                    + "(function(){"
                    + "  var id='house-chat-bg';"
                    + "  var el=document.getElementById(id);"
                    + "  if(!el){el=document.createElement('style');el.id=id;"
                    + "    (document.head||document.documentElement).appendChild(el);}"
                    + "  el.textContent='html,body,#__next,#root,main{background:transparent !important;}';"
                    + "  var blend=document.getElementById('house-blend-bg');"
                    + "  if(blend)blend.remove();"
                    + "  function guarded(n,cs){"
                    + "    var tag=n.tagName;"
                    + "    if(tag==='IMG'||tag==='VIDEO'||tag==='CANVAS'||tag==='ASIDE'"
                    + "        ||tag==='NAV'||tag==='HEADER'||tag==='FOOTER') return true;"
                    + "    var role=n.getAttribute&&n.getAttribute('role');"
                    + "    if(role==='dialog'||role==='navigation'||role==='menu'"
                    + "        ||role==='listbox'||role==='tooltip') return true;"
                    + "    if(cs.boxShadow&&cs.boxShadow!=='none') return true;"
                    + "    if(String(n.className).indexOf('bubble')>=0) return true;"
                    + "    var rad=Math.max(parseFloat(cs.borderTopLeftRadius)||0,"
                    + "        parseFloat(cs.borderTopRightRadius)||0,"
                    + "        parseFloat(cs.borderBottomLeftRadius)||0,"
                    + "        parseFloat(cs.borderBottomRightRadius)||0);"
                    + "    if(rad>=4){"
                    + "      var r=n.getBoundingClientRect();"
                    + "      var outer=r.width>=window.innerWidth*0.85"
                    + "          &&r.height>=window.innerHeight*0.85;"
                    + "      if(!outer) return true;"
                    + "    }"
                    + "    return false;"
                    + "  }"
                    + "  function clearEl(n){"
                    + "    var cs=getComputedStyle(n);"
                    + "    if(guarded(n,cs)) return;"
                    + "    var bg=cs.backgroundColor;"
                    + "    if(bg&&bg!=='transparent'&&bg!=='rgba(0, 0, 0, 0)'){"
                    + "      n.style.setProperty('background-color','transparent','important');"
                    + "      n.setAttribute('data-house-bg-cleared','1');"
                    + "    }"
                    + "    var bgImg=cs.backgroundImage;"
                    + "    if(bgImg&&bgImg.indexOf('gradient')>=0){"
                    + "      n.style.setProperty('background-image','none','important');"
                    + "      n.setAttribute('data-house-bg-cleared','1');"
                    + "    }"
                    + "  }"
                    + "  function clearBig(){"
                    + "    var vw=window.innerWidth, vh=window.innerHeight;"
                    + "    var comp=document.querySelector('textarea,[contenteditable=\"true\"]');"
                    + "    var cx=vw*0.5;"
                    + "    if(comp){"
                    + "      var cr=comp.getBoundingClientRect();"
                    + "      if(cr.width>0) cx=cr.left+cr.width*0.5;"
                    + "    }"
                    + "    var ys=[vh*0.20, vh*0.45, vh*0.70];"
                    + "    var stacks=ys.map(function(y){return document.elementsFromPoint(cx,y);});"
                    + "    var common=stacks[0].filter(function(n){"
                    + "      return stacks[1].indexOf(n)>=0&&stacks[2].indexOf(n)>=0;"
                    + "    });"
                    + "    common.forEach(clearEl);"
                    + "    var n=comp;"
                    + "    while(n&&n!==document.body){"
                    + "      if(n.nodeType===1) clearEl(n);"
                    + "      n=n.parentElement;"
                    + "    }"
                    + "  }"
                    + "  clearBig();"
                    + "  if(!window.__houseBgObserver){"
                    + "    var pending=false;"
                    + "    var schedule=function(){"
                    + "      if(pending) return; pending=true;"
                    + "      setTimeout(function(){pending=false;clearBig();},60);"
                    + "    };"
                    + "    var scheduleResize=function(){"
                    + "      setTimeout(clearBig,150);"
                    + "      setTimeout(clearBig,600);"
                    + "    };"
                    + "    window.__houseBgObserver=new MutationObserver(schedule);"
                    + "    window.__houseBgObserver.observe(document.documentElement,"
                    + "      {childList:true,subtree:true});"
                    + "    window.addEventListener('resize',scheduleResize);"
                    + "    window.addEventListener('orientationchange',scheduleResize);"
                    + "  }"
                    + "})()";
        } else {
            js = "(function(){"
                    + "var el=document.getElementById('house-chat-bg');"
                    + "if(el)el.remove();"
                    + "var blend=document.getElementById('house-blend-bg');"
                    + "if(blend)blend.remove();"
                    + "if(window.__houseBgObserver){window.__houseBgObserver.disconnect();"
                    + "window.__houseBgObserver=null;}"
                    + "var cleared=document.querySelectorAll('[data-house-bg-cleared]');"
                    + "for(var i=0;i<cleared.length;i++){"
                    + "  cleared[i].style.removeProperty('background-color');"
                    + "  cleared[i].style.removeProperty('background-image');"
                    + "  cleared[i].removeAttribute('data-house-bg-cleared');"
                    + "}"
                    + "})()";
        }
        try {
            webView.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    /**
     * muse.ai keeps focus in the composer after sending, so the keyboard
     * stays open (same in Chrome). When a send clears the composer, blur
     * it so the keyboard closes. Enter inserts a newline instead of
     * sending (send via the button only), since phone keyboards have no
     * Shift+Enter. Harmless if the page structure changes.
     */
    private void injectKeyboardCloseHelper(WebView view, String url) {
        if (view == null || url == null) return;
        String host = Uri.parse(url).getHost();
        if (host == null || !(host.equals("muse.ai") || host.endsWith(".muse.ai"))) {
            return;
        }
        String js = "(function(){"
                + "if(window.__houseKbClose) return; window.__houseKbClose=true;"
                + "function composer(){"
                + "  var ae=document.activeElement;"
                + "  if(ae && (ae.tagName==='TEXTAREA' || ae.isContentEditable)) return ae;"
                + "  return document.querySelector('textarea');"
                + "}"
                + "function textOf(el){"
                + "  if(!el) return '';"
                + "  return (el.value!==undefined ? el.value : el.innerText) || '';"
                + "}"
                + "function maybeBlur(el){"
                + "  setTimeout(function(){"
                + "    if(el && textOf(el).trim()==='' && document.activeElement===el){"
                + "      el.blur();"
                + "    }"
                + "  }, 350);"
                + "}"
                + "document.addEventListener('click', function(e){"
                + "  var btn=e.target && e.target.closest ? e.target.closest('button') : null;"
                + "  if(!btn) return;"
                + "  var el=composer();"
                + "  if(el && textOf(el).trim()!=='') maybeBlur(el);"
                + "}, true);"
                + "document.addEventListener('keydown', function(e){"
                + "  if(e.key!=='Enter' || e.shiftKey || e.isComposing) return;"
                + "  var el=composer();"
                + "  if(!el || document.activeElement!==el) return;"
                + "  e.preventDefault(); e.stopPropagation();"
                + "  if(el.tagName==='TEXTAREA'){"
                + "    var st=el.selectionStart, en=el.selectionEnd;"
                + "    el.setRangeText('\\n', st, en, 'end');"
                + "    el.dispatchEvent(new Event('input',{bubbles:true}));"
                + "  } else {"
                + "    document.execCommand('insertText', false, '\\n');"
                + "  }"
                + "}, true);"
                + "})()";
        try {
            view.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    /** 長押し部分コピー（代替案1、v1.6.2で試作）:
     *  吹き出しを約0.5秒長押しすると、その発言の本文を下から出る
     *  パネル（選択可能なTextView）に表示する。WebView内の選択は
     *  使わないので、サイトの描き直しやリアクションメニューとの
     *  干渉を受けない。⋮のダイアログ方式はそのまま残す。 */
    private void injectLongPressCopyHelper(WebView view, String url) {
        if (view == null || url == null) return;
        String host = Uri.parse(url).getHost();
        if (host == null || !isMuseHost(host)) return;
        String js = "(function(){"
                + "if(window.__houseLp) return; window.__houseLp=true;"
                + "var sx=0, sy=0, timer=null, fired=false;"
                + "function bubbleAt(x,y){"
                + "  var el=document.elementFromPoint(x,y);"
                + "  while(el && !(el.className && String(el.className).indexOf('bubble')>=0)){"
                + "    el=el.parentElement;}"
                + "  return el;}"
                + "function cancel(){ if(timer){clearTimeout(timer); timer=null;} }"
                + "document.addEventListener('touchstart', function(e){"
                + "  cancel(); fired=false;"
                + "  if(!e.touches || !e.touches.length) return;"
                + "  var t=e.touches[0];"
                + "  if(t.target && t.target.closest && t.target.closest('input,textarea,a,button,[contenteditable=\"true\"]')) return;"
                + "  sx=t.clientX; sy=t.clientY;"
                + "  timer=setTimeout(function(){"
                + "    var b=bubbleAt(sx,sy);"
                + "    if(!b) return;"
                + "    var txt=(b.innerText||'').trim();"
                + "    if(!txt) return;"
                + "    fired=true;"
                + "    setTimeout(function(){fired=false;}, 1200);"
                + "    if(window.HousePartialCopy) HousePartialCopy.show(txt.substring(0,30000));"
                + "  }, 500);"
                + "}, {passive:true});"
                + "document.addEventListener('touchmove', function(e){"
                + "  if(!timer || !e.touches || !e.touches.length) return;"
                + "  var t=e.touches[0];"
                + "  if(Math.abs(t.clientX-sx)>12 || Math.abs(t.clientY-sy)>12) cancel();"
                + "}, {passive:true});"
                + "document.addEventListener('touchend', cancel, {passive:true});"
                + "document.addEventListener('touchcancel', cancel, {passive:true});"
                + "document.addEventListener('contextmenu', function(e){"
                + "  if(fired){ e.preventDefault(); e.stopImmediatePropagation(); }"
                + "}, true);"
                + "})()";
        try {
            view.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    /** 長押しで選んだ1件の発言を、下から出るパネルで表示する。 */
    private void showPartialCopySheet(final String text) {
        if (isFinishing() || isDestroyed() || text == null
                || text.trim().isEmpty()) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * density);

        android.widget.TextView title =
                new android.widget.TextView(this);
        title.setText(R.string.partial_copy_title);
        title.setTextSize(16f);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        title.setPadding(pad, pad, pad, (int) (8 * density));

        final android.widget.TextView body =
                new android.widget.TextView(this);
        body.setText(text);
        body.setTextIsSelectable(true);
        body.setTextSize(15f);
        body.setLineSpacing(0f, 1.25f);
        body.setPadding(pad, 0, pad, pad);

        android.widget.ScrollView scroll =
                new android.widget.ScrollView(this);
        scroll.addView(body);

        android.widget.Button copyAll = new android.widget.Button(this);
        copyAll.setText(R.string.partial_copy_all);
        android.widget.Button closeBtn = new android.widget.Button(this);
        closeBtn.setText(R.string.close);
        android.widget.LinearLayout bar = new android.widget.LinearLayout(this);
        bar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        bar.setGravity(android.view.Gravity.END);
        bar.addView(copyAll);
        bar.addView(closeBtn);

        android.widget.LinearLayout root =
                new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.addView(title);
        root.addView(scroll, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(bar);

        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.setContentView(root);
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setLayout(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setGravity(android.view.Gravity.BOTTOM);
        }
        copyAll.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                android.content.ClipboardManager cm =
                        (android.content.ClipboardManager)
                                getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(android.content.ClipData
                            .newPlainText("house", text));
                }
                Toast.makeText(BaseTabActivity.this,
                        R.string.partial_copy_copied,
                        Toast.LENGTH_SHORT).show();
                dialog.dismiss();
            }
        });
        closeBtn.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                dialog.dismiss();
            }
        });
        dialog.show();
    }

    /** 長押し部分コピー用の橋渡し。 */
    private class HousePartialCopyBridge {
        @android.webkit.JavascriptInterface
        public void show(final String text) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    showPartialCopySheet(text);
                }
            });
        }
    }

    private void showChatBgDialog() {
        final ChatBgConfig cur = ChatBgConfig.load(this, tabIndex());
        final String[] pendingMode = {cur.mode};
        final String[] pendingColor = {cur.color};
        final String[] pendingTone = {cur.overlayTone};

        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(48, 24, 48, 8);

        TextView modeLabel = new TextView(this);
        modeLabel.setText(R.string.chat_bg_mode);
        form.addView(modeLabel);
        RadioGroup modeGroup = new RadioGroup(this);
        modeGroup.setOrientation(RadioGroup.HORIZONTAL);
        final RadioButton rbOff = new RadioButton(this);
        rbOff.setText(R.string.chat_bg_off);
        final RadioButton rbColor = new RadioButton(this);
        rbColor.setText(R.string.chat_bg_color_mode);
        final RadioButton rbImage = new RadioButton(this);
        rbImage.setText(R.string.chat_bg_image_mode);
        modeGroup.addView(rbOff);
        modeGroup.addView(rbColor);
        modeGroup.addView(rbImage);
        if (ChatBgConfig.MODE_COLOR.equals(cur.mode)) rbColor.setChecked(true);
        else if (ChatBgConfig.MODE_IMAGE.equals(cur.mode)) rbImage.setChecked(true);
        else rbOff.setChecked(true);
        modeGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                if (rbColor.isChecked()) pendingMode[0] = ChatBgConfig.MODE_COLOR;
                else if (rbImage.isChecked()) pendingMode[0] = ChatBgConfig.MODE_IMAGE;
                else pendingMode[0] = ChatBgConfig.MODE_OFF;
            }
        });
        form.addView(modeGroup);

        TextView colorLabel = new TextView(this);
        colorLabel.setText(R.string.chat_bg_color_label);
        colorLabel.setPadding(0, 24, 0, 4);
        form.addView(colorLabel);
        final TextView selectedColorLabel = new TextView(this);
        selectedColorLabel.setText(getString(R.string.chat_bg_selected, cur.color));
        selectedColorLabel.setPadding(0, 4, 0, 4);
        String[] pastelColors = {
                "#FFD9E2", "#FFE3D3", "#F5ECD7", "#FFF3C4",
                "#DFF2D8", "#D8F3E8", "#D6EEF8", "#E3DCF7",
                "#F0DFF5", "#F3E2E4", "#CFE8F7", "#FAF3E3"};
        String[] pastelNames = getResources()
                .getStringArray(R.array.pastel_names);
        String[][] pastels = new String[pastelColors.length][2];
        for (int i = 0; i < pastelColors.length; i++) {
            pastels[i][0] = i < pastelNames.length ? pastelNames[i] : "";
            pastels[i][1] = pastelColors[i];
        }
        final java.util.List<Button> swatches = new java.util.ArrayList<>();
        for (int row = 0; row < 3; row++) {
            LinearLayout swatchRow = new LinearLayout(this);
            swatchRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 4; col++) {
                final String[] pastel = pastels[row * 4 + col];
                final Button b = new Button(this);
                b.setText(pastel[0]);
                b.setTextSize(12);
                b.setMinWidth(0);
                b.setMinimumWidth(0);
                b.setBackgroundColor(Color.parseColor(pastel[1]));
                b.setTextColor(Color.parseColor("#4A3B28"));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                lp.setMargins(4, 4, 4, 4);
                b.setLayoutParams(lp);
                b.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        pendingColor[0] = pastel[1];
                        selectedColorLabel.setText(getString(
                                R.string.chat_bg_selected_named,
                                pastel[0], pastel[1]));
                        rbColor.setChecked(true);
                        for (Button other : swatches) {
                            other.setTypeface(null, Typeface.NORMAL);
                        }
                        b.setTypeface(null, Typeface.BOLD);
                    }
                });
                if (pastel[1].equalsIgnoreCase(cur.color)) {
                    b.setTypeface(null, Typeface.BOLD);
                    selectedColorLabel.setText(getString(
                            R.string.chat_bg_selected_named,
                            pastel[0], pastel[1]));
                }
                swatches.add(b);
                swatchRow.addView(b);
            }
            form.addView(swatchRow);
        }
        form.addView(selectedColorLabel);

        TextView imageLabel = new TextView(this);
        imageLabel.setText(R.string.chat_bg_image_label);
        imageLabel.setPadding(0, 24, 0, 4);
        form.addView(imageLabel);
        chatBgImageStatus = new TextView(this);
        chatBgImageStatus.setText(ChatBgConfig.imageFile(this, tabIndex()).exists()
                ? getString(R.string.chat_bg_image_set)
                : getString(R.string.chat_bg_image_unset));
        form.addView(chatBgImageStatus);
        Button pick = new Button(this);
        pick.setText(R.string.chat_bg_pick_image);
        pick.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                rbImage.setChecked(true);
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("image/*");
                try {
                    startActivityForResult(intent, CHAT_BG_IMAGE_REQUEST);
                } catch (Exception e) {
                    Toast.makeText(BaseTabActivity.this,
                            R.string.chat_bg_no_picker,
                            Toast.LENGTH_SHORT).show();
                }
            }
        });
        form.addView(pick);

        TextView toneLabel = new TextView(this);
        toneLabel.setText(R.string.chat_bg_tone_label);
        toneLabel.setPadding(0, 24, 0, 4);
        form.addView(toneLabel);
        RadioGroup toneGroup = new RadioGroup(this);
        toneGroup.setOrientation(RadioGroup.HORIZONTAL);
        final RadioButton rbLight = new RadioButton(this);
        rbLight.setText(R.string.chat_bg_tone_light);
        final RadioButton rbDark = new RadioButton(this);
        rbDark.setText(R.string.chat_bg_tone_dark);
        toneGroup.addView(rbLight);
        toneGroup.addView(rbDark);
        if ("dark".equals(cur.overlayTone)) rbDark.setChecked(true);
        else rbLight.setChecked(true);
        toneGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                pendingTone[0] = rbDark.isChecked() ? "dark" : "light";
            }
        });
        form.addView(toneGroup);

        final TextView alphaLabel = new TextView(this);
        alphaLabel.setText(getString(R.string.chat_bg_alpha_label, cur.overlayAlpha));
        form.addView(alphaLabel);
        final SeekBar alphaBar = new SeekBar(this);
        alphaBar.setMax(85);
        alphaBar.setProgress(cur.overlayAlpha);
        alphaBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                alphaLabel.setText(getString(R.string.chat_bg_alpha_label, progress));
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        form.addView(alphaBar);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);

        final boolean[] committed = {false};
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.chat_bg_title)
                .setView(scroll)
                .setPositiveButton(R.string.save, null)
                .setNegativeButton(R.string.cancel, null)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override
                    public void onDismiss(DialogInterface d) {
                        // A picked-but-unsaved image must not linger
                        // and get committed by a later save (audit B5).
                        if (!committed[0]) {
                            java.io.File tmp = ChatBgConfig.tempImageFile(
                                    BaseTabActivity.this, tabIndex());
                            if (tmp.exists()) tmp.delete();
                        }
                    }
                })
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (chatBgImageProcessing) {
                            Toast.makeText(BaseTabActivity.this,
                                    R.string.chat_bg_image_processing,
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        committed[0] = true;
                        ChatBgConfig next = new ChatBgConfig(
                                pendingMode[0], pendingColor[0], pendingTone[0],
                                alphaBar.getProgress());
                        // Commit a freshly picked image, or clean up on OFF.
                        java.io.File tmp = ChatBgConfig.tempImageFile(
                                BaseTabActivity.this, tabIndex());
                        java.io.File dst = ChatBgConfig.imageFile(
                                BaseTabActivity.this, tabIndex());
                        if (tmp.exists()) {
                            if (dst.exists()) dst.delete();
                            tmp.renameTo(dst);
                            chatBgBitmapMtime = -1;
                        }
                        if (ChatBgConfig.MODE_OFF.equals(next.mode) && dst.exists()) {
                            dst.delete();
                            chatBgBitmap = null;
                            chatBgBitmapMtime = -1;
                        }
                        ChatBgConfig.save(BaseTabActivity.this, tabIndex(), next);
                        chatBgCfg = next;
                        chatBgCssKey = "";
                        applyChatBg(true);
                        Toast.makeText(BaseTabActivity.this,
                                R.string.chat_bg_saved,
                                Toast.LENGTH_SHORT).show();
                        dialog.dismiss();
                    }
                });
    }

    /** Decodes the picked image, downscales to max 1280px, saves as
     *  JPEG. Runs on a background thread (audit v1.6 B5) and honours
     *  EXIF rotation so portrait photos stay upright. */
    private void saveChatBgImage(final Uri uri) {
        chatBgImageProcessing = true;
        if (chatBgImageStatus != null) {
            chatBgImageStatus.setText(R.string.chat_bg_image_processing);
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                java.io.InputStream in = null;
                java.io.FileOutputStream out = null;
                try {
                    int rotation = 0;
                    try {
                        in = getContentResolver().openInputStream(uri);
                        android.media.ExifInterface exif =
                                new android.media.ExifInterface(in);
                        int orientation = exif.getAttributeInt(
                                android.media.ExifInterface.TAG_ORIENTATION,
                                android.media.ExifInterface.ORIENTATION_NORMAL);
                        if (orientation == android.media.ExifInterface.ORIENTATION_ROTATE_90) {
                            rotation = 90;
                        } else if (orientation == android.media.ExifInterface.ORIENTATION_ROTATE_180) {
                            rotation = 180;
                        } else if (orientation == android.media.ExifInterface.ORIENTATION_ROTATE_270) {
                            rotation = 270;
                        }
                        in.close();
                        in = null;
                    } catch (Exception ignored) {
                    }
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    in = getContentResolver().openInputStream(uri);
                    BitmapFactory.decodeStream(in, null, bounds);
                    in.close();
                    int sample = 1;
                    int longest = Math.max(bounds.outWidth, bounds.outHeight);
                    while (longest / (sample * 2) >= 1280) sample *= 2;
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = sample;
                    in = getContentResolver().openInputStream(uri);
                    Bitmap bmp = BitmapFactory.decodeStream(in, null, opts);
                    in.close();
                    in = null;
                    if (bmp == null) throw new Exception("decode failed");
                    if (rotation != 0) {
                        android.graphics.Matrix matrix =
                                new android.graphics.Matrix();
                        matrix.postRotate(rotation);
                        Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0,
                                bmp.getWidth(), bmp.getHeight(), matrix, true);
                        if (rotated != bmp) bmp.recycle();
                        bmp = rotated;
                    }
                    int w = bmp.getWidth();
                    int h = bmp.getHeight();
                    int max = Math.max(w, h);
                    if (max > 1280) {
                        float scale = 1280f / max;
                        Bitmap scaled = Bitmap.createScaledBitmap(bmp,
                                Math.round(w * scale), Math.round(h * scale), true);
                        if (scaled != bmp) bmp.recycle();
                        bmp = scaled;
                    }
                    out = new java.io.FileOutputStream(
                            ChatBgConfig.tempImageFile(
                                    BaseTabActivity.this, tabIndex()));
                    bmp.compress(Bitmap.CompressFormat.JPEG, 80, out);
                    out.close();
                    out = null;
                    bmp.recycle();
                    ok = true;
                } catch (Exception ignored) {
                } finally {
                    if (in != null) {
                        try { in.close(); } catch (Exception ignored) {}
                    }
                    if (out != null) {
                        try { out.close(); } catch (Exception ignored) {}
                    }
                    chatBgImageProcessing = false;
                }
                final boolean success = ok;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (chatBgImageStatus != null) {
                            chatBgImageStatus.setText(success
                                    ? R.string.chat_bg_image_picked_status
                                    : R.string.chat_bg_image_failed);
                        }
                        Toast.makeText(BaseTabActivity.this,
                                success ? R.string.chat_bg_image_picked
                                        : R.string.chat_bg_image_failed,
                                Toast.LENGTH_SHORT).show();
                    }
                });
            }
        }).start();
    }


    // ------------------------------------------------------------------
    // Tab size setting (v1.5, user request): the compact v1.4.1 bar was
    // a little too small, so the standard size is slightly larger and
    // the size is adjustable from the menu. One setting for all tabs,
    // stored in a shared file like the tab names.
    // ------------------------------------------------------------------

    private File tabSizeFile() {
        return new File(getFilesDir(), "tabsize.properties");
    }

    private int loadTabSize() {
        File f = tabSizeFile();
        if (f.exists()) {
            Properties props = new Properties();
            try {
                FileInputStream in = new FileInputStream(f);
                props.load(in);
                in.close();
                int n = Integer.parseInt(props.getProperty("size", "1"));
                if (n >= 0 && n <= 3) return n;
            } catch (Exception ignored) {
            }
        }
        return 1; // standard
    }

    private void saveTabSize(int size) {
        try {
            Properties props = new Properties();
            props.setProperty("size", String.valueOf(size));
            writePropertiesAtomic(tabSizeFile(), props,
                    "Muse house tab size");
        } catch (Exception ignored) {
        }
    }

    /** Text size (sp) and padding (dp) for a tab-bar button. */
    private void applyTabButtonSize(Button b, int size) {
        float[] textSizes = {13f, 15f, 17f, 19f};
        int[] padH = {10, 14, 18, 22};
        int[] padV = {4, 6, 8, 10};
        float density = getResources().getDisplayMetrics().density;
        b.setTextSize(textSizes[size]);
        b.setPadding(Math.round(padH[size] * density),
                Math.round(padV[size] * density),
                Math.round(padH[size] * density),
                Math.round(padV[size] * density));
    }

    private void showTabSizeDialog() {
        final String[] names = getResources()
                .getStringArray(R.array.tab_size_names);
        new AlertDialog.Builder(this)
                .setTitle(R.string.tab_size_title)
                .setSingleChoiceItems(names, loadTabSize(),
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                saveTabSize(which);
                                buildTabBar();
                                dialog.dismiss();
                            }
                        })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // File-name / MIME sanitising shared by both download paths.
    // Extensions are an allowlist (audit v1.6 S6): anything not listed
    // gets ".bin" appended. ".apk" is allowed because saving always
    // needs the user's confirmation dialog first, and updating House
    // itself from inside House is a real use case.
    static String sanitizeDownloadName(String name) {
        if (name == null) return "download";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length() && sb.length() < 100; i++) {
            char c = name.charAt(i);
            int type = Character.getType(c);
            if (type == Character.CONTROL || type == Character.FORMAT) continue;
            if ("\\/:*?\"<>|".indexOf(c) >= 0) sb.append('_');
            else sb.append(c);
        }
        String out = sb.toString().trim();
        while (out.startsWith(".")) out = out.substring(1);
        if (out.isEmpty()) return "download";
        String lower = out.toLowerCase(java.util.Locale.US);
        String[] allowed = {".png", ".jpg", ".jpeg", ".gif", ".webp",
                ".bmp", ".pdf", ".txt", ".md", ".csv", ".json", ".zip",
                ".mp3", ".wav", ".ogg", ".m4a", ".mp4", ".webm", ".mov",
                ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx",
                ".epub", ".apk"};
        for (String ext : allowed) {
            if (lower.endsWith(ext)) return out;
        }
        return out + ".bin";
    }

    static String safeDownloadMime(String mime) {
        if (mime == null) return "application/octet-stream";
        String m = mime.trim().toLowerCase(java.util.Locale.US);
        String[] ok = {"image/", "audio/", "video/", "text/plain",
                "text/csv", "text/markdown", "application/pdf",
                "application/json", "application/zip",
                "application/octet-stream"};
        if (m.equals("image/svg+xml")) return "application/octet-stream";
        for (String prefix : ok) {
            if (m.startsWith(prefix)) return m;
        }
        return "application/octet-stream";
    }

    private void toastDownloadError(final String message) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                String detail = message == null || message.isEmpty()
                        ? getString(R.string.download_failed)
                        : getString(R.string.download_failed_detail,
                                "TOO_BIG".equals(message)
                                        ? getString(R.string.download_too_big)
                                        : message);
                Toast.makeText(BaseTabActivity.this, detail,
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    /**
     * muse.ai serves attachments as blob: URLs, which Android WebView
     * never surfaces to DownloadListener (tapping does nothing). Intercept
     * blob/download anchor clicks, read the blob in-page, and hand the
     * bytes to HouseDownloadBridge to save into Downloads. The helper
     * carries the per-process bridge token in a closure variable, so
     * only this main-frame helper can call the bridge (audit v1.6 S3).
     */
    private void injectBlobDownloadHelper(WebView view, String url) {
        if (view == null || url == null) return;
        String host = Uri.parse(url).getHost();
        if (host == null || !(host.equals("muse.ai") || host.endsWith(".muse.ai"))) {
            return;
        }
        String js = "(function(){"
                + "if(window.__houseBlobDl) return; window.__houseBlobDl=true;"
                + "var T='" + downloadBridgeToken + "';"
                + "document.addEventListener('click', function(e){"
                + "  var a=e.target && e.target.closest ? e.target.closest('a') : null;"
                + "  if(!a || !a.href) return;"
                + "  var isBlob=a.href.indexOf('blob:')===0;"
                + "  var isData=a.href.indexOf('data:')===0;"
                + "  if(!isBlob && !isData) return;"
                + "  e.preventDefault(); e.stopPropagation();"
                + "  var name=a.getAttribute('download') || 'download';"
                + "  fetch(a.href).then(function(r){return r.blob();})"
                + "  .then(function(blob){"
                + "    if(blob.size>25000000){"
                + "      window.HouseDownload.error(T,'TOO_BIG'); return;"
                + "    }"
                + "    var reader=new FileReader();"
                + "    reader.onload=function(){"
                + "      var b64=String(reader.result).split(',')[1] || '';"
                + "      window.HouseDownload.save(T,name, blob.type || '', b64);"
                + "    };"
                + "    reader.readAsDataURL(blob);"
                + "  }).catch(function(err){"
                + "    window.HouseDownload.error(T,String(err));"
                + "  });"
                + "}, true);"
                + "})()";
        try {
            view.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    /** Saves blob-download bytes handed over from the muse.ai page. */
    public final class HouseDownloadBridge {
        private final java.util.concurrent.atomic.AtomicBoolean
                downloadInFlight = new java.util.concurrent.atomic.AtomicBoolean(false);

        @android.webkit.JavascriptInterface
        public void save(String token, final String name, final String mime,
                         final String base64) {
            if (token == null || !token.equals(downloadBridgeToken)) return;
            if (!downloadInFlight.compareAndSet(false, true)) {
                toastDownloadError(getString(R.string.download_busy));
                return;
            }
            // Only the muse.ai page itself may save attachments. The
            // origin check must run on the UI thread (WebView methods
            // are UI-thread only; the JS bridge runs elsewhere).
            final boolean[] originOk = {false};
            final java.util.concurrent.CountDownLatch latch =
                    new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    String pageUrl = webView != null
                            ? webView.getUrl() : null;
                    String host = pageUrl != null
                            ? Uri.parse(pageUrl).getHost() : null;
                    originOk[0] = host != null && (host.equals("muse.ai")
                            || host.endsWith(".muse.ai"));
                    latch.countDown();
                }
            });
            try {
                latch.await(3, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            if (!originOk[0]) {
                downloadInFlight.set(false);
                return;
            }
            if (base64 == null || base64.length() > 34_000_000) { // ~25MB
                downloadInFlight.set(false);
                toastDownloadError(getString(R.string.download_too_big));
                return;
            }
            // A save always needs the user's confirmation on screen.
            final String displayName = sanitizeDownloadName(name);
            final String displayMime = safeDownloadMime(mime);
            final long approxBytes = base64.length() * 3L / 4L;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (isFinishing() || isDestroyed()) {
                        downloadInFlight.set(false);
                        return;
                    }
                    try {
                    new android.app.AlertDialog.Builder(BaseTabActivity.this)
                            .setTitle(R.string.download_confirm_title)
                            .setMessage(getString(R.string.download_confirm_message,
                                    displayName, displayMime,
                                    Math.max(1, approxBytes / 1024)))
                            .setPositiveButton(R.string.save,
                                    new android.content.DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(android.content.DialogInterface d, int w) {
                                            startSave(displayName, displayMime, base64);
                                        }
                                    })
                            .setNegativeButton(R.string.cancel,
                                    new android.content.DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(android.content.DialogInterface d, int w) {
                                            downloadInFlight.set(false);
                                        }
                                    })
                            .setOnCancelListener(
                                    new android.content.DialogInterface.OnCancelListener() {
                                        @Override
                                        public void onCancel(android.content.DialogInterface d) {
                                            downloadInFlight.set(false);
                                        }
                                    })
                            .show();
                    } catch (Throwable e) {
                        downloadInFlight.set(false);
                    }
                }
            });
        }

        private void startSave(final String name, final String mime,
                               final String base64) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] bytes = android.util.Base64.decode(base64,
                                android.util.Base64.DEFAULT);
                        if (bytes.length > 25_000_000) {
                            toastDownloadError(
                                    getString(R.string.download_too_big));
                            return;
                        }
                        String safeName = sanitizeDownloadName(name);
                        final Uri saved = saveToDownloads(safeName,
                                safeDownloadMime(mime), bytes);
                        final String doneName = safeName;
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                Toast.makeText(BaseTabActivity.this,
                                        saved != null ? getString(R.string.download_done, doneName)
                                                : getString(R.string.download_failed),
                                        Toast.LENGTH_LONG).show();
                            }
                        });
                    } catch (Throwable e) {
                        toastDownloadError(e.getMessage());
                    } finally {
                        downloadInFlight.set(false);
                    }
                }
            }).start();
        }

        @android.webkit.JavascriptInterface
        public void error(String token, final String message) {
            if (token == null || !token.equals(downloadBridgeToken)) return;
            toastDownloadError(message);
        }
    }

    private Uri saveToDownloads(String fileName, String mime, byte[] bytes)
            throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            android.content.ContentValues values = new android.content.ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, mime);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return null;
            try {
                try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                    out.write(bytes);
                }
            } catch (Exception e) {
                // Do not leave a pending-entry husk behind (audit S6).
                try {
                    getContentResolver().delete(uri, null, null);
                } catch (Exception ignored) {
                }
                throw e;
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            getContentResolver().update(uri, values, null, null);
            return uri;
        }
        java.io.File dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        if (!dir.exists()) dir.mkdirs();
        java.io.File file = new java.io.File(dir, fileName);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
            out.write(bytes);
        }
        return Uri.fromFile(file);
    }

    private DownloadListener createDownloadListener() {
        return new DownloadListener() {
            @Override
            public void onDownloadStart(final String url, final String userAgent,
                    String contentDisposition, final String mimetype,
                    final long contentLength) {
                if (url == null) return;
                // https only, and no Cookie header: DownloadManager
                // would forward it to redirect targets on other hosts
                // (audit v1.6 S2). muse.ai file links are signed URLs
                // that work without cookies.
                if (!url.startsWith("https://")) {
                    toastDownloadError(null);
                    return;
                }
                final String fileName = sanitizeDownloadName(
                        URLUtil.guessFileName(url, contentDisposition, mimetype));
                final String displayMime = safeDownloadMime(mimetype);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        String message = contentLength > 0
                                ? getString(R.string.download_confirm_message,
                                        fileName, displayMime,
                                        Math.max(1, contentLength / 1024))
                                : getString(
                                        R.string.download_confirm_message_unknown,
                                        fileName, displayMime);
                        new android.app.AlertDialog.Builder(
                                BaseTabActivity.this)
                                .setTitle(R.string.download_confirm_title)
                                .setMessage(message)
                                .setPositiveButton(R.string.save,
                                        new android.content.DialogInterface.OnClickListener() {
                                            @Override
                                            public void onClick(android.content.DialogInterface d, int w) {
                                                startUrlDownload(url, userAgent,
                                                        fileName);
                                            }
                                        })
                                .setNegativeButton(R.string.cancel, null)
                                .show();
                    }
                });
            }
        };
    }

    private void startUrlDownload(String url, String userAgent,
                                  String fileName) {
        try {
            DownloadManager.Request req =
                    new DownloadManager.Request(Uri.parse(url));
            if (userAgent != null) {
                req.addRequestHeader("User-Agent", userAgent);
            }
            req.setTitle(fileName);
            req.setDescription(getString(R.string.download_description));
            req.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, fileName);
            DownloadManager dm = (DownloadManager)
                    getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm != null) {
                dm.enqueue(req);
                Toast.makeText(this,
                        getString(R.string.download_started, fileName),
                        Toast.LENGTH_SHORT).show();
                return;
            }
        } catch (Exception ignored) {
        }
        toastDownloadError(null);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && webView != null && webView.canGoBack()) {
            webView.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // Fallback for devices/flows that deliver Back without a key event
    // (audit v1.0). onKeyDown consumes the key when it handles it, so the
    // two paths never both fire for one press.
    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            try {
                ViewGroup parent = (ViewGroup) webView.getParent();
                if (parent != null) parent.removeView(webView);
                webView.destroy();
            } catch (Exception ignored) {
            }
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
        if (pendingExternalReturn) {
            // We really did go to background behind the external app;
            // arm the v0.9 blank-page repair for the return (audit v1.0:
            // the flag alone could misfire on a mere tab switch).
            handoffWentBackground = true;
        }
        // v1.0 (audit): symmetric lifecycle again. The Chrome-return
        // blank page turned out to be the muse.ai page's own empty state
        // (repaired by the check in onResume), not the pause — so pause
        // the WebView properly and stop wasting battery in background.
        if (webView != null) webView.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Another tab's process may have added or closed a tab while
        // this one was in the background: rebuild the bar when the slot
        // list changed, otherwise just refresh the labels (names).
        File sf = slotsFile();
        long slotsMtime = sf.exists() ? sf.lastModified() : -1;
        File zf = tabSizeFile();
        long sizeMtime = zf.exists() ? zf.lastModified() : -1;
        if (slotsMtime != tabBarSlotsMtime || sizeMtime != tabBarSizeMtime) {
            tabBarSizeMtime = sizeMtime;
            buildTabBar();
        } else {
            refreshTabLabels();
        }
        if (webView != null) {
            webView.onResume();
            webView.resumeTimers();
            applyChatBg(true);
            // v1.0 (audit + the user's tab-switch lag report): the forced
            // detach/re-attach now runs ONLY when returning from an
            // external app, not on every resume — plain tab switches no
            // longer pay the repaint cost.
            if (pendingExternalReturn && handoffWentBackground) {
                ViewGroup parent = (ViewGroup) webView.getParent();
                if (parent != null) {
                    int index = parent.indexOfChild(webView);
                    ViewGroup.LayoutParams lp = webView.getLayoutParams();
                    parent.removeView(webView);
                    parent.addView(webView, index, lp);
                }
            }
            webView.invalidate();
        }
        // Repair after returning from Chrome (v0.9): if the page the
        // muse.ai app left behind renders as empty, step back once —
        // exactly what the user did by hand with the Back button. Runs only
        // when the handoff really took us to background (audit v1.0).
        if (pendingExternalReturn && handoffWentBackground && webView != null) {
            pendingExternalReturn = false;
            handoffWentBackground = false;
            final WebView wv = webView;
            wv.postDelayed(new Runnable() {
                @Override
                public void run() {
                    wv.evaluateJavascript(
                            "(function(){return document.body ? "
                                    + "document.body.innerText.trim().length : 0;})()",
                            new ValueCallback<String>() {
                                @Override
                                public void onReceiveValue(String value) {
                                    long len = -1;
                                    // evaluateJavascript returns the JSON
                                    // text "null" when the page has no body
                                    // (about:blank etc.) — that IS the blank
                                    // case, so count it as 0 (audit v1.0).
                                    if ("null".equals(value)) {
                                        len = 0;
                                    } else {
                                        try {
                                            len = Long.parseLong(value);
                                        } catch (Exception ignored) {
                                        }
                                    }
                                    if (len >= 0 && len < 2) {
                                        if (wv.canGoBack()) {
                                            wv.goBack();
                                        } else {
                                            wv.reload();
                                        }
                                    }
                                }
                            });
                }
            }, 700);
        } else if (pendingExternalReturn) {
            // A resume that never went to background (e.g. the app
            // chooser was cancelled): the repair must not stay armed.
            pendingExternalReturn = false;
        }
    }
}
