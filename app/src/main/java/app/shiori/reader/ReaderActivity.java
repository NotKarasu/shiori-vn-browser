package app.shiori.reader;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.UiModeManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JsPromptResult;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Full screen WebView with a D-pad driven cursor. */
public class ReaderActivity extends Activity {
    private static final long HOLD_BACK_MS = 600;
    private static final long BACKUP_EVERY_MS = 30_000;
    private static final long HIDE_CURSOR_MS = 3000;
    private static final int CURSOR_AUTO = 0;
    private static final int CURSOR_HIDDEN = 2;
    private static final String[] CURSOR_NAMES = {"auto-hide", "always visible", "hidden"};
    // Cursor motion, in dp and seconds: a tap nudges, a hold glides and then speeds up.
    private static final float TAP_DP = 4;
    private static final float GLIDE_DP_PER_S = 110;
    private static final float TOP_DP_PER_S = 650;
    private static final float GLIDE_S = 0.25f;
    private static final float RAMP_S = 1.0f;
    private static final float[] SPEEDS = {0.6f, 1f, 1.6f};
    private static final String[] SPEED_NAMES = {"slow", "normal", "fast"};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private WebView web;
    private CursorView cursor;
    private View fullscreenView;
    private WebChromeClient.CustomViewCallback fullscreenCallback;
    private AlertDialog menu;
    private boolean tv;
    private long pressTime;          // non-zero while OK is held
    private boolean backLongHandled;
    private final boolean[] held = new boolean[4];   // up, down, left, right
    private long moveStartNanos;
    private long lastFrameNanos;                     // zero while the cursor is still
    private float twoFingerX, twoFingerY;
    private long twoFingerStart;
    private boolean twoFingerGesture;

    private SaveBackup saves;
    private boolean leaving;

    private final Runnable periodicBackup = new Runnable() {
        @Override
        public void run() {
            saves.snapshot(false, null);
            handler.postDelayed(this, BACKUP_EVERY_MS);
        }
    };

    private final Runnable hideCursor = () -> {
        if (cursorMode() == CURSOR_AUTO) cursor.show(false);
    };

    /** Moves the cursor once per screen refresh, so motion doesn't depend on key repeat. */
    private final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long nanos) {
            int dx = (held[3] ? 1 : 0) - (held[2] ? 1 : 0);
            int dy = (held[1] ? 1 : 0) - (held[0] ? 1 : 0);
            if (dx == 0 && dy == 0) {
                lastFrameNanos = 0;
                return;
            }
            // Cap the gap so a stalled frame on a slow TV can't make the cursor jump.
            float dt = Math.max(0, Math.min((nanos - lastFrameNanos) / 1e9f, 0.05f));
            float t = (nanos - moveStartNanos) / 1e9f;
            lastFrameNanos = nanos;
            float ramp = Math.max(0, Math.min((t - GLIDE_S) / RAMP_S, 1));
            float speed = GLIDE_DP_PER_S + (TOP_DP_PER_S - GLIDE_DP_PER_S) * ramp * ramp;
            nudge(dx * speed * dt, dy * speed * dt);
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    private final Runnable holdBack = () -> {
        backLongHandled = true;
        showMenu();
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        UiModeManager modes = (UiModeManager) getSystemService(UI_MODE_SERVICE);
        tv = modes.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        web = new WebView(this);
        cursor = new CursorView(this);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        root.addView(cursor, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);      // localStorage: where saves usually live
        s.setDatabaseEnabled(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        CookieManager.getInstance().setAcceptCookie(true);

        saves = new SaveBackup(this, web);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                saves.pageLoaded();
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                return !("http".equals(scheme) || "https".equals(scheme));
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String value,
                    JsPromptResult result) {
                prompt(message, value, result);
                return true;
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                fullscreenView = view;
                fullscreenCallback = callback;
                root.addView(view, 1, new FrameLayout.LayoutParams(-1, -1));
            }

            @Override
            public void onHideCustomView() {
                if (fullscreenView == null) return;
                root.removeView(fullscreenView);
                fullscreenView = null;
                fullscreenCallback.onCustomViewHidden();
            }
        });

        root.post(() -> {
            cursor.moveTo(root.getWidth() / 2f, root.getHeight() / 2f);
            if (tv) wakeCursor();
        });
        web.requestFocus();
        web.loadUrl(getIntent().getStringExtra("url"));
        Toast.makeText(this, tv ? "Hold Back for the menu" : "Tap with two fingers for the menu",
                Toast.LENGTH_SHORT).show();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;

        if (code == KeyEvent.KEYCODE_BACK) {
            handleBack(event, down);
            return true;
        }
        if (code == KeyEvent.KEYCODE_MENU) {
            if (!down) showMenu();
            return true;
        }
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
                direction(0, down);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                direction(1, down);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                direction(2, down);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                direction(3, down);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_BUTTON_A:
                if (down && event.getRepeatCount() == 0) press();
                else if (!down) release();
                return true;
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_PAGE_UP:
                if (down) wheel(1);
                return true;
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                if (down) wheel(-1);
                return true;
            default:
                return super.dispatchKeyEvent(event);
        }
    }

    private void handleBack(KeyEvent event, boolean down) {
        if (down) {
            if (event.getRepeatCount() == 0) {
                backLongHandled = false;
                if (tv) handler.postDelayed(holdBack, HOLD_BACK_MS);
            }
            return;
        }
        handler.removeCallbacks(holdBack);
        if (!backLongHandled && !event.isCanceled()) goBack();
    }

    private void goBack() {
        if (fullscreenView != null) {
            fullscreenCallback.onCustomViewHidden();
            root.removeView(fullscreenView);
            fullscreenView = null;
        } else if (web.canGoBack()) {
            web.goBack();
        } else {
            leave();
        }
    }

    /** Backs up the saves before closing. Closes anyway if the page doesn't answer. */
    private void leave() {
        if (leaving) return;
        leaving = true;
        handler.postDelayed(() -> Toast.makeText(this, "Backing up saves…",
                Toast.LENGTH_SHORT).show(), 700);
        handler.postDelayed(this::finish, 12_000);
        saves.snapshot(true, this::finish);
    }

    private void direction(int index, boolean down) {
        if (!down) {
            held[index] = false;
            return;
        }
        if (held[index]) return;   // key repeat: the frame loop is already moving
        held[index] = true;
        float dx = index == 3 ? TAP_DP : index == 2 ? -TAP_DP : 0;
        float dy = index == 1 ? TAP_DP : index == 0 ? -TAP_DP : 0;
        nudge(dx, dy);
        if (lastFrameNanos == 0) {
            moveStartNanos = lastFrameNanos = System.nanoTime();
            Choreographer.getInstance().postFrameCallback(frame);
        }
    }

    private void stopMoving() {
        for (int i = 0; i < held.length; i++) held[i] = false;
        lastFrameNanos = 0;
        Choreographer.getInstance().removeFrameCallback(frame);
    }

    private void nudge(float dxDp, float dyDp) {
        float scale = getResources().getDisplayMetrics().density * SPEEDS[speedIndex()];
        float x = Math.max(0, Math.min(root.getWidth() - 1, cursor.x + dxDp * scale));
        float y = Math.max(0, Math.min(root.getHeight() - 1, cursor.y + dyDp * scale));
        cursor.moveTo(x, y);
        wakeCursor();
        if (pressTime != 0) touch(MotionEvent.ACTION_MOVE);   // drag sliders
        else mouse(MotionEvent.ACTION_HOVER_MOVE, 0);         // menu hover effects
    }

    private void wakeCursor() {
        handler.removeCallbacks(hideCursor);
        int mode = cursorMode();
        cursor.show(mode != CURSOR_HIDDEN);
        if (mode == CURSOR_AUTO) handler.postDelayed(hideCursor, HIDE_CURSOR_MS);
    }

    private int cursorMode() {
        return getSharedPreferences("settings", MODE_PRIVATE).getInt("cursor", CURSOR_AUTO);
    }

    /** Two-finger tap opens the menu on phones, leaving Back free to go back. */
    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            twoFingerGesture = false;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN && e.getPointerCount() == 2) {
            twoFingerGesture = true;
            twoFingerStart = e.getEventTime();
            twoFingerX = e.getX(1);
            twoFingerY = e.getY(1);
        } else if (twoFingerGesture && action == MotionEvent.ACTION_POINTER_UP
                && e.getPointerCount() == 2) {
            int i = e.findPointerIndex(e.getPointerId(1));
            float slop = 24 * getResources().getDisplayMetrics().density;
            if (e.getEventTime() - twoFingerStart < 300
                    && Math.abs(e.getX(i) - twoFingerX) < slop
                    && Math.abs(e.getY(i) - twoFingerY) < slop) {
                MotionEvent cancel = MotionEvent.obtain(e);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);   // so the page doesn't count it as a tap
                cancel.recycle();
                showMenu();
                return true;
            }
        }
        return super.dispatchTouchEvent(e);
    }

    private void press() {
        pressTime = SystemClock.uptimeMillis();
        touch(MotionEvent.ACTION_DOWN);   // clicking never reveals a hidden cursor
    }

    private void release() {
        if (pressTime == 0) return;
        touch(MotionEvent.ACTION_UP);
        pressTime = 0;
    }

    private View target() {
        return fullscreenView != null ? fullscreenView : web;
    }

    private void touch(int action) {
        MotionEvent e = MotionEvent.obtain(pressTime, SystemClock.uptimeMillis(), action,
                cursor.x, cursor.y, 0);
        e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        target().dispatchTouchEvent(e);
        e.recycle();
    }

    private void wheel(int direction) {
        mouse(MotionEvent.ACTION_SCROLL, direction);
    }

    private void mouse(int action, float scroll) {
        MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
        p.id = 0;
        p.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
        c.x = cursor.x;
        c.y = cursor.y;
        c.setAxisValue(MotionEvent.AXIS_VSCROLL, scroll);
        long now = SystemClock.uptimeMillis();
        MotionEvent e = MotionEvent.obtain(now, now, action, 1,
                new MotionEvent.PointerProperties[]{p}, new MotionEvent.PointerCoords[]{c},
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        target().dispatchGenericMotionEvent(e);
        e.recycle();
    }

    private int speedIndex() {
        return getSharedPreferences("settings", MODE_PRIVATE).getInt("speed", 1);
    }

    private void showMenu() {
        if (isFinishing() || (menu != null && menu.isShowing())) return;
        release();
        stopMoving();
        saves.snapshot(true, null);
        List<String> items = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        items.add("Resume");
        actions.add(() -> { });
        if (!clipboard().isEmpty()) {
            items.add("Paste into text box");
            // After the dialog closes, so the page has focus again.
            actions.add(() -> handler.postDelayed(this::paste, 200));
        }
        items.add("Reload page");
        actions.add(web::reload);
        if (Build.VERSION.SDK_INT >= 26) {
            items.add("Use this screen as cover");
            // Wait for the dialog to close so it isn't in the picture.
            actions.add(() -> handler.postDelayed(this::captureCover, 350));
        }
        items.add("Cursor speed: " + SPEED_NAMES[speedIndex()]);
        actions.add(() -> getSharedPreferences("settings", MODE_PRIVATE).edit()
                .putInt("speed", (speedIndex() + 1) % SPEEDS.length).apply());
        items.add("Cursor: " + CURSOR_NAMES[cursorMode()]);
        actions.add(() -> {
            getSharedPreferences("settings", MODE_PRIVATE).edit()
                    .putInt("cursor", (cursorMode() + 1) % CURSOR_NAMES.length).apply();
            wakeCursor();
        });
        items.add("Restore save backup");
        actions.add(saves::chooseRestore);
        if (saves.incomplete) {
            items.add("Note: some data isn't backed up");
            actions.add(() -> Toast.makeText(this, "Large or unusual IndexedDB data is left out. "
                    + "If this game keeps saves there, they aren't covered.", Toast.LENGTH_LONG).show());
        }
        items.add("Back to shelf");
        actions.add(this::leave);
        menu = new AlertDialog.Builder(this)
                .setTitle("栞  Paused")
                .setItems(items.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .setOnDismissListener(d -> immersive())
                .show();
    }

    private String clipboard() {
        ClipboardManager manager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        ClipData clip = manager.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return "";
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        return text == null ? "" : text.toString();
    }

    private void paste() {
        try (InputStream in = getAssets().open("paste.js")) {
            String script = new String(SaveStore.readAll(in, 1 << 16), StandardCharsets.UTF_8);
            // The text is quoted as a string literal, so it can't run as code.
            String literal = JSONObject.quote(clipboard())
                    .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
            web.evaluateJavascript(script.replace("(TEXT)", "(" + literal + ")"), result -> {
                if (!"true".equals(result)) {
                    Toast.makeText(this, "Click the text box first, then choose Paste",
                            Toast.LENGTH_LONG).show();
                }
            });
        } catch (IOException broken) {
            throw new IllegalStateException(broken);
        }
    }

    /** Some pages ask for a token with a browser popup, which the menu can't reach. */
    private void prompt(String message, String value, JsPromptResult result) {
        EditText field = new EditText(this);
        field.setSingleLine();
        field.setText(value);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setMessage(message)
                .setView(field)
                .setPositiveButton("OK", (d, w) -> result.confirm(field.getText().toString()))
                .setNegativeButton("Cancel", (d, w) -> result.cancel())
                .setNeutralButton("Paste", null)
                .setOnCancelListener(d -> result.cancel())
                .setOnDismissListener(d -> immersive())
                .show();
        // Set after showing, so pasting doesn't close the dialog.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                .setOnClickListener(v -> field.setText(clipboard()));
    }

    private void captureCover() {
        if (Build.VERSION.SDK_INT < 26 || isFinishing() || root.getWidth() == 0) return;
        Bitmap shot = Bitmap.createBitmap(480, Math.max(1, 480 * root.getHeight() / root.getWidth()),
                Bitmap.Config.ARGB_8888);
        boolean wasShown = cursor.shown;
        cursor.show(false);
        handler.postDelayed(() -> PixelCopy.request(getWindow(), shot, result -> {
            cursor.show(wasShown);
            boolean saved = false;
            if (result == PixelCopy.SUCCESS) {
                String id = getIntent().getStringExtra("id");
                try (OutputStream out = new FileOutputStream(new Library(this).coverFile(id))) {
                    saved = shot.compress(Bitmap.CompressFormat.JPEG, 85, out);
                } catch (IOException ignored) {
                    saved = false;
                }
            }
            Toast.makeText(this, saved ? "Cover saved" : "Couldn't capture the screen",
                    Toast.LENGTH_SHORT).show();
        }, handler), 100);
    }

    @SuppressWarnings("deprecation")
    void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) immersive();
        else {
            handler.removeCallbacks(holdBack);
            stopMoving();
            release();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(periodicBackup);
        if (!leaving) saves.snapshot(true, null);
        web.onPause();
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        handler.postDelayed(periodicBackup, BACKUP_EVERY_MS);
    }

    @Override
    protected void onDestroy() {
        stopMoving();
        saves.close();
        handler.removeCallbacksAndMessages(null);
        if (menu != null) menu.dismiss();
        root.removeView(web);
        web.destroy();
        super.onDestroy();
    }
}
