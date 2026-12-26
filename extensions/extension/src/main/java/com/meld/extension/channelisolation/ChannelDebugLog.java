package com.meld.extension.channelisolation;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Lightweight, privacy-safe diagnostics logger and in-app log viewer for Channel Isolation and the
 * Streamlined Channel Switcher.
 *
 * <p>Persists recent timestamped events to {@code <filesDir>/meld_channel_debug.log} so traces
 * survive {@code Activity.recreate()} and app restarts without requiring {@code adb logcat}. Never
 * logs raw auth cookies, Spotify tokens, or raw {@code dataSyncId} values.</p>
 */
@SuppressWarnings("unused")
public final class ChannelDebugLog {
    private static final String TAG = "MeldChannelDebug";
    private static final String LOG_FILE_NAME = "meld_channel_debug.log";
    private static final int MAX_ENTRIES = 250;
    private static final int MAX_FILE_BYTES = 48 * 1024;

    private static final int COLOR_BG = 0xFF151921;
    private static final int COLOR_STROKE = 0xFF2B3240;
    private static final int COLOR_PANEL = 0xFF0E1117;
    private static final int COLOR_TEXT = 0xFFE6EAF2;
    private static final int COLOR_SUBTEXT = 0xFF9AA3B2;
    private static final int COLOR_ACCENT = 0xFFA8C7FA;
    private static final int COLOR_BTN_BG = 0xFF252C38;
    private static final int COLOR_BTN_PRIMARY_BG = 0xFF284B7A;
    private static final int COLOR_RIPPLE = 0x33A8C7FA;

    private static final Object LOCK = new Object();
    private static final ArrayDeque<String> RING = new ArrayDeque<>(MAX_ENTRIES);
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static volatile boolean debugModeEnabled;
    private static volatile boolean loadedFromDisk;
    private static volatile Context appContext;

    private ChannelDebugLog() {
    }

    /**
     * Called from {@code App.onCreate()} when the Morphe "Debug mode" patch option is enabled.
     */
    public static void enable() {
        debugModeEnabled = true;
        log("DEBUG", "Debug mode enabled via patch option");
    }

    public static boolean isEnabled() {
        return debugModeEnabled;
    }

    static void init(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        if (app == null) {
            app = context;
        }
        synchronized (LOCK) {
            if (appContext == null) {
                appContext = app;
            }
            if (!loadedFromDisk) {
                loadedFromDisk = true;
                loadExistingLocked();
            }
        }
    }

    static void log(String component, String message) {
        log(component, message, null);
    }

    static void log(String component, String message, Throwable error) {
        String ts = formatTimestamp();
        StringBuilder sb = new StringBuilder();
        sb.append(ts).append(" [").append(component).append("] ").append(message);
        if (error != null) {
            sb.append(" | ").append(error.getClass().getName());
            if (error.getMessage() != null && !error.getMessage().isEmpty()) {
                sb.append(": ").append(error.getMessage());
            }
            String stack = formatCompactStack(error);
            if (!stack.isEmpty()) {
                sb.append('\n').append(stack);
            }
        }
        String entry = sb.toString();

        if (error != null) {
            Log.w(TAG, entry, error);
        } else if (debugModeEnabled) {
            Log.i(TAG, entry);
        } else {
            Log.d(TAG, entry);
        }

        synchronized (LOCK) {
            if (RING.size() >= MAX_ENTRIES) {
                RING.removeFirst();
            }
            RING.addLast(entry);
            appendToDiskLocked(entry);
        }
    }

    static void clear() {
        synchronized (LOCK) {
            RING.clear();
            File file = getLogFileLocked();
            if (file != null && file.exists()) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    /**
     * Hooked into {@code YouTubeSyncState.failed(operation, retry)} to record which sync operation
     * triggered the "Could not sync with YouTube Music" snackbar along with live delegation state.
     */
    public static void onYouTubeSyncFailed(String operation) {
        try {
            Object settingsShared = ChannelSwitchCoordinator.getSettingsSharedInstance();
            String dataSync = null;
            String delegatedId = null;
            String delegatedFor = null;
            if (settingsShared != null) {
                dataSync = safeInvokeString(settingsShared, "getDataSyncId");
                delegatedId = safeInvokeString(settingsShared, "getDelegatedSessionId");
                delegatedFor = safeInvokeString(settingsShared, "getDelegatedSessionDataSyncId");
            }
            boolean delegatedMatch = dataSync != null && !dataSync.trim().isEmpty() && dataSync.equals(delegatedFor);
            log("YouTubeSync", "failed op=" + operation
                    + " active=" + maskChannel(ChannelIsolationManager.getActiveChannelId())
                    + " dataSync=" + maskChannel(dataSync)
                    + " hasDelegated=" + (delegatedId != null && !delegatedId.trim().isEmpty())
                    + " delegatedMatch=" + delegatedMatch);
        } catch (Throwable t) {
            log("YouTubeSync", "failed op=" + operation, t);
        }
    }

    private static String readActiveSyncFailures() {
        try {
            Class<?> cls = Class.forName("com.metrolist.shared.auth.YouTubeSyncState");
            java.lang.reflect.Field f = cls.getDeclaredField("pending");
            f.setAccessible(true);
            Object flow = f.get(null);
            if (flow == null) {
                return "[]";
            }
            Object val = flow.getClass().getMethod("getValue").invoke(flow);
            if (val instanceof java.util.Map) {
                return ((java.util.Map<?, ?>) val).keySet().toString();
            }
        } catch (Throwable ignored) {
        }
        return "[]";
    }

    private static String safeInvokeString(Object target, String methodName) {
        try {
            Object v = target.getClass().getMethod(methodName).invoke(target);
            return (v instanceof String) ? (String) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String buildFullReport(String headerNote) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Meld Channel Isolation Debug Report ===\n");
        sb.append("debugMode=").append(debugModeEnabled)
                .append(" android=").append(Build.VERSION.RELEASE)
                .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        if (appContext != null) {
            sb.append("package=").append(appContext.getPackageName()).append('\n');
        }
        sb.append("primary=").append(maskChannel(ChannelIsolationManager.getPrimaryChannelId()))
                .append(" active=").append(maskChannel(ChannelIsolationManager.getActiveChannelId()))
                .append(" pending=").append(ChannelIsolationManager.hasPendingChannelSwitch()).append('\n');
        sb.append("songDb=").append(ChannelIsolationManager.getActiveDatabaseName())
                .append(" meldDb=").append(ChannelIsolationManager.getActiveMeldDatabaseName()).append('\n');
        sb.append("syncFailures=").append(readActiveSyncFailures()).append('\n');
        Activity act = ChannelIsolationManager.getCurrentActivity();
        sb.append("activity=").append(act != null ? act.getClass().getName() : "null").append('\n');
        if (headerNote != null && !headerNote.trim().isEmpty()) {
            sb.append("note=").append(headerNote.trim()).append('\n');
        }
        sb.append("\n--- Events (oldest -> newest) ---\n");
        synchronized (LOCK) {
            if (RING.isEmpty()) {
                sb.append("(no events recorded yet)\n");
            } else {
                for (String line : RING) {
                    sb.append(line).append('\n');
                }
            }
        }
        return sb.toString();
    }

    static void showDebugDialog(
            final Activity activity,
            final String titleText,
            final String headerNote,
            final Runnable onOpenWebSwitcher
    ) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                final Dialog dialog = new Dialog(activity);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
                dialog.setCancelable(true);
                dialog.setCanceledOnTouchOutside(true);

                LinearLayout root = new LinearLayout(activity);
                root.setOrientation(LinearLayout.VERTICAL);
                root.setPadding(dp(activity, 18), dp(activity, 18), dp(activity, 18), dp(activity, 16));

                GradientDrawable bg = new GradientDrawable();
                bg.setColor(COLOR_BG);
                bg.setCornerRadius(dp(activity, 24));
                bg.setStroke(dp(activity, 1), COLOR_STROKE);
                root.setBackground(bg);

                TextView title = new TextView(activity);
                title.setText(titleText != null ? titleText : "Channel Isolation Debug Log");
                title.setTextColor(COLOR_TEXT);
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
                title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                root.addView(title);

                if (headerNote != null && !headerNote.trim().isEmpty()) {
                    TextView note = new TextView(activity);
                    note.setText(headerNote.trim());
                    note.setTextColor(0xFFF2B8B5);
                    note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                    LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    noteLp.topMargin = dp(activity, 6);
                    root.addView(note, noteLp);
                }

                final String report = buildFullReport(headerNote);

                final ScrollView vScroll = new ScrollView(activity);
                GradientDrawable panelBg = new GradientDrawable();
                panelBg.setColor(COLOR_PANEL);
                panelBg.setCornerRadius(dp(activity, 12));
                panelBg.setStroke(dp(activity, 1), COLOR_STROKE);
                vScroll.setBackground(panelBg);
                vScroll.setPadding(dp(activity, 10), dp(activity, 10), dp(activity, 10), dp(activity, 10));

                HorizontalScrollView hScroll = new HorizontalScrollView(activity);
                final TextView logView = new TextView(activity);
                logView.setText(report);
                logView.setTextColor(COLOR_TEXT);
                logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                logView.setTypeface(Typeface.MONOSPACE);
                logView.setTextIsSelectable(true);
                hScroll.addView(logView);
                vScroll.addView(hScroll);

                DisplayMetrics dm = activity.getResources().getDisplayMetrics();
                LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (int) (dm.heightPixels * 0.45f)
                );
                scrollLp.topMargin = dp(activity, 12);
                scrollLp.bottomMargin = dp(activity, 14);
                root.addView(vScroll, scrollLp);

                vScroll.post(new Runnable() {
                    @Override
                    public void run() {
                        vScroll.fullScroll(View.FOCUS_DOWN);
                    }
                });

                LinearLayout actions = new LinearLayout(activity);
                actions.setOrientation(LinearLayout.HORIZONTAL);
                actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

                TextView clearBtn = makeButton(activity, "Clear", false);
                clearBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        clear();
                        logView.setText(buildFullReport(headerNote));
                        Toast.makeText(activity, "Debug log cleared", Toast.LENGTH_SHORT).show();
                    }
                });
                actions.addView(clearBtn);

                TextView copyBtn = makeButton(activity, "Copy logs", true);
                LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                copyLp.leftMargin = dp(activity, 8);
                copyBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        copyToClipboard(activity, logView.getText().toString());
                    }
                });
                actions.addView(copyBtn, copyLp);

                if (onOpenWebSwitcher != null) {
                    TextView webBtn = makeButton(activity, "Web switcher", false);
                    LinearLayout.LayoutParams webLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                    );
                    webLp.leftMargin = dp(activity, 8);
                    webBtn.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            dialog.dismiss();
                            onOpenWebSwitcher.run();
                        }
                    });
                    actions.addView(webBtn, webLp);
                }

                TextView closeBtn = makeButton(activity, "Close", false);
                LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                closeLp.leftMargin = dp(activity, 8);
                closeBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        dialog.dismiss();
                    }
                });
                actions.addView(closeBtn, closeLp);

                root.addView(actions, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                ));

                dialog.setContentView(root);
                Window window = dialog.getWindow();
                if (window != null) {
                    window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                    window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                    WindowManager.LayoutParams lp = window.getAttributes();
                    lp.width = Math.min(dm.widthPixels - dp(activity, 28), dp(activity, 460));
                    lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
                    lp.dimAmount = 0.65f;
                    window.setAttributes(lp);
                }

                try {
                    dialog.show();
                } catch (Throwable t) {
                    Log.w(TAG, "Failed showing debug dialog", t);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            MAIN_HANDLER.post(task);
        }
    }

    private static TextView makeButton(Context context, String label, boolean primary) {
        TextView btn = new TextView(context);
        btn.setText(label);
        btn.setTextColor(primary ? COLOR_TEXT : COLOR_ACCENT);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        btn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        btn.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8));
        btn.setClickable(true);
        btn.setFocusable(true);

        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(context, 14));
        shape.setColor(primary ? COLOR_BTN_PRIMARY_BG : COLOR_BTN_BG);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(context, 14));
        mask.setColor(Color.WHITE);
        btn.setBackground(new RippleDrawable(ColorStateList.valueOf(COLOR_RIPPLE), shape, mask));
        return btn;
    }

    private static void copyToClipboard(Context context, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Meld Channel Debug Log", text));
                Toast.makeText(context, "Debug log copied to clipboard", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed copying debug log", t);
        }
    }

    private static void loadExistingLocked() {
        File file = getLogFileLocked();
        if (file == null || !file.exists()) {
            return;
        }
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (RING.size() >= MAX_ENTRIES) {
                    RING.removeFirst();
                }
                RING.addLast(line);
            }
        } catch (Throwable ignored) {
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void appendToDiskLocked(String entry) {
        File file = getLogFileLocked();
        if (file == null) {
            return;
        }
        FileOutputStream fos = null;
        try {
            if (file.exists() && file.length() > MAX_FILE_BYTES) {
                // Rewrite trimmed buffer so the file stays bounded.
                StringBuilder all = new StringBuilder();
                for (String line : RING) {
                    all.append(line).append('\n');
                }
                fos = new FileOutputStream(file, false);
                fos.write(all.toString().getBytes(StandardCharsets.UTF_8));
            } else {
                fos = new FileOutputStream(file, true);
                fos.write((entry + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static File getLogFileLocked() {
        if (appContext == null) {
            return null;
        }
        File dir = appContext.getFilesDir();
        return (dir != null) ? new File(dir, LOG_FILE_NAME) : null;
    }

    private static String formatTimestamp() {
        return new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    private static String formatCompactStack(Throwable error) {
        try {
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            error.printStackTrace(pw);
            String[] lines = sw.toString().split("\n");
            StringBuilder out = new StringBuilder();
            int limit = Math.min(lines.length, 8);
            for (int i = 0; i < limit; i++) {
                if (i > 0) {
                    out.append('\n');
                }
                out.append("  ").append(lines[i].trim());
            }
            return out.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String maskChannel(String channelKey) {
        if (channelKey == null || channelKey.trim().isEmpty()) {
            return "null";
        }
        return "ch#" + ChannelIsolationManager.hashChannelKey(channelKey).substring(0, 8);
    }

    private static int dp(Context context, int dp) {
        return Math.round(dp * context.getResources().getDisplayMetrics().density);
    }
}
