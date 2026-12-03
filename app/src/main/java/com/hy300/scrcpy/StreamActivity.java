package com.hy300.scrcpy;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.hy300.scrcpy.adb.AdbLink;
import com.hy300.scrcpy.adb.Resolution;
import com.hy300.scrcpy.stream.ScrcpySession;
import com.hy300.scrcpy.stream.StreamConfig;

public class StreamActivity extends Activity implements SurfaceHolder.Callback, ScrcpySession.Listener {
    private FrameLayout root;
    private SurfaceView sv;
    private TextView overlay;
    private ScrcpySession session;
    private long lastBack;
    private boolean gotFirstFrame;
    private boolean ended;
    private boolean disconnecting;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        sv = new SurfaceView(this);
        root.addView(sv, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        overlay = new TextView(this);
        overlay.setTextColor(Color.WHITE);
        overlay.setTextSize(22);
        overlay.setText("Connecting ...");
        root.addView(overlay, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        setContentView(root);
        sv.getHolder().addCallback(this);
        hideUi();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideUi();
    }

    @SuppressWarnings("deprecation")
    private void hideUi() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    // ---- double-press Back to disconnect ----
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) handleBack();
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    private void handleBack() {
        if (ended || disconnecting) {
            finish();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastBack <= 1500) {
            disconnecting = true;
            overlay.setVisibility(View.VISIBLE);
            overlay.setText("Disconnecting ...");
            final AdbLink l = App.link();
            new Thread(() -> Resolution.reset(l, false)).start();
            if (session != null) session.stop();
            // Never get stuck on "Disconnecting ...": force close after 1.2s
            root.postDelayed(() -> {
                if (!isFinishing()) finish();
            }, 1200);
        } else {
            lastBack = now;
            Toast.makeText(this, "Press Back again to disconnect", Toast.LENGTH_SHORT).show();
        }
    }

    // ---- surface ----
    @Override
    public void surfaceCreated(SurfaceHolder h) {
        AdbLink link = App.link();
        if (link == null) {
            Toast.makeText(this, "ADB is not connected", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        if (session == null) {
            session = new ScrcpySession(link, StreamConfig.from(getIntent()), h.getSurface(),
                    getAssets(), this);
            session.start();
        }
    }

    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        if (session != null) session.stop();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (session != null) session.stop();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (session != null) session.stop();
        final AdbLink l = App.link();
        new Thread(() -> Resolution.reset(l, false)).start();
    }

    // ---- session callbacks (background thread) ----
    @Override
    public void onStatus(final String s) {
        runOnUiThread(() -> {
            if (!gotFirstFrame && !disconnecting) overlay.setText(s);
        });
    }

    @Override
    public void onFirstFrame() {
        runOnUiThread(() -> {
            if (!gotFirstFrame) {
                gotFirstFrame = true;
                overlay.setVisibility(View.GONE);
            }
        });
    }

    @Override
    public void onVideoSize(final int w, final int h) {
        // Keep SurfaceView MATCH_PARENT so Allwinner OMX Surface doesn't recreate mid-stream;
        // MediaCodec VIDEO_SCALING_MODE_SCALE_TO_FIT handles aspect ratio automatically.
    }

    @Override
    public void onEnded(final String reason) {
        runOnUiThread(() -> {
            if (isFinishing()) return;
            if (reason.equals("Disconnected") || disconnecting) {
                Toast.makeText(this, "Disconnected", Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
            ended = true;
            sv.setVisibility(View.INVISIBLE);
            overlay.setVisibility(View.VISIBLE);
            overlay.setPadding(48, 48, 48, 48);
            overlay.setTextSize(18);
            overlay.setText(reason + "\n\n(phone resolution reset - press Back to return)");
            root.postDelayed(() -> { if (!isFinishing()) finish(); }, 15000);
        });
    }
}
