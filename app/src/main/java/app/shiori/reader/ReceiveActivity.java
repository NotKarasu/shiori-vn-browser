package app.shiori.reader;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Build;
import android.os.PersistableBundle;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** Listens for shelf entries while, and only while, this screen is visible. */
public class ReceiveActivity extends Activity {
    static final int PORT = 8765;
    private ShelfServer server;
    private LinearLayout root;
    private TextView status;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        setContentView(root);
    }

    @Override
    protected void onStart() {
        super.onStart();
        root.removeAllViews();
        root.setOrientation(LinearLayout.VERTICAL);
        line("Connect your phone", 24, "#FF8FB1");
        try {
            SaveStore store = new SaveStore(getFilesDir());
            server = new ShelfServer(PORT, this::receive, new ShelfServer.Saves() {
                @Override
                public List<String> sites() {
                    return store.sites();
                }

                @Override
                public byte[] read(String site) {
                    return store.read(site);
                }

                @Override
                public boolean receive(String site, byte[] data) {
                    boolean stored = store.receive(site, data);
                    if (stored) {
                        runOnUiThread(() -> status.setText(
                                "Saves received. Open the game to apply them."));
                    }
                    return stored;
                }
            });
        } catch (IOException failed) {
            line("Couldn't start listening. Go back and try again.", 16, "#F5EEFA");
            return;
        }
        List<String> addresses = addresses();
        if (addresses.isEmpty()) {
            line("Not connected to a network.", 16, "#F5EEFA");
        } else {
            line("On the same Wi-Fi, scan with your phone's camera", 16, "#A99BBD");
            qr("http://" + addresses.get(0) + ":" + server.port() + "/?pin=" + server.pin);
            line("or type it in:", 14, "#A99BBD");
            for (String address : addresses) {
                line(address + ":" + server.port(), 20, "#F5EEFA");
            }
            line("PIN  " + server.pin, 26, "#FF8FB1");
        }
        status = line("Press Back when you're done", 14, "#A99BBD");
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (server != null) server.stop();
        server = null;
    }

    /** Runs on the server thread. */
    private int receive(Map<String, String> form) {
        List<Library.Entry> incoming = new ArrayList<>();
        String text = form.get("text");
        if (text != null) {
            // Tokens copied from chat apps often pick up stray spaces or line breaks.
            String trimmed = text.trim();
            if (trimmed.isEmpty()) return 0;
            runOnUiThread(() -> copy(trimmed));
            return 1;
        }
        String shelf = form.get("shelf");
        try {
            if (shelf == null) {
                add(incoming, form.get("url"), form.get("title"), form.get("cover"));
            } else {
                JSONArray array = new JSONArray(shelf);
                for (int i = 0; i < array.length(); i++) {
                    JSONObject o = array.getJSONObject(i);
                    add(incoming, o.optString("url"), o.optString("title"), o.optString("cover"));
                }
            }
        } catch (JSONException malformed) {
            return 0;
        }
        if (incoming.isEmpty()) return 0;
        // The library is only ever written from the UI thread.
        runOnUiThread(() -> {
            new Library(this).merge(incoming);
            status.setText("Received " + incoming.size() + ". Press Back to see your shelf.");
        });
        return incoming.size();
    }

    private void copy(String text) {
        ClipData clip = ClipData.newPlainText("From your phone", text);
        if (Build.VERSION.SDK_INT >= 24) {
            // Keeps a token out of clipboard previews on newer Android.
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
        }
        ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(clip);
        status.setText("Text copied (" + text.length() + " characters). Open the game, tap the "
                + "text box, then choose Paste in the menu.");
    }

    private void add(List<Library.Entry> list, String url, String title, String cover) {
        Library.Entry e = new Library.Entry();
        e.url = Library.webAddress(url);
        if (e.url == null) return;
        e.title = title == null ? "" : title.trim();
        String coverUrl = Library.webAddress(cover);
        e.cover = coverUrl == null ? "" : coverUrl;
        list.add(e);
    }

    private void qr(String text) {
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.MARGIN, 3);   // the white border scanners need
        try {
            BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints);
            int w = m.getWidth();
            int[] pixels = new int[w * w];
            for (int y = 0; y < w; y++) {
                for (int x = 0; x < w; x++) {
                    pixels[y * w + x] = m.get(x, y) ? Color.BLACK : Color.WHITE;
                }
            }
            Bitmap small = Bitmap.createBitmap(pixels, w, w, Bitmap.Config.RGB_565);
            // Fit short TV screens, and scale by whole pixels so the edges stay sharp.
            int shortSide = Math.min(getResources().getDisplayMetrics().widthPixels,
                    getResources().getDisplayMetrics().heightPixels);
            int size = Math.max(1, shortSide * 2 / 5 / w) * w;
            ImageView image = new ImageView(this);
            image.setImageBitmap(Bitmap.createScaledBitmap(small, size, size, false));
            image.setContentDescription("QR code for adding from a phone");
            root.addView(image, new LinearLayout.LayoutParams(size, size));
        } catch (WriterException impossible) {
            // The typed address below still works.
        }
    }

    private static List<String> addresses() {
        List<String> found = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        found.add(a.getHostAddress());
                    }
                }
            }
        } catch (SocketException ignored) {
            // Reported as "not connected".
        }
        return found;
    }

    private TextView line(String value, int sp, String color) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(Color.parseColor(color));
        t.setGravity(Gravity.CENTER);
        t.setPadding(24, 4, 24, 4);
        root.addView(t);
        return t;
    }
}
