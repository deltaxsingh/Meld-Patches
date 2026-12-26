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
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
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

    // Dark Material 3 surface palette matching Meld / Metrolist dialogs.
    private static final int COLOR_DIALOG_BG = 0xFF1C2028;
    private static final int COLOR_DIALOG_STROKE = 0xFF2B313D;
    private static final int COLOR_CARD_BG = 0xFF252A34;
    private static final int COLOR_CARD_ACTIVE_BG = 0xFF24436D;
    private static final int COLOR_CARD_ACTIVE_STROKE = 0xFF4F83CC;
    private static final int COLOR_RIPPLE = 0x33A8C7FA;
    private static final int COLOR_TITLE = 0xFFEEF1F6;
    private static final int COLOR_SUBTITLE = 0xFF9AA3B2;
    private static final int COLOR_ACTIVE_SUBTITLE = 0xFFC8D6EA;
    private static final int COLOR_ACCENT = 0xFFA8C7FA;
    private static final int COLOR_RADIO_UNSELECTED = 0xFF7D8798;
    private static final int COLOR_SPOTIFY_CONNECTED = 0xFF1ED760;
    private static final int COLOR_SPOTIFY_CONNECTED_ACTIVE = 0xFF69F0AE;
    private static final int COLOR_SPOTIFY_EXPIRED = 0xFFF2B8B5;
    private static final int COLOR_SPOTIFY_DISCONNECTED = 0xFF8E97A6;
    private static final int COLOR_SPOTIFY_DISCONNECTED_ACTIVE = 0xFFB0C4DE;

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
                accountMenuStateRef = new WeakReference<>(state);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to inspect AccountMenu onClose state", t);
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
            return proxy;
        } catch (Throwable t) {
            Log.w(TAG, "Could not wrap AccountMenu switch callback", t);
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
            bypassToWebSwitcher = false;
            return false;
        }
        final boolean openedFromAccountMenu = openedFromAccountMenuPending;
        try {
            final Activity activity = ChannelIsolationManager.getCurrentActivity();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                return false;
            }
            final SessionCredentials creds = readCurrentCredentials();
            if (creds == null || !creds.isSignedIn()) {
                return false;
            }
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
            int maxDialogWidth = dp(activity, 420);
            int targetWidth = Math.min(dm.widthPixels - dp(activity, 40), maxDialogWidth);
            lp.width = Math.max(targetWidth, dp(activity, 280));
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.dimAmount = 0.62f;
            window.setAttributes(lp);
        }

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                session.onDialogDismissed();
            }
        });

        activeDialogRef = new WeakReference<>(dialog);

        // Immediately display cached channels if available for the same Google account.
        List<ChannelItem> cached = loadCachedChannels(creds.ownerKey);
        if (cached != null && !cached.isEmpty()) {
            session.renderChannels(cached);
        } else {
            session.renderLoading();
        }

        try {
            dialog.show();
        } catch (Throwable t) {
            Log.w(TAG, "Failed showing streamlined switcher dialog; falling back to WebView", t);
            activeDialogRef = null;
            fallbackToWebSwitcher(navigator, screen);
            return;
        }

        // Always refresh the channel list silently from InnerTube in the background.
        session.fetchLiveChannels();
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

    private static void fallbackToWebSwitcher(final Object navigator, final Object screen) {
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
            return;
        }
        final Object state = ref.get();
        if (state == null) {
            return;
        }
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Method setValue = state.getClass().getMethod("setValue", Object.class);
                    setValue.invoke(state, Boolean.TRUE);
                } catch (Throwable t) {
                    Log.w(TAG, "Could not reopen AccountMenu", t);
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
            root.setPadding(dp(activity, 22), dp(activity, 22), dp(activity, 22), dp(activity, 20));

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(COLOR_DIALOG_BG);
            bg.setCornerRadius(dp(activity, 28));
            bg.setStroke(dp(activity, 1), COLOR_DIALOG_STROKE);
            root.setBackground(bg);

            TextView title = new TextView(activity);
            title.setText("Choose a YouTube channel");
            title.setTextColor(COLOR_TITLE);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            root.addView(title);

            TextView subtitle = new TextView(activity);
            subtitle.setText(showSpotifyPairing
                    ? "Tap a channel to switch your library, queue, and paired Spotify account."
                    : "Tap a channel to switch your library and playback queue.");
            subtitle.setTextColor(COLOR_SUBTITLE);
            subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            subLp.topMargin = dp(activity, 6);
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
            box.setPadding(0, dp(activity, 28), 0, dp(activity, 28));

            ProgressBar spinner = new ProgressBar(activity);
            spinner.setIndeterminateTintList(ColorStateList.valueOf(COLOR_ACCENT));
            int size = dp(activity, 34);
            box.addView(spinner, new LinearLayout.LayoutParams(size, size));

            TextView label = new TextView(activity);
            label.setText("Loading channels\u2026");
            label.setTextColor(COLOR_SUBTITLE);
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

            int maxListHeight = (int) (activity.getResources().getDisplayMetrics().heightPixels * 0.56f);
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
                    rowLp.topMargin = dp(activity, 10);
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
                    String selId = items.get(i).resolveSelectionDataSyncId(creds.dataSyncId);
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
            card.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12));
            card.setClickable(true);
            card.setFocusable(true);
            card.setBackground(createCardBackground(activity, isActive));

            // Circular channel avatar
            final ImageView avatarView = new ImageView(activity);
            avatarView.setScaleType(ImageView.ScaleType.CENTER_CROP);
            avatarView.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setOval(0, 0, view.getWidth(), view.getHeight());
                }
            });
            avatarView.setClipToOutline(true);
            int avatarSize = dp(activity, 42);
            LinearLayout.LayoutParams avatarLp = new LinearLayout.LayoutParams(avatarSize, avatarSize);
            card.addView(avatarView, avatarLp);
            bindAvatar(avatarView, item.displayName(), item.thumbnailUrl, avatarSize);

            // Text column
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
            nameView.setTextColor(COLOR_TITLE);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            nameView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(nameView);

            String metaText = formatChannelMeta(item);
            if (metaText != null) {
                TextView metaView = new TextView(activity);
                metaView.setText(metaText);
                metaView.setTextColor(isActive ? COLOR_ACTIVE_SUBTITLE : COLOR_SUBTITLE);
                metaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                metaView.setSingleLine(true);
                metaView.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                metaLp.topMargin = dp(activity, 1);
                textCol.addView(metaView, metaLp);
            }

            if (showSpotifyPairing) {
                String selId = item.resolveSelectionDataSyncId(creds.dataSyncId);
                String channelKey = ChannelIsolationManager.normalizeChannelId(selId, creds.authUser);
                SpotifyPairStatus spotify = readPairedSpotifyStatus(channelKey);
                if (spotify != null) {
                    TextView spotifyView = new TextView(activity);
                    spotifyView.setText(spotify.label);
                    spotifyView.setTextColor(spotify.colorFor(isActive));
                    spotifyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                    spotifyView.setSingleLine(true);
                    spotifyView.setEllipsize(TextUtils.TruncateAt.END);
                    LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    spLp.topMargin = dp(activity, 3);
                    textCol.addView(spotifyView, spLp);
                }
            }

            // Right trailing indicator: radio circle normally, replaced with spinner while switching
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
            rowSpinner.setIndeterminateTintList(ColorStateList.valueOf(COLOR_ACCENT));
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
                // Tapping the already-active channel acts like back: dismiss & reopen Account Menu if applicable.
                safeDismissDialog();
                return;
            }

            final String targetDataSyncId = item.resolveSelectionDataSyncId(creds.dataSyncId);
            if (isBlank(targetDataSyncId)) {
                // Channel requires interactive sign-in URL; fall back automatically to WebView switcher.
                suppressReopenAccountMenu = true;
                safeDismissDialog();
                fallbackToWebSwitcher(navigator, screen);
                return;
            }

            setSwitchingState(true, tappedRow);

            NETWORK_EXECUTOR.execute(new Runnable() {
                @Override
                public void run() {
                    invokeValidateAndSaveCredentials(
                            creds.cookie,
                            creds.visitorData,
                            targetDataSyncId,
                            creds.authUser,
                            new SuspendBridge.Callback() {
                                @Override
                                public void onComplete(final Object value, final Throwable error) {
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
                // Persist updated active selection in cache so next open highlights this channel immediately.
                updateCachedSelection(creds.ownerKey, displayedItems, targetDataSyncId, creds.dataSyncId);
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
            if (error != null && isTransientNetworkError(error)) {
                setSwitchingState(false, null);
                Toast.makeText(activity, "Couldn't switch channel. Check your connection.", Toast.LENGTH_SHORT).show();
                return;
            }

            // Auth/session rejection: automatically fall back to Meld's original WebView switcher.
            suppressReopenAccountMenu = true;
            safeDismissDialog();
            fallbackToWebSwitcher(navigator, screen);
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

        void fetchLiveChannels() {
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
                                            ? parseAccountsList(value, creds.dataSyncId)
                                            : null;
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
                // Keep cached channels displayed quietly if a silent background refresh fails or is offline.
                return;
            }
            // No cached channels and live discovery returned < 2 accounts or failed: fall back to WebView.
            Log.w(TAG, "Live channel fetch unavailable with empty cache; falling back to WebView", error);
            suppressReopenAccountMenu = true;
            safeDismissDialog();
            fallbackToWebSwitcher(navigator, screen);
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

    private static void invokeFetchAccounts(
            String cookie,
            String visitorData,
            String dataSyncId,
            String authUser,
            SuspendBridge.Callback callback
    ) {
        try {
            Class<?> authClass = Class.forName("com.metrolist.shared.auth.AuthManager");
            Constructor<?> ctor = authClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object authManager = ctor.newInstance();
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
            Constructor<?> ctor = authClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object authManager = ctor.newInstance();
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

    // -------------------------------------------------------------------------
    // Credentials, paired Spotify metadata, and channel list caching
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

            if (expired) {
                return SpotifyPairStatus.expired(displayName);
            }

            boolean hasSession = !isBlank(sessionRaw) || !isBlank(legacySpDc);
            if (hasSession) {
                return SpotifyPairStatus.connected(displayName);
            }
            return SpotifyPairStatus.disconnected();
        } catch (Throwable t) {
            Log.w(TAG, "Unable to read paired Spotify status for channel", t);
            return SpotifyPairStatus.disconnected();
        }
    }

    private static List<ChannelItem> parseAccountsList(Object listObj, String currentDataSyncId) {
        if (!(listObj instanceof List)) {
            return null;
        }
        List<?> rawList = (List<?>) listObj;
        List<ChannelItem> result = new ArrayList<>(rawList.size());
        String sanitizedCurrent = ChannelIsolationManager.sanitizeDataSyncId(currentDataSyncId);
        for (Object account : rawList) {
            if (account == null) {
                continue;
            }
            String name = readStringField(account, "name");
            String channelHandle = readStringField(account, "channelHandle");
            String byline = readStringField(account, "byline");
            String thumbnailUrl = readStringField(account, "thumbnailUrl");
            String dataSyncId = readStringField(account, "dataSyncId");
            String pageId = readStringField(account, "pageId");
            String signinUrl = readStringField(account, "signinUrl");
            boolean isSelected = readBooleanField(account, "isSelected");
            if (isSelected && isBlank(ChannelIsolationManager.sanitizeDataSyncId(dataSyncId)) && sanitizedCurrent != null) {
                dataSyncId = sanitizedCurrent;
            }
            result.add(new ChannelItem(
                    name,
                    channelHandle,
                    byline,
                    thumbnailUrl,
                    dataSyncId,
                    pageId,
                    signinUrl,
                    isSelected
            ));
        }
        return result;
    }

    private static List<ChannelItem> loadCachedChannels(String expectedOwnerKey) {
        String raw = ChannelIsolationManager.loadCachedChannelsJson();
        if (isBlank(raw)) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(raw);
            String owner = root.optString("ownerKey", "");
            if (!expectedOwnerKey.equals(owner)) {
                return null;
            }
            JSONArray arr = root.optJSONArray("accounts");
            if (arr == null || arr.length() < 2) {
                return null;
            }
            List<ChannelItem> items = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                items.add(new ChannelItem(
                        optNullableString(o, "name"),
                        optNullableString(o, "channelHandle"),
                        optNullableString(o, "byline"),
                        optNullableString(o, "thumbnailUrl"),
                        optNullableString(o, "dataSyncId"),
                        optNullableString(o, "pageId"),
                        optNullableString(o, "signinUrl"),
                        o.optBoolean("isSelected", false)
                ));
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
            String newTargetDataSyncId,
            String previousCurrentDataSyncId
    ) {
        if (items == null || items.size() < 2) {
            return;
        }
        String sanitizedTarget = ChannelIsolationManager.sanitizeDataSyncId(newTargetDataSyncId);
        List<ChannelItem> updated = new ArrayList<>(items.size());
        for (ChannelItem item : items) {
            String selId = item.resolveSelectionDataSyncId(previousCurrentDataSyncId);
            boolean nowSelected = sanitizedTarget != null && sanitizedTarget.equals(selId);
            updated.add(new ChannelItem(
                    item.name,
                    item.channelHandle,
                    item.byline,
                    item.thumbnailUrl,
                    item.dataSyncId,
                    item.pageId,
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
        bgPaint.setColor(0xFF394B68);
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
        content.setCornerRadius(dp(context, 16));
        content.setColor(isActive ? COLOR_CARD_ACTIVE_BG : COLOR_CARD_BG);
        if (isActive) {
            content.setStroke(dp(context, 1), COLOR_CARD_ACTIVE_STROKE);
        }
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(context, 16));
        mask.setColor(Color.WHITE);
        return new RippleDrawable(ColorStateList.valueOf(COLOR_RIPPLE), content, mask);
    }

    private static String formatChannelMeta(ChannelItem item) {
        String handle = trimToNull(item.channelHandle);
        String byline = trimToNull(item.byline);
        if (handle != null && byline != null) {
            if (byline.equalsIgnoreCase(handle)) {
                return handle;
            }
            return handle + " \u00B7 " + byline;
        }
        return (handle != null) ? handle : byline;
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
                if (trimmed.startsWith("SAPISID=") || trimmed.startsWith("__Secure-3PAPISID=")) {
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

        boolean isSignedIn() {
            return !isBlank(cookie)
                    && (cookie.contains("SAPISID=") || cookie.contains("__Secure-3PAPISID="));
        }
    }

    private static final class ChannelItem {
        final String name;
        final String channelHandle;
        final String byline;
        final String thumbnailUrl;
        final String dataSyncId;
        final String pageId;
        final String signinUrl;
        final boolean isSelected;

        ChannelItem(
                String name,
                String channelHandle,
                String byline,
                String thumbnailUrl,
                String dataSyncId,
                String pageId,
                String signinUrl,
                boolean isSelected
        ) {
            this.name = name;
            this.channelHandle = channelHandle;
            this.byline = byline;
            this.thumbnailUrl = thumbnailUrl;
            this.dataSyncId = dataSyncId;
            this.pageId = pageId;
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
         * Mirrors {@code AccountsListResponse.Account.selectionDataSyncId(currentDataSyncId)}.
         */
        String resolveSelectionDataSyncId(String currentDataSyncId) {
            if (isSelected) {
                String sanitizedCurrent = ChannelIsolationManager.sanitizeDataSyncId(currentDataSyncId);
                if (sanitizedCurrent != null) {
                    return sanitizedCurrent;
                }
            }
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
            ringPaint.setColor(selected ? COLOR_ACCENT : COLOR_RADIO_UNSELECTED);

            dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            dotPaint.setStyle(Paint.Style.FILL);
            dotPaint.setColor(COLOR_ACCENT);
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
