package dev.oai.microuter;

import android.app.Activity;
import android.content.ComponentName;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;

public final class MainActivity extends Activity {
    private static final int REQUEST_SHIZUKU_PERMISSION = 4101;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextView statusView;
    private IMicRouter router;
    private boolean serviceBound;
    private Shizuku.UserServiceArgs serviceArgs;

    private final Shizuku.OnBinderReceivedListener binderReceivedListener =
            () -> runOnUiThread(() -> append("Shizuku binder received."));
    private final Shizuku.OnBinderDeadListener binderDeadListener =
            () -> runOnUiThread(() -> {
                router = null;
                serviceBound = false;
                append("Shizuku binder died. Restart Shizuku and reconnect.");
            });
    private final Shizuku.OnRequestPermissionResultListener permissionListener =
            (requestCode, grantResult) -> {
                if (requestCode != REQUEST_SHIZUKU_PERMISSION) return;
                runOnUiThread(() -> {
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        append("Shizuku app permission granted.");
                        bindUserService();
                    } else {
                        append("Shizuku app permission denied.");
                    }
                });
            };

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            router = IMicRouter.Stub.asInterface(service);
            serviceBound = true;
            append("Connected to privileged UserService.");
            refreshStatus();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            router = null;
            serviceBound = false;
            append("UserService disconnected.");
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener);
        Shizuku.addBinderDeadListener(binderDeadListener);
        Shizuku.addRequestPermissionResultListener(permissionListener);
        append("Ready. v0.6 adds preferred Remote Submix routing and system-wide recording monitoring.");
        append("Start automatic routing before testing apps. AirPods PCM is supplied by the LibrePods bridge; until that bridge is connected, auto mode injects silence.");
    }

    private void buildUi() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(0xFFF4F6FA);

        TextView title = new TextView(this);
        title.setText("Shizuku Mic Router");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setTextColor(0xFF172033);
        root.addView(title, new LinearLayout.LayoutParams(-1, -2));

        TextView subtitle = new TextView(this);
        subtitle.setText("System-wide microphone routing · Shizuku / ADB UID 2000");
        subtitle.setTextSize(14);
        subtitle.setTextColor(0xFF536176);
        LinearLayout.LayoutParams subtitleLp = new LinearLayout.LayoutParams(-1, -2);
        subtitleLp.bottomMargin = dp(12);
        root.addView(subtitle, subtitleLp);

        TextView warning = new TextView(this);
        warning.setText("Automatic mode is normally started by the LibrePods integration after AirPods connect. It requires a registered LibrePods PCM bridge; without that client, the Router refuses to redirect apps to silence. The 440 Hz test is a separate route test. Cellular telephony presets are experimental.");
        warning.setTextSize(14);
        warning.setTextColor(0xFF7A3C00);
        warning.setPadding(dp(12), dp(10), dp(12), dp(10));
        warning.setBackgroundColor(0xFFFFEBD6);
        LinearLayout.LayoutParams warningLp = new LinearLayout.LayoutParams(-1, -2);
        warningLp.bottomMargin = dp(12);
        root.addView(warning, warningLp);

        addButton(root, "1. Connect to Shizuku (ADB UID 2000)", v -> connectToShizuku());
        addButton(root, "Stop automatic routing / restore previous routes", v -> stopAuto());
        addButton(root, "Test 440 Hz — MIC only", v -> startTone(false));
        addButton(root, "Test 440 Hz — all common sources", v -> startTone(true));
        addButton(root, "A/B: AUTO + synthetic tone (injector paused when idle = current)", v -> startSyntheticAuto(false));
        addButton(root, "A/B: AUTO + synthetic tone (injector keeps running when idle)", v -> startSyntheticAuto(true));
        addButton(root, "STOP test tone / restore previous routes", v -> stopTone());
        addButton(root, "Refresh status", v -> refreshStatus());

        TextView logLabel = new TextView(this);
        logLabel.setText("Diagnostic log");
        logLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        logLabel.setTextColor(0xFF172033);
        logLabel.setPadding(0, dp(10), 0, dp(6));
        root.addView(logLabel, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        statusView = new TextView(this);
        statusView.setTextSize(12);
        statusView.setTextColor(0xFF172033);
        statusView.setTypeface(Typeface.MONOSPACE);
        statusView.setPadding(dp(10), dp(10), dp(10), dp(10));
        statusView.setBackgroundColor(0xFFFFFFFF);
        scroll.addView(statusView, new ScrollView.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentView(root);
    }

    private void addButton(LinearLayout parent, String text, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(5);
        parent.addView(button, lp);
    }

    private void connectToShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                append("Shizuku binder is not available. Start Shizuku from its app using Wireless debugging, then retry.");
                return;
            }
            if (Shizuku.isPreV11()) {
                append("This build requires Shizuku API/server v11 or newer (v13+ recommended for Context constructor).");
                return;
            }
            int serverUid = Shizuku.getUid();
            append("Shizuku server UID=" + serverUid);
            if (serverUid != 2000) {
                append("Not starting: expected ADB shell UID 2000. Start Shizuku through Wireless debugging, not root/Sui.");
                return;
            }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                append("Requesting this app's Shizuku permission…");
                Shizuku.requestPermission(REQUEST_SHIZUKU_PERMISSION);
                return;
            }
            bindUserService();
        } catch (Throwable error) {
            append("Shizuku connect error: " + error);
        }
    }

    private void bindUserService() {
        if (serviceBound && router != null) {
            append("UserService is already connected.");
            refreshStatus();
            return;
        }
        if (!Shizuku.pingBinder() || Shizuku.getUid() != 2000) {
            append("Shizuku is unavailable or is not running as ADB UID 2000.");
            return;
        }
        try {
            serviceArgs = new Shizuku.UserServiceArgs(
                    new ComponentName(getPackageName(), MicRouterUserService.class.getName()))
                    .daemon(true)
                    .processNameSuffix("microuter")
                    .debuggable(true)
                    .version(17);
            Shizuku.bindUserService(serviceArgs, serviceConnection);
            append("Binding Shizuku UserService…");
        } catch (Throwable error) {
            append("UserService bind failed: " + error);
        }
    }

    private void startTone(boolean allCommonSources) {
        if (router == null) {
            append("Connect to Shizuku first.");
            return;
        }
        runRemote("Start test tone", remote -> remote.startTestTone(allCommonSources));
    }

    private void startSyntheticAuto(boolean keepInjectorRunningWhenIdle) {
        if (router == null) {
            append("Connect to Shizuku first.");
            return;
        }
        append("A/B test: turn OFF 'System-wide AirPods microphone' in LibrePods first. Then record a Telegram "
                + "voice message and say whether you hear a 440 Hz tone. Auto-stops after 10 min; use "
                + "'Stop automatic routing' to end it sooner.");
        runRemote("Start synthetic AUTO (idle silence=" + keepInjectorRunningWhenIdle + ")",
                remote -> remote.startSyntheticAutoRouting(keepInjectorRunningWhenIdle));
    }

    private void stopTone() {
        if (router == null) {
            append("No connected UserService.");
            return;
        }
        runRemote("Stop test tone", IMicRouter::stopTestTone);
    }

    private void stopAuto() {
        if (router == null) {
            append("No connected UserService.");
            return;
        }
        runRemote("Stop automatic routing", IMicRouter::stopAutoRouting);
    }

    private void refreshStatus() {
        if (router == null) {
            append("No UserService connected yet.");
            return;
        }
        runRemote("Status", IMicRouter::getStatus);
    }

    private interface RemoteCall {
        String call(IMicRouter service) throws Exception;
    }

    private void runRemote(String label, RemoteCall call) {
        IMicRouter current = router;
        if (current == null) {
            append("UserService is not connected.");
            return;
        }
        worker.execute(() -> {
            try {
                String result = call.call(current);
                mainHandler.post(() -> append(label + ":\n" + result));
            } catch (Throwable error) {
                mainHandler.post(() -> append(label + " failed: " + error));
            }
        });
    }

    private void append(String message) {
        if (statusView == null) return;
        statusView.append(message + "\n\n");
        final int scrollAmount = statusView.getLayout() == null ? 0
                : statusView.getLayout().getLineTop(statusView.getLineCount()) - statusView.getHeight();
        if (scrollAmount > 0) statusView.scrollTo(0, scrollAmount);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener);
        Shizuku.removeBinderDeadListener(binderDeadListener);
        Shizuku.removeRequestPermissionResultListener(permissionListener);
        if (serviceBound && serviceArgs != null) {
            // Do not stop AUTO mode when the UI Activity is closed. The Shizuku UserService
            // is daemonized and LibrePods may remain connected as a second Binder client.
            // Prevent accidentally leaving a synthetic test tone running, though.
            try {
                if (router != null) {
                    String currentStatus = router.getStatus();
                    if (currentStatus.contains("mode=TEST_TONE")) router.stopTestTone();
                }
            } catch (Throwable ignored) {
            }
            try {
                Shizuku.unbindUserService(serviceArgs, serviceConnection, false);
            } catch (Throwable ignored) {
            }
        }
        worker.shutdownNow();
        super.onDestroy();
    }
}
