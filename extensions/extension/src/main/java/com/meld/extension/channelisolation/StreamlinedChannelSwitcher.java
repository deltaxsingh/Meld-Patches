package com.meld.extension.channelisolation;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Provides a streamlined native Material 3 channel switcher dialog directly over the app when the
 * user taps the YouTube channel avatar in the Account Menu or selects "Switch YouTube channel" in
 * Settings, avoiding the full-screen {@code music.youtube.com} WebView detour.
 */
@SuppressWarnings("unused")
public final class StreamlinedChannelSwitcher {
    private static final String TAG = "MeldChannelSwitcher";
    private static final String SWITCH_CHANNEL_SCREEN = "com.metrolist.shared.ui.navigation.Screen$SwitchChannel";
    private static final int CACHE_SCHEMA_VERSION = 3;

    // Dark Material 3 palette matching Meld's original "Choose a YouTube channel" AlertDialog.
    private static final int COLOR_DIALOG_BG = 0xFF1D222B;
    private static final int COLOR_CARD_BG = 0xFF232934;
    private static final int COLOR_CARD_ACTIVE_BG = 0xFF2B6EC2;
    private static final int COLOR_RIPPLE = 0x33D3E4FF;
    private static final int COLOR_TITLE = 0xFFE8ECF2;
    private static final int COLOR_BODY = 0xFFC2C8D2;
    private static final int COLOR_ACTIVE_TEXT = 0xFFFFFFFF;
    private static final int COLOR_ACTIVE_SUBTEXT = 0xFFDCEAFF;
    private static final int COLOR_SUBTEXT = 0xFFB8C0CC;
    private static final int COLOR_ACCENT = 0xFFA8C7FA;
    private static final int COLOR_DEBUG_PILL_BG = 0xFF2B3445;
    private static final int COLOR_RADIO_ACTIVE = 0xFFDCEAFF;
    private static final int COLOR_RADIO_UNSELECTED = 0xFFD0D5DD;
    private static final int COLOR_SPOTIFY_CONNECTED = 0xFF1ED760;
    private static final int COLOR_SPOTIFY_CONNECTED_ACTIVE = 0xFFB9F6CA;
    private static final int COLOR_SPOTIFY_EXPIRED = 0xFFF2B8B5;
    private static final int COLOR_SPOTIFY_DISCONNECTED = 0xFF9AA3B2;
    private static final int COLOR_SPOTIFY_DISCONNECTED_ACTIVE = 0xFFC9DDF8;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService NETWORK_EXECUTOR = Executors.newFixedThreadPool(2);
    private static final LruCache<String, Bitmap> AVATAR_CACHE = new LruCache<>(24);
    private static final WeakHashMap<Object, Object> SWITCH_WRAPPER_CACHE = new WeakHashMap<>();

    private static volatile WeakReference<Object> accountMenuStateRef;
    private static volatile boolean openedFromAccountMenuPending;
    private static volatile boolean bypassToWebSwitcher;
    private static volatile WeakReference<Dialog> activeDialogRef;
    private static volatile Boolean cachedHasMeldSpotify;

    private StreamlinedChannelSwitcher() {
    }

    /**
     * Hooked into {@code AccountMenu(onClose, ...)} at entry to capture the host
     * {@code showAccountMenu: MutableState<Boolean>} so backing out of the channel switcher can
     * cleanly reopen the Account Menu.
     */
    public static void onAccountMenuComposed(Object onCloseLambda) {
        if (onCloseLambda == null) {
            return;
        }
        try {
            Object state = findAccountMenuMutableState(onCloseLambda);
            if (state != null) {
                WeakReference<Object> prev = accountMenuStateRef;
                boolean changed = (prev == null || prev.get() != state);
                accountMenuStateRef = new WeakReference<>(state);
                if (changed && ChannelDebugLog.isEnabled()) {
                    ChannelDebugLog.log("AccountMenu", "Captured showAccountMenu state (" + state.getClass().getSimpleName() + ")");
                }
            } else if (ChannelDebugLog.isEnabled()) {
                ChannelDebugLog.log("AccountMenu", "No MutableState found in onClose lambda (" + onCloseLambda.getClass().getName() + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to inspect AccountMenu onClose state", t);
            ChannelDebugLog.log("AccountMenu", "Failed inspecting onClose state", t);
        }
    }

    /**
     * Hooked into {@code AccountMenu(onClose, ..., onNavigateToSwitchChannel, ...)} to wrap
     * {@code p3} ({@code onNavigateToSwitchChannel: Function0}) so we deterministically know when
     * {@code Navigator.navigate(Screen.SwitchChannel)} originated from the Account Menu rather than
     * from Settings. Cached by original lambda identity to keep Compose recomposition stable.
     */
    public static Object wrapAccountMenuSwitchChannel(final Object originalFn) {
        if (originalFn == null) {
            return null;
        }
        try {
            synchronized (SWITCH_WRAPPER_CACHE) {
                Object existing = SWITCH_WRAPPER_CACHE.get(originalFn);
                if (existing != null) {
                    return existing;
                }
            }
            Class<?> fn0Class = Class.forName("kotlin.jvm.functions.Function0");
            if (!fn0Class.isInstance(originalFn)) {
                ChannelDebugLog.log("AccountMenu", "wrap skipped: not Function0 (" + originalFn.getClass().getName() + ")");
                return originalFn;
            }
            final Method invokeMethod = fn0Class.getMethod("invoke");
            Object proxy = Proxy.newProxyInstance(
                    fn0Class.getClassLoader(),
                    new Class<?>[]{fn0Class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxyObj, Method method, Object[] args) throws Throwable {
                            String name = method.getName();
                            if ("invoke".equals(name) && (args == null || args.length == 0)) {
                                ChannelDebugLog.log("AccountMenu", "Profile avatar tapped -> invoking onSwitchChannel");
                                openedFromAccountMenuPending = true;
                                try {
                                    return invokeMethod.invoke(originalFn);
                                } finally {
                                    openedFromAccountMenuPending = false;
                                }
                            }
                            if ("equals".equals(name) && args != null && args.length == 1) {
                                return proxyObj == args[0];
                            }
                            if ("hashCode".equals(name)) {
                                return System.identityHashCode(proxyObj);
                            }
                            if ("toString".equals(name)) {
                                return "MeldStreamlinedSwitchWrapper";
                            }
                            return method.invoke(originalFn, args);
                        }
                    }
            );
            synchronized (SWITCH_WRAPPER_CACHE) {
                SWITCH_WRAPPER_CACHE.put(originalFn, proxy);
            }
            if (ChannelDebugLog.isEnabled()) {
                ChannelDebugLog.log("AccountMenu", "Wrapped onNavigateToSwitchChannel lambda");
            }
            return proxy;
        } catch (Throwable t) {
            Log.w(TAG, "Could not wrap AccountMenu switch callback", t);
            ChannelDebugLog.log("AccountMenu", "Could not wrap switch callback", t);
            return originalFn;
        }
    }

    /**
     * Hooked at the start of {@code Navigator.navigate(Screen)}.
     *
     * @return {@code true} if navigation to {@code Screen.SwitchChannel} was intercepted and
     * handled by the native streamlined dialog; {@code false} to let original navigation proceed.
     */
    public static boolean shouldInterceptNavigation(final Object navigator, final Object screen) {
        if (screen == null || !SWITCH_CHANNEL_SCREEN.equals(screen.getClass().getName())) {
            return false;
        }
        if (bypassToWebSwitcher) {
            ChannelDebugLog.log("Navigator", "Bypass flag set -> allowing WebView Screen.SwitchChannel");
            bypassToWebSwitcher = false;
            return false;
        }
        final boolean openedFromAccountMenu = openedFromAccountMenuPending;
        try {
            final Activity activity = ChannelIsolationManager.getCurrentActivity();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                ChannelDebugLog.log("Navigator", "Cannot intercept SwitchChannel: no active foreground Activity");
                return false;
            }
            final SessionCredentials creds = readCurrentCredentials();
            if (creds == null || !creds.isSignedIn()) {
                String reason = (creds == null)
                        ? "Settings.shared unavailable"
                        : ("Not signed in (cookieLen=" + creds.cookie.length()
                        + " sapisid=" + creds.hasSapisid()
                        + " p3=" + creds.has3Papisid()
                        + " p1=" + creds.has1Papisid() + ")");
                ChannelDebugLog.log("Navigator", "Declining interception: " + reason);
                if (ChannelDebugLog.isEnabled()) {
                    ChannelDebugLog.showDebugDialog(
                            activity,
                            "Channel Switcher Debug (Pre-check Failed)",
                            reason,
                            new Runnable() {
                                @Override
                                public void run() {
                                    fallbackToWebSwitcher(navigator, screen, "user opened web switcher from debug dialog");
                                }
                            }
                    );
                    return true;
                }
                return false;
            }

            ChannelDebugLog.log("Navigator", "Intercepted Screen.SwitchChannel fromAccountMenu=" + openedFromAccountMenu
                    + " dataSync=" + ChannelDebugLog.maskChannel(ChannelIsolationManager.normalizeChannelId(creds.dataSyncId, creds.authUser))
                    + " authUser=" + (isBlank(creds.authUser) ? "0" : creds.authUser)
                    + " cookieLen=" + creds.cookie.length()
                    + " hasMeldSpotify=" + hasMeldSpotify());

            Runnable showTask = new Runnable() {
                @Override
                public void run() {
                    showSwitcherDialog(activity, navigator, screen, creds, openedFromAccountMenu);
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                showTask.run();
            } else {
                MAIN_HANDLER.post(showTask);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Streamlined switcher interception failed; falling back to WebView", t);
            ChannelDebugLog.log("Navigator", "Interception threw exception", t);
            return false;
        }
    }

    private static void showSwitcherDialog(
            final Activity activity,
            final Object navigator,
            final Object screen,
            final SessionCredentials creds,
            final boolean openedFromAccountMenu
    ) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        dismissActiveDialogQuietly();

        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);

        final SwitcherSession session = new SwitcherSession(
                activity,
                dialog,
                navigator,
                screen,
                creds,
                openedFromAccountMenu
        );

        View rootView = session.buildContentView();
        dialog.setContentView(rootView);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = window.getAttributes();
            DisplayMetrics dm = activity.getResources().getDisplayMetrics();
            // Match Material 3 AlertDialog proportions (280dp..340dp wide with comfortable side margins).
            int maxDialogWidth = dp(activity, 340);
            int targetWidth = Math.min(dm.widthPixels - dp(activity, 56), maxDialogWidth);
            lp.width = Math.max(targetWidth, dp(activity, 280));
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.dimAmount = 0.60f;
            window.setAttributes(lp);
        }

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                session.onDialogDismissed();
            }
        });

        activeDialogRef = new WeakReference<>(dialog);

        // Immediately display valid cached channels if available for the same Google account.
        List<ChannelItem> cached = loadCachedChannels(creds.ownerKey);
        if (cached != null && !cached.isEmpty()) {
            ChannelDebugLog.log("Switcher", "Showing " + cached.size() + " cached channels immediately");
            session.renderChannels(cached);
        } else {
            ChannelDebugLog.log("Switcher", "No cached channels for owner -> showing loading spinner");
            session.renderLoading();
        }

        try {
            dialog.show();
        } catch (Throwable t) {
            Log.w(TAG, "Failed showing streamlined switcher dialog; falling back to WebView", t);
            ChannelDebugLog.log("Switcher", "dialog.show() failed", t);
            activeDialogRef = null;
            fallbackToWebSwitcher(navigator, screen, "dialog.show() threw " + t.getClass().getSimpleName());
            return;
        }

        // Always refresh the channel list silently from InnerTube in the background.
        session.fetchLiveChannels(cached);
    }

    private static void dismissActiveDialogQuietly() {
        WeakReference<Dialog> ref = activeDialogRef;
        activeDialogRef = null;
        if (ref == null) {
            return;
        }
        Dialog existing = ref.get();
        if (existing != null && existing.isShowing()) {
            try {
                existing.setOnDismissListener(null);
                existing.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void fallbackToWebSwitcher(final Object navigator, final Object screen, final String reason) {
        ChannelDebugLog.log("Switcher", "Falling back to WebView Screen.SwitchChannel: " + reason);
        if (navigator == null || screen == null) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    Class<?> screenClass = Class.forName("com.metrolist.shared.ui.navigation.Screen");
                    Method navigateMethod = navigator.getClass().getMethod("navigate", screenClass);
                    bypassToWebSwitcher = true;
                    try {
                        navigateMethod.invoke(navigator, screen);
                    } finally {
                        bypassToWebSwitcher = false;
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Fallback navigation to Screen.SwitchChannel failed", t);
                    ChannelDebugLog.log("Switcher", "Fallback navigate() failed", t);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            MAIN_HANDLER.post(task);
        }
    }

    private static void reopenAccountMenu() {
        WeakReference<Object> ref = accountMenuStateRef;
        if (ref == null) {
            ChannelDebugLog.log("AccountMenu", "reopenAccountMenu skipped: state ref is null");
            return;
        }
        final Object state = ref.get();
        if (state == null) {
            ChannelDebugLog.log("AccountMenu", "reopenAccountMenu skipped: state GC'd");
            return;
        }
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Method setValue = state.getClass().getMethod("setValue", Object.class);
                    setValue.invoke(state, Boolean.TRUE);
                    ChannelDebugLog.log("AccountMenu", "Reopened AccountMenu via showAccountMenu=true");
                } catch (Throwable t) {
                    Log.w(TAG, "Could not reopen AccountMenu", t);
                    ChannelDebugLog.log("AccountMenu", "Failed reopening AccountMenu", t);
                }
            }
        });
    }

    private static Object findAccountMenuMutableState(Object lambda) {
        Object fallbackBooleanState = null;
        Class<?> clazz = lambda.getClass();
        while (clazz != null && clazz != Object.class) {
            for (Field field : clazz.getDeclaredFields()) {
                try {
                    field.setAccessible(true);
                    Object val = field.get(lambda);
                    if (val == null) {
                        continue;
                    }
                    String typeName = val.getClass().getName();
                    if (!typeName.contains("MutableState")) {
                        continue;
                    }
                    Method getValue = val.getClass().getMethod("getValue");
                    Object current = getValue.invoke(val);
                    if (Boolean.TRUE.equals(current)) {
                        return val;
                    }
                    if (current instanceof Boolean && fallbackBooleanState == null) {
                        fallbackBooleanState = val;
                    }
                } catch (Throwable ignored) {
                }
            }
            clazz = clazz.getSuperclass();
        }
        return fallbackBooleanState;
    }

    // -------------------------------------------------------------------------
    // Dialog session controller
    // -------------------------------------------------------------------------

    private static final class SwitcherSession {
        private final Activity activity;
        private final Dialog dialog;
        private final Object navigator;
        private final Object screen;
        private final SessionCredentials creds;
        private final boolean openedFromAccountMenu;
        private final boolean showSpotifyPairing;

        private FrameLayout contentHost;
        private LinearLayout listContainer;
        private List<ChannelItem> displayedItems = new ArrayList<>();
        private final List<RowBinding> rowBindings = new ArrayList<>();
        private boolean hasRenderedList;
        private boolean switching;
        private boolean dismissed;
        private boolean suppressReopenAccountMenu;

        SwitcherSession(
                Activity activity,
                Dialog dialog,
                Object navigator,
                Object screen,
                SessionCredentials creds,
                boolean openedFromAccountMenu
        ) {
            this.activity = activity;
            this.dialog = dialog;
            this.navigator = navigator;
            this.screen = screen;
            this.creds = creds;
            this.openedFromAccountMenu = openedFromAccountMenu;
            this.showSpotifyPairing = hasMeldSpotify();
        }

        View buildContentView() {
            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(dp(activity, 24), dp(activity, 24), dp(activity, 24), dp(activity, 22));

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(COLOR_DIALOG_BG);
            bg.setCornerRadius(dp(activity, 28));
            root.setBackground(bg);

            // Header row: Material 3 headlineSmall title + optional Debug pill (only when Debug mode is on)
            LinearLayout headerRow = new LinearLayout(activity);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(Gravity.TOP);

            TextView title = new TextView(activity);
            title.setText("Choose a YouTube channel");
            title.setTextColor(COLOR_TITLE);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
            title.setLineSpacing(dp(activity, 2), 1f);
            title.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            // Long-pressing the title always opens the Debug Log Viewer, even when Debug mode is off.
            title.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    ChannelDebugLog.showDebugDialog(activity, "Channel Isolation Debug Log", null, null);
                    return true;
                }
            });
            headerRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (ChannelDebugLog.isEnabled()) {
                TextView debugPill = new TextView(activity);
                debugPill.setText("Debug");
                debugPill.setTextColor(COLOR_ACCENT);
                debugPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                debugPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                debugPill.setPadding(dp(activity, 10), dp(activity, 5), dp(activity, 10), dp(activity, 5));
                debugPill.setClickable(true);
                debugPill.setFocusable(true);
                GradientDrawable pillBg = new GradientDrawable();
                pillBg.setColor(COLOR_DEBUG_PILL_BG);
                pillBg.setCornerRadius(dp(activity, 12));
                GradientDrawable pillMask = new GradientDrawable();
                pillMask.setColor(Color.WHITE);
                pillMask.setCornerRadius(dp(activity, 12));
                debugPill.setBackground(new RippleDrawable(ColorStateList.valueOf(COLOR_RIPPLE), pillBg, pillMask));
                debugPill.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        ChannelDebugLog.showDebugDialog(
                                activity,
                                "Channel Isolation Debug Log",
                                null,
                                new Runnable() {
                                    @Override
                                    public void run() {
                                        suppressReopenAccountMenu = true;
                                        safeDismissDialog();
                                        fallbackToWebSwitcher(navigator, screen, "manual web switcher from debug pill");
                                    }
                                }
                        );
                    }
                });
                LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                pillLp.leftMargin = dp(activity, 8);
                pillLp.topMargin = dp(activity, 4);
                headerRow.addView(debugPill, pillLp);
            }

            root.addView(headerRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            TextView subtitle = new TextView(activity);
            subtitle.setText("This Google account has multiple channels. Pick the one you want to use.");
            subtitle.setTextColor(COLOR_BODY);
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            subtitle.setLineSpacing(dp(activity, 2), 1f);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            subLp.topMargin = dp(activity, 14);
            subLp.bottomMargin = dp(activity, 16);
            root.addView(subtitle, subLp);

            contentHost = new FrameLayout(activity);
            root.addView(contentHost, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            return root;
        }

        void renderLoading() {
            contentHost.removeAllViews();
            rowBindings.clear();
            hasRenderedList = false;

            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER);
            box.setPadding(0, dp(activity, 24), 0, dp(activity, 24));

            ProgressBar spinner = new ProgressBar(activity);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(COLOR_ACCENT));
            int size = dp(activity, 32);
            box.addView(spinner, new LinearLayout.LayoutParams(size, size));

            TextView label = new TextView(activity);
            label.setText("Loading channels\u2026");
            label.setTextColor(COLOR_BODY);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            labelLp.topMargin = dp(activity, 12);
            box.addView(label, labelLp);

            contentHost.addView(box, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));
        }

        void renderChannels(List<ChannelItem> items) {
            displayedItems = new ArrayList<>(items);
            contentHost.removeAllViews();
            rowBindings.clear();
            hasRenderedList = true;

            int maxListHeight = Math.min(
                    dp(activity, 400),
                    (int) (activity.getResources().getDisplayMetrics().heightPixels * 0.55f)
            );
            ScrollView scrollView = new MaxHeightScrollView(activity, maxListHeight);
            scrollView.setVerticalScrollBarEnabled(false);
            scrollView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

            listContainer = new LinearLayout(activity);
            listContainer.setOrientation(LinearLayout.VERTICAL);
            scrollView.addView(listContainer, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            String currentChannelKey = ChannelIsolationManager.normalizeChannelId(creds.dataSyncId, creds.authUser);
            int activeIndex = resolveActiveIndex(items, currentChannelKey);
            ChannelDebugLog.log("Switcher", "Rendering " + items.size() + " channels (activeIndex=" + activeIndex
                    + ", current=" + ChannelDebugLog.maskChannel(currentChannelKey) + ")");

            for (int i = 0; i < items.size(); i++) {
                final int index = i;
                final ChannelItem item = items.get(i);
                final boolean isActive = (i == activeIndex);
                RowBinding binding = createChannelRow(item, isActive, index);
                rowBindings.add(binding);

                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                if (i > 0) {
                    rowLp.topMargin = dp(activity, 8);
                }
                listContainer.addView(binding.card, rowLp);
            }

            contentHost.addView(scrollView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));
        }

        private int resolveActiveIndex(List<ChannelItem> items, String currentChannelKey) {
            if (currentChannelKey != null) {
                for (int i = 0; i < items.size(); i++) {
                    String selId = items.get(i).selectionDataSyncId();
                    String key = ChannelIsolationManager.normalizeChannelId(selId, creds.authUser);
                    if (currentChannelKey.equals(key)) {
                        return i;
                    }
                }
            }
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).isSelected) {
                    return i;
                }
            }
            return -1;
        }

        private RowBinding createChannelRow(final ChannelItem item, final boolean isActive, final int index) {
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12));
            card.setClickable(true);
            card.setFocusable(true);
            card.setBackground(createCardBackground(activity, isActive));

            // 40dp circular channel avatar (matching AccountPicker.kt)
            final ImageView avatarView = new ImageView(activity);
            avatarView.setScaleType(ImageView.ScaleType.CENTER_CROP);
            avatarView.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setOval(0, 0, view.getWidth(), view.getHeight());
                }
            });
            avatarView.setClipToOutline(true);
            int avatarSize = dp(activity, 40);
            LinearLayout.LayoutParams avatarLp = new LinearLayout.LayoutParams(avatarSize, avatarSize);
            card.addView(avatarView, avatarLp);
            bindAvatar(avatarView, item.displayName(), item.thumbnailUrl, avatarSize);

            // Text column matching AccountPicker.kt (Name, @handle, byline, plus paired Spotify status)
            LinearLayout textCol = new LinearLayout(activity);
            textCol.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textColLp = new LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f
            );
            textColLp.leftMargin = dp(activity, 12);
            textColLp.rightMargin = dp(activity, 10);
            card.addView(textCol, textColLp);

            TextView nameView = new TextView(activity);
            nameView.setText(item.displayName());
            nameView.setTextColor(isActive ? COLOR_ACTIVE_TEXT : COLOR_TITLE);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
            nameView.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(nameView);

            String handle = trimToNull(item.channelHandle);
            if (handle != null) {
                TextView handleView = new TextView(activity);
                handleView.setText(handle);
                handleView.setTextColor(isActive ? COLOR_ACTIVE_SUBTEXT : COLOR_SUBTEXT);
                handleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                handleView.setSingleLine(true);
                handleView.setEllipsize(TextUtils.TruncateAt.END);
                textCol.addView(handleView);
            }

            String byline = trimToNull(item.byline);
            if (byline != null && !byline.equalsIgnoreCase(handle)) {
                TextView bylineView = new TextView(activity);
                bylineView.setText(byline);
                bylineView.setTextColor(isActive ? COLOR_ACTIVE_SUBTEXT : COLOR_SUBTEXT);
                bylineView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                bylineView.setSingleLine(true);
                bylineView.setEllipsize(TextUtils.TruncateAt.END);
                textCol.addView(bylineView);
            }

            if (showSpotifyPairing) {
                String selId = item.selectionDataSyncId();
                String channelKey = ChannelIsolationManager.normalizeChannelId(selId, creds.authUser);
                SpotifyPairStatus spotify = readPairedSpotifyStatus(channelKey);
                if (spotify != null) {
                    TextView spotifyView = new TextView(activity);
                    spotifyView.setText(spotify.label);
                    spotifyView.setTextColor(spotify.colorFor(isActive));
                    spotifyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                    spotifyView.setSingleLine(true);
                    spotifyView.setEllipsize(TextUtils.TruncateAt.END);
                    LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    spLp.topMargin = dp(activity, 2);
                    textCol.addView(spotifyView, spLp);
                }
            }

            // Right trailing indicator: Material 3 radio circle normally, replaced with spinner while switching
            FrameLayout indicatorHost = new FrameLayout(activity);
            int indicatorSize = dp(activity, 22);
            LinearLayout.LayoutParams indLp = new LinearLayout.LayoutParams(indicatorSize, indicatorSize);
            card.addView(indicatorHost, indLp);

            RadioIndicatorView radioView = new RadioIndicatorView(activity, isActive);
            indicatorHost.addView(radioView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            ));

            ProgressBar rowSpinner = new ProgressBar(activity);
            rowSpinner.setIndeterminateTintList(ColorStateList.valueOf(isActive ? COLOR_ACTIVE_TEXT : COLOR_ACCENT));
            rowSpinner.setVisibility(View.GONE);
            indicatorHost.addView(rowSpinner, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            ));

            final RowBinding binding = new RowBinding(card, radioView, rowSpinner);
            card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onChannelTapped(item, isActive, binding);
                }
            });
            return binding;
        }

        private void onChannelTapped(final ChannelItem item, boolean isActive, final RowBinding tappedRow) {
            if (switching || dismissed) {
                return;
            }
            if (isActive) {
                ChannelDebugLog.log("Switcher", "Tapped active channel \"" + item.displayName() + "\" -> closing");
                safeDismissDialog();
                return;
            }

            final String targetDataSyncId = item.selectionDataSyncId();
            final String targetDelegatedPageId = (item.delegatedPageId != null) ? item.delegatedPageId : "";
            ChannelDebugLog.log("Switcher", "Tapped channel \"" + item.displayName()
                    + "\" target=" + ChannelDebugLog.maskChannel(ChannelIsolationManager.normalizeChannelId(targetDataSyncId, creds.authUser))
                    + " brand=" + !targetDelegatedPageId.isEmpty()
                    + " hasPageId=" + !isBlank(item.pageId)
                    + " hasSigninUrl=" + !isBlank(item.signinUrl));

            if (isBlank(targetDataSyncId)) {
                handleFallbackOrDebug("Selected channel lacks dataSyncId/pageId (requires interactive signinUrl)");
                return;
            }

            setSwitchingState(true, tappedRow);

            NETWORK_EXECUTOR.execute(new Runnable() {
                @Override
                public void run() {
                    final String[] previousDelegation = readDelegatedSessionState();
                    // Pre-install delegatedSessionId & delegatedSessionDataSyncId before
                    // validateAndSaveCredentials so syncToInnerTube publishes the exact
                    // X-Goog-PageId immediately and launchDelegatedSessionResolution becomes a
                    // fast no-op with no background session-replacement race against Activity reload.
                    writeDelegatedSessionState(targetDelegatedPageId, targetDataSyncId);

                    invokeValidateAndSaveCredentials(
                            creds.cookie,
                            creds.visitorData,
                            targetDataSyncId,
                            creds.authUser,
                            new SuspendBridge.Callback() {
                                @Override
                                public void onComplete(final Object value, final Throwable error) {
                                    if (error == null && Boolean.TRUE.equals(value)) {
                                        ensureDelegatedSessionLive(targetDelegatedPageId, targetDataSyncId);
                                    } else if (previousDelegation != null) {
                                        writeDelegatedSessionState(previousDelegation[0], previousDelegation[1]);
                                    }
                                    MAIN_HANDLER.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            handleSwitchCompletion(targetDataSyncId, value, error);
                                        }
                                    });
                                }
                            }
                    );
                }
            });
        }

        private void handleSwitchCompletion(String targetDataSyncId, Object value, Throwable error) {
            if (dismissed || activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            if (error == null && Boolean.TRUE.equals(value)) {
                ChannelDebugLog.log("Switcher", "validateAndSaveCredentials succeeded; pending="
                        + ChannelIsolationManager.hasPendingChannelSwitch());
                // Persist updated active selection in cache so next open highlights this channel immediately.
                updateCachedSelection(creds.ownerKey, displayedItems, targetDataSyncId);
                suppressReopenAccountMenu = true;
                safeDismissDialog();
                if (ChannelIsolationManager.hasPendingChannelSwitch()) {
                    ChannelSwitchCoordinator.onLoginFinalized(activity, true);
                } else {
                    ChannelSwitchCoordinator.scheduleLiveActivityReload(activity);
                }
                return;
            }

            Log.w(TAG, "Streamlined channel switch failed (value=" + value + ")", error);
            ChannelDebugLog.log("Switcher", "validateAndSaveCredentials failed (value=" + value + ")", error);
            if (error != null && isTransientNetworkError(error)) {
                setSwitchingState(false, null);
                Toast.makeText(activity, "Couldn't switch channel. Check your connection.", Toast.LENGTH_SHORT).show();
                return;
            }

            String reason = "validateAndSaveCredentials returned " + value
                    + (error != null ? (" (" + error.getClass().getSimpleName() + ": " + error.getMessage() + ")") : "");
            handleFallbackOrDebug(reason);
        }

        private void setSwitchingState(boolean inProgress, RowBinding activeRow) {
            switching = inProgress;
            dialog.setCancelable(!inProgress);
            dialog.setCanceledOnTouchOutside(!inProgress);
            for (RowBinding binding : rowBindings) {
                binding.card.setEnabled(!inProgress);
                if (!inProgress) {
                    binding.card.setAlpha(1f);
                    binding.radioView.setVisibility(View.VISIBLE);
                    binding.spinner.setVisibility(View.GONE);
                } else if (binding == activeRow) {
                    binding.card.setAlpha(1f);
                    binding.radioView.setVisibility(View.GONE);
                    binding.spinner.setVisibility(View.VISIBLE);
                } else {
                    binding.card.setAlpha(0.45f);
                    binding.radioView.setVisibility(View.VISIBLE);
                    binding.spinner.setVisibility(View.GONE);
                }
            }
        }

        void fetchLiveChannels(final List<ChannelItem> existingCache) {
            ChannelDebugLog.log("Switcher", "Starting AuthManager.fetchAccounts...");
            NETWORK_EXECUTOR.execute(new Runnable() {
                @Override
                public void run() {
                    invokeFetchAccounts(
                            creds.cookie,
                            creds.visitorData,
                            creds.dataSyncId,
                            creds.authUser,
                            new SuspendBridge.Callback() {
                                @Override
                                public void onComplete(final Object value, final Throwable error) {
                                    final List<ChannelItem> fetched = (error == null)
                                            ? parseAndResolveAccountsList(value, creds, existingCache)
                                            : null;
                                    if (error != null) {
                                        ChannelDebugLog.log("Switcher", "fetchAccounts failed", error);
                                    } else {
                                        ChannelDebugLog.log("Switcher", "fetchAccounts returned "
                                                + (fetched != null ? fetched.size() : -1) + " accounts (rawType="
                                                + (value != null ? value.getClass().getSimpleName() : "null") + ")");
                                    }
                                    if (fetched != null && fetched.size() >= 2) {
                                        saveCachedChannels(creds.ownerKey, fetched);
                                    }
                                    MAIN_HANDLER.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            handleLiveChannelsResult(fetched, error);
                                        }
                                    });
                                }
                            }
                    );
                }
            });
        }

        private void handleLiveChannelsResult(List<ChannelItem> fetched, Throwable error) {
            if (dismissed || switching || activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            if (fetched != null && fetched.size() >= 2) {
                renderChannels(fetched);
                return;
            }
            if (hasRenderedList) {
                ChannelDebugLog.log("Switcher", "Keeping cached channel list after live refresh returned "
                        + (fetched != null ? fetched.size() : "error"));
                return;
            }
            String reason;
            if (error != null) {
                reason = "fetchAccounts failed: " + error.getClass().getSimpleName()
                        + (error.getMessage() != null ? (": " + error.getMessage()) : "");
            } else {
                reason = "fetchAccounts returned " + (fetched != null ? fetched.size() : 0) + " accounts (need >= 2)";
            }
            handleFallbackOrDebug(reason);
        }

        private void handleFallbackOrDebug(final String reason) {
            suppressReopenAccountMenu = true;
            safeDismissDialog();
            if (ChannelDebugLog.isEnabled()) {
                ChannelDebugLog.log("Switcher", "Debug mode holding fallback: " + reason);
                ChannelDebugLog.showDebugDialog(
                        activity,
                        "Channel Switcher Debug (Fallback Triggered)",
                        reason,
                        new Runnable() {
                            @Override
                            public void run() {
                                fallbackToWebSwitcher(navigator, screen, reason);
                            }
                        }
                );
            } else {
                fallbackToWebSwitcher(navigator, screen, reason);
            }
        }

        private void safeDismissDialog() {
            try {
                if (dialog.isShowing()) {
                    dialog.dismiss();
                }
            } catch (Throwable ignored) {
            }
        }

        void onDialogDismissed() {
            if (dismissed) {
                return;
            }
            dismissed = true;
            WeakReference<Dialog> ref = activeDialogRef;
            if (ref != null && ref.get() == dialog) {
                activeDialogRef = null;
            }
            if (openedFromAccountMenu && !suppressReopenAccountMenu) {
                reopenAccountMenu();
            }
        }
    }

    // -------------------------------------------------------------------------
    // InnerTube AuthManager reflection calls
    // -------------------------------------------------------------------------

    /**
     * Instantiates {@code AuthManager} resiliently even when R8 removes {@code AuthManager.<init>()}
     * and inlines allocations to {@code Object.<init>()} in release builds.
     */
    private static Object createAuthManagerInstance(Class<?> authClass) throws Exception {
        try {
            Constructor<?> ctor = authClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object instance = ctor.newInstance();
            if (ChannelDebugLog.isEnabled()) {
                ChannelDebugLog.log("AuthManager", "Created via <init>()");
            }
            return instance;
        } catch (NoSuchMethodException ignored) {
        }

        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeField = null;
        try {
            theUnsafeField = unsafeClass.getDeclaredField("theUnsafe");
        } catch (NoSuchFieldException ignored) {
            for (Field f : unsafeClass.getDeclaredFields()) {
                if (f.getType() == unsafeClass) {
                    theUnsafeField = f;
                    break;
                }
            }
        }
        if (theUnsafeField == null) {
            throw new IllegalStateException("Unable to instantiate AuthManager: no <init>() and no Unsafe.theUnsafe");
        }
        theUnsafeField.setAccessible(true);
        Object unsafe = theUnsafeField.get(null);
        Method allocate = unsafeClass.getMethod("allocateInstance", Class.class);
        Object instance = allocate.invoke(unsafe, authClass);
        ChannelDebugLog.log("AuthManager", "Created via Unsafe.allocateInstance()");
        return instance;
    }

    private static void invokeFetchAccounts(
            String cookie,
            String visitorData,
            String dataSyncId,
            String authUser,
            SuspendBridge.Callback callback
    ) {
        try {
            Class<?> authClass = Class.forName("com.metrolist.shared.auth.AuthManager");
            Object authManager = createAuthManagerInstance(authClass);
            Method fetchMethod = findAuthSuspendMethod(authClass, "fetchAccounts");
            if (fetchMethod == null) {
                callback.onComplete(null, new NoSuchMethodException("AuthManager.fetchAccounts not found"));
                return;
            }
            SuspendBridge.invoke(
                    fetchMethod,
                    authManager,
                    new Object[]{cookie, visitorData, dataSyncId, authUser},
                    callback
            );
        } catch (Throwable t) {
            callback.onComplete(null, t);
        }
    }

    private static void invokeValidateAndSaveCredentials(
            String cookie,
            String visitorData,
            String dataSyncId,
            String authUser,
            SuspendBridge.Callback callback
    ) {
        try {
            Class<?> authClass = Class.forName("com.metrolist.shared.auth.AuthManager");
            Object authManager = createAuthManagerInstance(authClass);
            Method validateMethod = findAuthSuspendMethod(authClass, "validateAndSaveCredentials");
            if (validateMethod == null) {
                callback.onComplete(null, new NoSuchMethodException("AuthManager.validateAndSaveCredentials not found"));
                return;
            }
            SuspendBridge.invoke(
                    validateMethod,
                    authManager,
                    new Object[]{cookie, visitorData, dataSyncId, authUser},
                    callback
            );
        } catch (Throwable t) {
            callback.onComplete(null, t);
        }
    }

    private static Method findAuthSuspendMethod(Class<?> authClass, String methodName) {
        for (Method m : authClass.getDeclaredMethods()) {
            if (!methodName.equals(m.getName())) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 5
                    && params[0] == String.class
                    && params[1] == String.class
                    && params[2] == String.class
                    && params[3] == String.class) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    /**
     * Reads the current {@code (delegatedSessionId, delegatedSessionDataSyncId)} pair from
     * {@code Settings.shared}, returning {@code null} if the host app does not expose them.
     */
    private static String[] readDelegatedSessionState() {
        try {
            Object settingsShared = ChannelSwitchCoordinator.getSettingsSharedInstance();
            if (settingsShared == null) {
                return null;
            }
            String delegatedId = safeInvokeString(settingsShared, "getDelegatedSessionId");
            String delegatedFor = safeInvokeString(settingsShared, "getDelegatedSessionDataSyncId");
            if (delegatedId == null && delegatedFor == null) {
                return null;
            }
            return new String[]{
                    delegatedId != null ? delegatedId : "",
                    delegatedFor != null ? delegatedFor : ""
            };
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Persists {@code delegatedSessionId} and {@code delegatedSessionDataSyncId} into
     * {@code Settings.shared}'s underlying {@code AndroidFileSettings} and refreshes the cached
     * {@code Settings.Preference} delegates (since R8 inlines the Kotlin property setters).
     */
    private static boolean writeDelegatedSessionState(String delegatedId, String delegatedDataSyncId) {
        try {
            Object settingsShared = ChannelSwitchCoordinator.getSettingsSharedInstance();
            if (settingsShared == null) {
                return false;
            }
            Field settingsField = settingsShared.getClass().getDeclaredField("settings");
            settingsField.setAccessible(true);
            Object fileSettings = settingsField.get(settingsShared);
            if (fileSettings == null) {
                return false;
            }
            Method putString = fileSettings.getClass().getMethod("putString", String.class, String.class);
            String safeDelegatedId = (delegatedId != null) ? delegatedId : "";
            String safeDataSyncId = (delegatedDataSyncId != null) ? delegatedDataSyncId : "";
            // Invalidate old association first (mirrors AuthManager.kt commitBatch), then store both keys.
            putString.invoke(fileSettings, "delegatedSessionDataSyncId", "");
            putString.invoke(fileSettings, "delegatedSessionId", safeDelegatedId);
            putString.invoke(fileSettings, "delegatedSessionDataSyncId", safeDataSyncId);

            // Refresh the cached Settings.Preference delegates for these two keys.
            Field refreshersField = settingsShared.getClass().getDeclaredField("preferenceRefreshers");
            refreshersField.setAccessible(true);
            Object refreshersObj = refreshersField.get(settingsShared);
            if (refreshersObj instanceof Map) {
                Map<?, ?> refreshers = (Map<?, ?>) refreshersObj;
                invokePreferenceRefresher(refreshers.get("delegatedSessionId"));
                invokePreferenceRefresher(refreshers.get("delegatedSessionDataSyncId"));
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Unable to write delegated session settings", t);
            ChannelDebugLog.log("Delegation", "Failed writing delegated session settings", t);
            return false;
        }
    }

    private static void invokePreferenceRefresher(Object refresher) {
        if (refresher == null) {
            return;
        }
        try {
            Method invoke = refresher.getClass().getMethod("invoke");
            invoke.setAccessible(true);
            invoke.invoke(refresher);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Verifies that {@code Settings.shared}'s delegated session matches the switched channel right
     * after {@code validateAndSaveCredentials} succeeds; if anything drifted, re-applies both keys
     * and calls {@code AuthManager.restorePersistedSession()} synchronously.
     */
    private static void ensureDelegatedSessionLive(String expectedDelegatedId, String expectedDataSyncId) {
        try {
            String safeExpectedId = (expectedDelegatedId != null) ? expectedDelegatedId : "";
            String safeExpectedDataSync = (expectedDataSyncId != null) ? expectedDataSyncId : "";
            String[] current = readDelegatedSessionState();
            boolean needsSync = (current == null)
                    || !safeExpectedId.equals(current[0])
                    || !safeExpectedDataSync.equals(current[1]);
            if (needsSync && writeDelegatedSessionState(safeExpectedId, safeExpectedDataSync)) {
                invokeRestorePersistedSession();
            }
            ChannelDebugLog.log("Delegation", "Synced brand=" + !safeExpectedId.isEmpty()
                    + " reapplied=" + needsSync
                    + " target=" + ChannelDebugLog.maskChannel(safeExpectedDataSync));
        } catch (Throwable t) {
            Log.w(TAG, "Failed verifying live delegated session", t);
            ChannelDebugLog.log("Delegation", "Failed verifying live delegated session", t);
        }
    }

    private static void invokeRestorePersistedSession() {
        try {
            Class<?> authClass = Class.forName("com.metrolist.shared.auth.AuthManager");
            Method restoreMethod = authClass.getDeclaredMethod("restorePersistedSession");
            restoreMethod.setAccessible(true);
            Object receiver = Modifier.isStatic(restoreMethod.getModifiers())
                    ? null
                    : createAuthManagerInstance(authClass);
            restoreMethod.invoke(receiver);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to invoke AuthManager.restorePersistedSession()", t);
            ChannelDebugLog.log("Delegation", "Unable to invoke restorePersistedSession", t);
        }
    }

    /**
     * Mirrors Meld's {@code AccountSelection.kt:delegatedSessionIdFor}: extracts {@code <pageId>}
     * from {@code "<pageId>||<userId>"} (empty for personal {@code "<userId>||"} or {@code "||<userId>"}),
     * falling back to {@code pageId} when {@code rawDataSyncId} contains no {@code "||"}.
     */
    private static String computeDelegatedPageId(String rawDataSyncId, String pageId) {
        String token = (rawDataSyncId != null) ? rawDataSyncId.trim() : "";
        int sep = token.indexOf("||");
        if (sep >= 0) {
            String before = token.substring(0, sep).trim();
            String after = token.substring(sep + 2).trim();
            return (!before.isEmpty() && !after.isEmpty()) ? before : "";
        }
        return (pageId != null) ? pageId.trim() : "";
    }

    // -------------------------------------------------------------------------
    // Credentials, paired Spotify metadata, and channel identity resolution
    // -------------------------------------------------------------------------

    private static SessionCredentials readCurrentCredentials() {
        Object settingsShared = ChannelSwitchCoordinator.getSettingsSharedInstance();
        if (settingsShared == null) {
            return null;
        }
        String cookie = safeInvokeString(settingsShared, "getInnerTubeCookie");
        String visitorData = safeInvokeString(settingsShared, "getVisitorData");
        String dataSyncId = safeInvokeString(settingsShared, "getDataSyncId");
        String authUser = safeInvokeString(settingsShared, "getInnerTubeAuthUser");
        if (cookie == null) {
            cookie = "";
        }
        if (visitorData == null) {
            visitorData = "";
        }
        if (dataSyncId == null) {
            dataSyncId = "";
        }
        if (authUser == null) {
            authUser = "";
        }
        return new SessionCredentials(cookie, visitorData, dataSyncId, authUser);
    }

    private static boolean hasMeldSpotify() {
        Boolean cached = cachedHasMeldSpotify;
        if (cached != null) {
            return cached;
        }
        boolean present;
        try {
            Class.forName("com.meld.spotify.SpotifySessionOwner");
            present = true;
        } catch (Throwable ignored) {
            present = false;
        }
        cachedHasMeldSpotify = present;
        return present;
    }

    /**
     * Reads a channel's paired Spotify account status directly from {@code AndroidSecureSettings}
     * (bypassing {@code AndroidFileSettings} active-channel key scoping) so every channel row shows
     * its own paired Spotify account.
     */
    private static SpotifyPairStatus readPairedSpotifyStatus(String channelKey) {
        if (!hasMeldSpotify()) {
            return null;
        }
        try {
            Object settingsShared = ChannelSwitchCoordinator.getSettingsSharedInstance();
            if (settingsShared == null) {
                return SpotifyPairStatus.disconnected();
            }
            Field settingsField = settingsShared.getClass().getDeclaredField("settings");
            settingsField.setAccessible(true);
            Object fileSettings = settingsField.get(settingsShared);
            if (fileSettings == null) {
                return SpotifyPairStatus.disconnected();
            }
            Field delegateField = fileSettings.getClass().getDeclaredField("delegate");
            delegateField.setAccessible(true);
            Object secureSettings = delegateField.get(fileSettings);
            if (secureSettings == null) {
                return SpotifyPairStatus.disconnected();
            }
            Method getStringOrNull = secureSettings.getClass().getMethod("getStringOrNull", String.class);

            String accountKey = ChannelIsolationManager.getScopedKeyForChannel("meldSpotifyAccount", channelKey);
            String sessionKey = ChannelIsolationManager.getScopedKeyForChannel("spotifySession", channelKey);
            String legacySpDcKey = ChannelIsolationManager.getScopedKeyForChannel("spotifySpDc", channelKey);

            String accountJson = (String) getStringOrNull.invoke(secureSettings, accountKey);
            String sessionRaw = (String) getStringOrNull.invoke(secureSettings, sessionKey);
            String legacySpDc = (String) getStringOrNull.invoke(secureSettings, legacySpDcKey);

            String displayName = null;
            boolean expired = false;
            if (!isBlank(accountJson)) {
                try {
                    JSONObject obj = new JSONObject(accountJson);
                    String parsedName = obj.optString("name", "");
                    if (!isBlank(parsedName)) {
                        displayName = parsedName.trim();
                    }
                    expired = obj.optBoolean("expired", false);
                } catch (Throwable ignored) {
                }
            }

            boolean hasSession = hasValidSpotifySession(sessionRaw) || !isBlank(legacySpDc);
            if (ChannelDebugLog.isEnabled()) {
                ChannelDebugLog.log("SpotifyPair", "ch=" + ChannelDebugLog.maskChannel(channelKey)
                        + " acctKey=" + accountKey
                        + " hasSession=" + hasSession
                        + " expired=" + expired
                        + " name=" + (displayName != null ? displayName : "null"));
            }

            if (hasSession) {
                return SpotifyPairStatus.connected(displayName);
            }
            if (expired) {
                return SpotifyPairStatus.expired(displayName);
            }
            return SpotifyPairStatus.disconnected();
        } catch (Throwable t) {
            Log.w(TAG, "Unable to read paired Spotify status for channel", t);
            ChannelDebugLog.log("SpotifyPair", "Failed reading Spotify pairing for "
                    + ChannelDebugLog.maskChannel(channelKey), t);
            return SpotifyPairStatus.disconnected();
        }
    }

    /**
     * Mirrors Meld's {@code SpotifySessionOwner.spDc(session)}: returns {@code true} when
     * {@code spotifySession} contains a non-blank {@code cookies.sp_dc} value.
     */
    private static boolean hasValidSpotifySession(String sessionRaw) {
        if (isBlank(sessionRaw)) {
            return false;
        }
        String trimmed = sessionRaw.trim();
        if (trimmed.startsWith("{")) {
            try {
                JSONObject obj = new JSONObject(trimmed);
                JSONObject cookies = obj.optJSONObject("cookies");
                if (cookies != null) {
                    return !isBlank(cookies.optString("sp_dc", ""));
                }
                return !isBlank(obj.optString("sp_dc", ""));
            } catch (Throwable ignored) {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses {@code List<AccountsListResponse.Account>} and deterministically resolves every
     * channel's canonical {@code dataSyncId} without clobbering the personal channel with a
     * currently active brand channel's {@code dataSyncId}.
     *
     * <p>Note: YouTube's {@code accounts_list} (WEB) always marks the personal Google account as
     * {@code isSelected=true} and often omits its {@code dataSyncId}, while sibling brand channels
     * carry {@code "<pageId>||<personalUserId>"}. Extracting {@code <personalUserId>} from sibling
     * rows (and falling back to persisted primary/cached IDs or an unclaimed current ID) guarantees
     * distinct, stable IDs regardless of which channel is currently active.</p>
     */
    private static List<ChannelItem> parseAndResolveAccountsList(
            Object listObj,
            SessionCredentials creds,
            List<ChannelItem> existingCache
    ) {
        if (!(listObj instanceof List)) {
            return null;
        }
        List<?> rawList = (List<?>) listObj;
        int count = rawList.size();
        List<ChannelItem> rawItems = new ArrayList<>(count);
        String[] resolvedIds = new String[count];
        Set<String> claimedIds = new HashSet<>();
        String inferredPersonalUserId = null;

        // Pass 1: Read raw account fields, claim every row's explicit dataSyncId/pageId, and
        // extract the personal account userId from any sibling "<pageId>||<userId>" token.
        for (int i = 0; i < count; i++) {
            Object account = rawList.get(i);
            if (account == null) {
                continue;
            }
            String name = readStringField(account, "name");
            String channelHandle = readStringField(account, "channelHandle");
            String byline = readStringField(account, "byline");
            String thumbnailUrl = readStringField(account, "thumbnailUrl");
            String rawDataSyncId = readStringField(account, "dataSyncId");
            String pageId = readStringField(account, "pageId");
            String signinUrl = readStringField(account, "signinUrl");
            boolean isSelected = readBooleanField(account, "isSelected");

            if (rawDataSyncId != null) {
                int sep = rawDataSyncId.indexOf("||");
                if (sep >= 0 && inferredPersonalUserId == null) {
                    String after = trimToNull(rawDataSyncId.substring(sep + 2));
                    if (after != null) {
                        inferredPersonalUserId = after;
                    }
                }
            }

            String explicitId = ChannelIsolationManager.sanitizeDataSyncId(rawDataSyncId);
            if (explicitId == null) {
                explicitId = trimToNull(pageId);
            }
            String delegatedPageId = computeDelegatedPageId(rawDataSyncId, pageId);
            int idx = rawItems.size();
            rawItems.add(new ChannelItem(
                    name,
                    channelHandle,
                    byline,
                    thumbnailUrl,
                    explicitId,
                    pageId,
                    delegatedPageId,
                    signinUrl,
                    isSelected
            ));
            if (explicitId != null) {
                resolvedIds[idx] = explicitId;
                claimedIds.add(explicitId);
            }
        }

        // Pass 2: Resolve any account (typically the personal channel) whose dataSyncId & pageId
        // were omitted by YouTube's accounts_list endpoint.
        String primaryDataSyncId = extractDataSyncIdForAuthUser(
                ChannelIsolationManager.getPrimaryChannelId(),
                creds.authUser
        );
        String currentDataSyncId = ChannelIsolationManager.sanitizeDataSyncId(creds.dataSyncId);

        List<ChannelItem> resolvedItems = new ArrayList<>(rawItems.size());
        for (int i = 0; i < rawItems.size(); i++) {
            ChannelItem raw = rawItems.get(i);
            String resolved = resolvedIds[i];
            String source = (resolved != null) ? "explicit" : "unresolved";

            if (resolved == null && inferredPersonalUserId != null && !claimedIds.contains(inferredPersonalUserId)) {
                resolved = inferredPersonalUserId;
                source = "sibling-userId";
            }
            if (resolved == null && primaryDataSyncId != null && !claimedIds.contains(primaryDataSyncId)) {
                resolved = primaryDataSyncId;
                source = "primary";
            }
            if (resolved == null && existingCache != null) {
                String cachedId = findUnclaimedCachedId(existingCache, raw, claimedIds);
                if (cachedId != null) {
                    resolved = cachedId;
                    source = "cache";
                }
            }
            if (resolved == null && currentDataSyncId != null && !claimedIds.contains(currentDataSyncId)) {
                resolved = currentDataSyncId;
                source = "current-unclaimed";
            }

            if (resolved != null) {
                claimedIds.add(resolved);
            }

            boolean isCurrentActive = currentDataSyncId != null && currentDataSyncId.equals(resolved);
            if (ChannelDebugLog.isEnabled()) {
                ChannelDebugLog.log("Accounts", "[" + i + "] \"" + raw.displayName()
                        + "\" resolved=" + ChannelDebugLog.maskChannel(ChannelIsolationManager.normalizeChannelId(resolved, creds.authUser))
                        + " src=" + source
                        + " brand=" + !isBlank(raw.delegatedPageId)
                        + " apiSel=" + raw.isSelected
                        + " active=" + isCurrentActive);
            }

            resolvedItems.add(new ChannelItem(
                    raw.name,
                    raw.channelHandle,
                    raw.byline,
                    raw.thumbnailUrl,
                    resolved,
                    raw.pageId,
                    raw.delegatedPageId,
                    raw.signinUrl,
                    isCurrentActive
            ));
        }

        return resolvedItems;
    }

    private static String extractDataSyncIdForAuthUser(String canonicalChannelKey, String expectedAuthUser) {
        if (isBlank(canonicalChannelKey)) {
            return null;
        }
        int sep = canonicalChannelKey.lastIndexOf('|');
        if (sep <= 0) {
            return ChannelIsolationManager.sanitizeDataSyncId(canonicalChannelKey);
        }
        String keyUser = canonicalChannelKey.substring(sep + 1).trim();
        String expectedUser = isBlank(expectedAuthUser) ? "0" : expectedAuthUser.trim();
        if (!expectedUser.equals(keyUser)) {
            return null;
        }
        return ChannelIsolationManager.sanitizeDataSyncId(canonicalChannelKey.substring(0, sep));
    }

    private static String findUnclaimedCachedId(
            List<ChannelItem> cache,
            ChannelItem target,
            Set<String> claimedIds
    ) {
        String targetHandle = trimToNull(target.channelHandle);
        String targetName = trimToNull(target.name);
        for (ChannelItem item : cache) {
            String candidateId = item.selectionDataSyncId();
            if (candidateId == null || claimedIds.contains(candidateId)) {
                continue;
            }
            if (targetHandle != null && targetHandle.equalsIgnoreCase(trimToNull(item.channelHandle))) {
                return candidateId;
            }
            if (targetName != null && targetName.equalsIgnoreCase(trimToNull(item.name))) {
                return candidateId;
            }
        }
        return null;
    }

    private static List<ChannelItem> loadCachedChannels(String expectedOwnerKey) {
        String raw = ChannelIsolationManager.loadCachedChannelsJson();
        if (isBlank(raw)) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(raw);
            if (root.optInt("version", 1) < CACHE_SCHEMA_VERSION) {
                return null;
            }
            String owner = root.optString("ownerKey", "");
            if (!expectedOwnerKey.equals(owner)) {
                return null;
            }
            JSONArray arr = root.optJSONArray("accounts");
            if (arr == null || arr.length() < 2) {
                return null;
            }
            List<ChannelItem> items = new ArrayList<>(arr.length());
            Set<String> seenIds = new HashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                ChannelItem item = new ChannelItem(
                        optNullableString(o, "name"),
                        optNullableString(o, "channelHandle"),
                        optNullableString(o, "byline"),
                        optNullableString(o, "thumbnailUrl"),
                        optNullableString(o, "dataSyncId"),
                        optNullableString(o, "pageId"),
                        o.optString("delegatedPageId", ""),
                        optNullableString(o, "signinUrl"),
                        o.optBoolean("isSelected", false)
                );
                String id = item.selectionDataSyncId();
                if (id != null && !seenIds.add(id)) {
                    // Corrupted cache with duplicate channel IDs -> invalidate and fetch fresh.
                    return null;
                }
                items.add(item);
            }
            return items.size() >= 2 ? items : null;
        } catch (Throwable t) {
            Log.w(TAG, "Failed parsing cached channels JSON", t);
            return null;
        }
    }

    private static void saveCachedChannels(String ownerKey, List<ChannelItem> items) {
        if (items == null || items.size() < 2) {
            return;
        }
        try {
            JSONObject root = new JSONObject();
            root.put("version", CACHE_SCHEMA_VERSION);
            root.put("ownerKey", ownerKey);
            JSONArray arr = new JSONArray();
            for (ChannelItem item : items) {
                JSONObject o = new JSONObject();
                putIfNotNull(o, "name", item.name);
                putIfNotNull(o, "channelHandle", item.channelHandle);
                putIfNotNull(o, "byline", item.byline);
                putIfNotNull(o, "thumbnailUrl", item.thumbnailUrl);
                putIfNotNull(o, "dataSyncId", item.dataSyncId);
                putIfNotNull(o, "pageId", item.pageId);
                o.put("delegatedPageId", item.delegatedPageId != null ? item.delegatedPageId : "");
                putIfNotNull(o, "signinUrl", item.signinUrl);
                o.put("isSelected", item.isSelected);
                arr.put(o);
            }
            root.put("accounts", arr);
            ChannelIsolationManager.saveCachedChannelsJson(root.toString());
        } catch (Throwable t) {
            Log.w(TAG, "Failed saving cached channels JSON", t);
        }
    }

    private static void updateCachedSelection(
            String ownerKey,
            List<ChannelItem> items,
            String newTargetDataSyncId
    ) {
        if (items == null || items.size() < 2) {
            return;
        }
        String sanitizedTarget = ChannelIsolationManager.sanitizeDataSyncId(newTargetDataSyncId);
        List<ChannelItem> updated = new ArrayList<>(items.size());
        for (ChannelItem item : items) {
            String selId = item.selectionDataSyncId();
            boolean nowSelected = sanitizedTarget != null && sanitizedTarget.equals(selId);
            updated.add(new ChannelItem(
                    item.name,
                    item.channelHandle,
                    item.byline,
                    item.thumbnailUrl,
                    item.dataSyncId,
                    item.pageId,
                    item.delegatedPageId,
                    item.signinUrl,
                    nowSelected
            ));
        }
        saveCachedChannels(ownerKey, updated);
    }

    // -------------------------------------------------------------------------
    // Avatar loading & UI helpers
    // -------------------------------------------------------------------------

    private static void bindAvatar(final ImageView imageView, String displayName, final String url, final int sizePx) {
        imageView.setTag(url);
        if (!isBlank(url)) {
            Bitmap cached = AVATAR_CACHE.get(url);
            if (cached != null) {
                imageView.setImageBitmap(cached);
                return;
            }
        }
        imageView.setImageBitmap(createMonogramBitmap(displayName, sizePx));
        if (isBlank(url)) {
            return;
        }
        NETWORK_EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                final Bitmap downloaded = fetchBitmap(url, sizePx * 2);
                if (downloaded == null) {
                    return;
                }
                AVATAR_CACHE.put(url, downloaded);
                MAIN_HANDLER.post(new Runnable() {
                    @Override
                    public void run() {
                        if (url.equals(imageView.getTag())) {
                            imageView.setImageBitmap(downloaded);
                        }
                    }
                });
            }
        });
    }

    private static Bitmap fetchBitmap(String urlString, int targetSize) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            URL url = new URL(urlString);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                return null;
            }
            in = conn.getInputStream();
            Bitmap decoded = BitmapFactory.decodeStream(in);
            if (decoded == null) {
                return null;
            }
            if (decoded.getWidth() > targetSize * 2 || decoded.getHeight() > targetSize * 2) {
                Bitmap scaled = Bitmap.createScaledBitmap(decoded, targetSize, targetSize, true);
                if (scaled != decoded) {
                    decoded.recycle();
                }
                return scaled;
            }
            return decoded;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static Bitmap createMonogramBitmap(String name, int sizePx) {
        int dim = Math.max(sizePx, 48);
        Bitmap bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);

        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setColor(0xFF3A4978);
        canvas.drawCircle(dim / 2f, dim / 2f, dim / 2f, bgPaint);

        String letter = "?";
        if (!isBlank(name)) {
            letter = name.trim().substring(0, 1).toUpperCase();
        }
        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setColor(COLOR_TITLE);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(dim * 0.46f);
        textPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float y = (dim / 2f) - ((fm.ascent + fm.descent) / 2f);
        canvas.drawText(letter, dim / 2f, y, textPaint);
        return bmp;
    }

    private static Drawable createCardBackground(Context context, boolean isActive) {
        GradientDrawable content = new GradientDrawable();
        content.setCornerRadius(dp(context, 12));
        content.setColor(isActive ? COLOR_CARD_ACTIVE_BG : COLOR_CARD_BG);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(context, 12));
        mask.setColor(Color.WHITE);
        return new RippleDrawable(ColorStateList.valueOf(COLOR_RIPPLE), content, mask);
    }

    private static boolean isTransientNetworkError(Throwable error) {
        Throwable cur = error;
        int depth = 0;
        while (cur != null && depth < 8) {
            if (cur instanceof IOException) {
                return true;
            }
            String name = cur.getClass().getName();
            if (name.contains("Timeout") || name.contains("UnresolvedAddress") || name.contains("ConnectException")
                    || name.contains("UnknownHost") || name.contains("Socket")) {
                return true;
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    private static String safeInvokeString(Object target, String methodName) {
        try {
            Method m = target.getClass().getMethod(methodName);
            Object v = m.invoke(target);
            return (v instanceof String) ? (String) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readStringField(Object obj, String fieldName) {
        try {
            Field f = obj.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            Object val = f.get(obj);
            return (val instanceof String) ? (String) val : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean readBooleanField(Object obj, String fieldName) {
        try {
            Field f = obj.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.getBoolean(obj);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String optNullableString(JSONObject obj, String key) {
        if (!obj.has(key) || obj.isNull(key)) {
            return null;
        }
        String val = obj.optString(key, null);
        return isBlank(val) ? null : val;
    }

    private static void putIfNotNull(JSONObject obj, String key, String value) throws Exception {
        if (value != null) {
            obj.put(key, value);
        }
    }

    private static String extractSapisidOrCookieHash(String cookie, String authUser) {
        String token = cookie;
        if (cookie != null) {
            String[] parts = cookie.split(";");
            for (String part : parts) {
                String trimmed = part.trim();
                if (trimmed.startsWith("SAPISID=")
                        || trimmed.startsWith("__Secure-3PAPISID=")
                        || trimmed.startsWith("__Secure-1PAPISID=")) {
                    token = trimmed;
                    break;
                }
            }
        }
        String safeToken = (token != null) ? token : "";
        String safeUser = (authUser != null) ? authUser : "0";
        return ChannelIsolationManager.hashChannelKey(safeToken + "|" + safeUser);
    }

    private static int dp(Context context, int dp) {
        return Math.round(dp * context.getResources().getDisplayMetrics().density);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    // -------------------------------------------------------------------------
    // Internal data models & lightweight custom views
    // -------------------------------------------------------------------------

    private static final class SessionCredentials {
        final String cookie;
        final String visitorData;
        final String dataSyncId;
        final String authUser;
        final String ownerKey;

        SessionCredentials(String cookie, String visitorData, String dataSyncId, String authUser) {
            this.cookie = cookie;
            this.visitorData = visitorData;
            this.dataSyncId = dataSyncId;
            this.authUser = authUser;
            this.ownerKey = extractSapisidOrCookieHash(cookie, authUser);
        }

        boolean hasSapisid() {
            return cookie != null && cookie.contains("SAPISID=");
        }

        boolean has3Papisid() {
            return cookie != null && cookie.contains("__Secure-3PAPISID=");
        }

        boolean has1Papisid() {
            return cookie != null && cookie.contains("__Secure-1PAPISID=");
        }

        boolean isSignedIn() {
            return !isBlank(cookie) && (hasSapisid() || has3Papisid() || has1Papisid());
        }
    }

    private static final class ChannelItem {
        final String name;
        final String channelHandle;
        final String byline;
        final String thumbnailUrl;
        final String dataSyncId;
        final String pageId;
        final String delegatedPageId;
        final String signinUrl;
        final boolean isSelected;

        ChannelItem(
                String name,
                String channelHandle,
                String byline,
                String thumbnailUrl,
                String dataSyncId,
                String pageId,
                String delegatedPageId,
                String signinUrl,
                boolean isSelected
        ) {
            this.name = name;
            this.channelHandle = channelHandle;
            this.byline = byline;
            this.thumbnailUrl = thumbnailUrl;
            this.dataSyncId = dataSyncId;
            this.pageId = pageId;
            this.delegatedPageId = (delegatedPageId != null) ? delegatedPageId : "";
            this.signinUrl = signinUrl;
            this.isSelected = isSelected;
        }

        String displayName() {
            String n = trimToNull(name);
            if (n != null) {
                return n;
            }
            String h = trimToNull(channelHandle);
            return (h != null) ? h : "YouTube Channel";
        }

        /**
         * Returns this channel's own resolved canonical {@code dataSyncId} (never substituting an
         * unrelated active channel's ID).
         */
        String selectionDataSyncId() {
            String sanitizedItem = ChannelIsolationManager.sanitizeDataSyncId(dataSyncId);
            if (sanitizedItem != null) {
                return sanitizedItem;
            }
            return trimToNull(pageId);
        }
    }

    private static final class SpotifyPairStatus {
        static final int STATE_DISCONNECTED = 0;
        static final int STATE_CONNECTED = 1;
        static final int STATE_EXPIRED = 2;

        final int state;
        final String label;

        private SpotifyPairStatus(int state, String label) {
            this.state = state;
            this.label = label;
        }

        static SpotifyPairStatus connected(String name) {
            String text = !isBlank(name) ? ("Spotify: " + name) : "Spotify: Connected";
            return new SpotifyPairStatus(STATE_CONNECTED, text);
        }

        static SpotifyPairStatus expired(String name) {
            String text = !isBlank(name)
                    ? ("Spotify: " + name + " (expired)")
                    : "Spotify: Session expired";
            return new SpotifyPairStatus(STATE_EXPIRED, text);
        }

        static SpotifyPairStatus disconnected() {
            return new SpotifyPairStatus(STATE_DISCONNECTED, "Spotify: Not connected");
        }

        int colorFor(boolean activeCard) {
            if (state == STATE_CONNECTED) {
                return activeCard ? COLOR_SPOTIFY_CONNECTED_ACTIVE : COLOR_SPOTIFY_CONNECTED;
            }
            if (state == STATE_EXPIRED) {
                return COLOR_SPOTIFY_EXPIRED;
            }
            return activeCard ? COLOR_SPOTIFY_DISCONNECTED_ACTIVE : COLOR_SPOTIFY_DISCONNECTED;
        }
    }

    private static final class RowBinding {
        final View card;
        final View radioView;
        final ProgressBar spinner;

        RowBinding(View card, View radioView, ProgressBar spinner) {
            this.card = card;
            this.radioView = radioView;
            this.spinner = spinner;
        }
    }

    private static final class MaxHeightScrollView extends ScrollView {
        private final int maxHeightPx;

        MaxHeightScrollView(Context context, int maxHeightPx) {
            super(context);
            this.maxHeightPx = maxHeightPx;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int boundedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, boundedSpec);
        }
    }

    private static final class RadioIndicatorView extends View {
        private final boolean selected;
        private final Paint ringPaint;
        private final Paint dotPaint;

        RadioIndicatorView(Context context, boolean selected) {
            super(context);
            this.selected = selected;
            float strokePx = context.getResources().getDisplayMetrics().density * 2f;

            ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(strokePx);
            ringPaint.setColor(selected ? COLOR_RADIO_ACTIVE : COLOR_RADIO_UNSELECTED);

            dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            dotPaint.setStyle(Paint.Style.FILL);
            dotPaint.setColor(COLOR_RADIO_ACTIVE);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float radius = (Math.min(getWidth(), getHeight()) / 2f) - ringPaint.getStrokeWidth();
            canvas.drawCircle(cx, cy, radius, ringPaint);
            if (selected) {
                canvas.drawCircle(cx, cy, radius * 0.52f, dotPaint);
            }
        }
    }
}
