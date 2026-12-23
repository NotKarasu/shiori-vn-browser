package app.shiori.reader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class LibraryActivity extends Activity {
    private Library library;
    private List<Library.Entry> entries;
    private final BaseAdapter adapter = new Shelf();
    private final Set<String> fetchedCovers = new HashSet<>();
    private boolean narrow;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        library = new Library(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        narrow = getResources().getConfiguration().screenWidthDp < 600;
        root.setPadding(dp(narrow ? 16 : 32), dp(20), dp(narrow ? 16 : 32), 0);

        TextView title = text("栞  Shiori", 28, "#FF8FB1");
        title.setTypeface(Typeface.SERIF, Typeface.BOLD);
        root.addView(title);
        root.addView(text("Your visual novel shelf  ·  hold OK on a title to edit", 13, "#A99BBD"));

        LinearLayout actions = new LinearLayout(this);
        actions.setPadding(0, dp(10), 0, 0);
        actions.setBaselineAligned(false);
        actions.addView(button("Connect phone",
                v -> startActivity(new Intent(this, ReceiveActivity.class))));
        actions.addView(button("Send to TV", v -> sendDialog(null, null)));
        actions.addView(button("Sync saves", v -> syncDialog()));
        root.addView(actions);

        GridView grid = new GridView(this);
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth(dp(220));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setHorizontalSpacing(dp(12));
        grid.setVerticalSpacing(dp(12));
        grid.setPadding(0, 0, 0, dp(24));
        grid.setClipToPadding(false);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, position, id) -> {
            if (position == entries.size()) edit(null);
            else open(entries.get(position));
        });
        grid.setOnItemLongClickListener((p, v, position, id) -> {
            if (position == entries.size()) return false;
            options(position);
            return true;
        });
        // GridView keeps the selection internally; mirror it so the focused card gets a border.
        grid.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                highlight((GridView) parent);
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
                highlight((GridView) parent);
            }
        });
        grid.setOnFocusChangeListener((v, focused) -> v.post(() -> highlight((GridView) v)));
        // A margin, not padding: cards scrolled upwards are cut off before reaching the buttons.
        LinearLayout.LayoutParams gridSpace = new LinearLayout.LayoutParams(-1, 0, 1);
        gridSpace.topMargin = dp(12);
        root.addView(grid, gridSpace);
        setContentView(root);
        grid.requestFocus();
        if (state == null) handleLink(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleLink(intent);
    }

    /**
     * shiori://send links come from the TV's web page. Any website could make one, so it only
     * pre-fills the dialog (the user still has to tap Send) and only for local network addresses.
     */
    private void handleLink(Intent intent) {
        Uri link = intent.getData();
        if (link == null || !"shiori".equals(link.getScheme()) || !"send".equals(link.getHost())) return;
        String host = link.getQueryParameter("host");
        String pin = link.getQueryParameter("pin");
        String local = "(10\\.\\d+|192\\.168|172\\.(1[6-9]|2\\d|3[01]))\\.\\d+\\.\\d+(:\\d{1,5})?";
        if (host == null || pin == null || !host.matches(local) || !pin.matches("\\d{6}")) return;
        entries = library.load();
        sendDialog(host, pin);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void highlight(GridView grid) {
        for (int i = 0; i < grid.getChildCount(); i++) {
            int position = grid.getFirstVisiblePosition() + i;
            grid.getChildAt(i).setActivated(grid.hasFocus() && position == grid.getSelectedItemPosition());
        }
    }

    private void refresh() {
        entries = library.load();
        adapter.notifyDataSetChanged();
        // Fetch covers for entries that arrived from another device.
        for (Library.Entry e : entries) {
            if (!e.cover.isEmpty() && !library.coverFile(e.id).exists()
                    && fetchedCovers.add(e.id + e.cover)) {
                download(e);
            }
        }
    }

    private Button button(String label, View.OnClickListener action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.parseColor("#F5EEFA"));
        StateListDrawable background = new StateListDrawable();
        GradientDrawable focused = box("#3A2A45", "#FF8FB1", 3);
        background.addState(new int[]{android.R.attr.state_focused}, focused);
        background.addState(new int[]{android.R.attr.state_pressed}, focused);
        background.addState(new int[]{}, box("#241C31", "#3B3049", 1));
        b.setBackground(background);
        b.setPadding(dp(narrow ? 4 : 16), 0, dp(narrow ? 4 : 16), 0);
        b.setSingleLine();
        if (narrow) {
            // Phones: three equal buttons across the width.
            b.setTextSize(13);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
        }
        b.setOnClickListener(action);
        LinearLayout.LayoutParams params = narrow
                ? new LinearLayout.LayoutParams(0, dp(40), 1)
                : new LinearLayout.LayoutParams(-2, dp(40));
        // The row has three buttons; the last one needs no gap after it.
        params.rightMargin = "Sync saves".contentEquals(label) ? 0 : dp(8);
        b.setLayoutParams(params);
        return b;
    }

    private void sendDialog(String linkHost, String code) {
        if (entries.isEmpty()) {
            Toast.makeText(this, "Your shelf is empty", Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        String last = linkHost != null ? linkHost
                : getSharedPreferences("settings", MODE_PRIVATE).getString("tv", "");
        EditText address = field(form, "TV address, e.g. 192.168.1.20", last);
        EditText pin = field(form, "PIN shown on the TV", code != null ? code : "");
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        pin.setInputType(InputType.TYPE_CLASS_NUMBER);
        new AlertDialog.Builder(this)
                .setTitle("Send shelf to TV")
                .setMessage("On the TV, choose \"Add from phone\" first.")
                .setView(form)
                .setPositiveButton("Send", (d, w) -> {
                    String host = address.getText().toString().trim()
                            .replaceFirst("^https?://", "").replaceFirst("/.*$", "");
                    getSharedPreferences("settings", MODE_PRIVATE).edit().putString("tv", host).apply();
                    send(host, pin.getText().toString().trim());
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void syncDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        EditText address = field(form, "Other device's address",
                getSharedPreferences("settings", MODE_PRIVATE).getString("tv", ""));
        EditText pin = field(form, "PIN shown there", "");
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        pin.setInputType(InputType.TYPE_CLASS_NUMBER);
        new AlertDialog.Builder(this)
                .setTitle("Sync saves")
                .setMessage("On the other device, choose \"Connect phone\" first.")
                .setView(form)
                .setPositiveButton("Send mine", (d, w) -> sync(address, pin, true))
                .setNeutralButton("Get theirs", (d, w) -> sync(address, pin, false))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void sync(EditText address, EditText pinField, boolean sending) {
        String host = address.getText().toString().trim()
                .replaceFirst("^https?://", "").replaceFirst("/.*$", "");
        getSharedPreferences("settings", MODE_PRIVATE).edit().putString("tv", host).apply();
        String pin = pinField.getText().toString().trim();
        Toast.makeText(this, "Syncing saves…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String message;
            try {
                String base = "http://" + (host.contains(":") ? host : host + ":" + ReceiveActivity.PORT)
                        + "/saves?pin=" + URLEncoder.encode(pin, "UTF-8");
                SaveStore store = new SaveStore(getFilesDir());
                int count = 0;
                if (sending) {
                    for (String site : store.sites()) {
                        byte[] data = store.read(site);
                        if (data == null) continue;
                        request(base + "&site=" + URLEncoder.encode(site, "UTF-8"), data);
                        count++;
                    }
                } else {
                    String list = new String(request(base, null), StandardCharsets.UTF_8);
                    for (String site : list.split("\n")) {
                        if (site.isEmpty()) continue;
                        byte[] data = request(base + "&site=" + URLEncoder.encode(site, "UTF-8"), null);
                        if (store.receive(site, data)) count++;
                    }
                }
                message = count == 0 ? "No saves to sync yet. Open each game once first."
                        : (sending ? "Sent" : "Got") + " saves for " + count
                        + " game(s). Open a game on " + (sending ? "the other" : "this")
                        + " device to apply them.";
            } catch (IOException | RuntimeException failed) {
                message = "Sync failed. Check the address, PIN and Wi-Fi.";
            }
            String result = message;
            runOnUiThread(() -> Toast.makeText(this, result, Toast.LENGTH_LONG).show());
        }).start();
    }

    /** GET when body is null, otherwise POST. Throws on anything but 200. */
    private static byte[] request(String url, byte[] body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(5000);
            c.setReadTimeout(30000);
            if (body != null) {
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body);
                }
            }
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                return SaveStore.readAll(in, ShelfServer.MAX_SAVE);
            }
        } finally {
            c.disconnect();
        }
    }

    private void send(String host, String pin) {
        JSONArray shelf = new JSONArray();
        try {
            for (Library.Entry e : entries) {
                shelf.put(new JSONObject().put("url", e.url).put("title", e.title).put("cover", e.cover));
            }
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        String target = "http://" + (host.contains(":") ? host : host + ":" + ReceiveActivity.PORT) + "/";
        new Thread(() -> {
            String message;
            try {
                byte[] body = ("pin=" + URLEncoder.encode(pin, "UTF-8")
                        + "&shelf=" + URLEncoder.encode(shelf.toString(), "UTF-8"))
                        .getBytes(StandardCharsets.UTF_8);
                HttpURLConnection c = (HttpURLConnection) new URL(target).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(10000);
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body);
                }
                int status = c.getResponseCode();
                c.disconnect();
                message = status == 200 ? "Shelf sent"
                        : status == 403 ? "Wrong PIN"
                        : status == 429 ? "Locked. Reopen the screen on the TV."
                        : "The TV refused it (" + status + ")";
            } catch (IOException | RuntimeException failed) {
                message = "Couldn't reach the TV. Check the address and Wi-Fi.";
            }
            String result = message;
            runOnUiThread(() -> Toast.makeText(this, result, Toast.LENGTH_LONG).show());
        }).start();
    }

    private void open(Library.Entry e) {
        startActivity(new Intent(this, ReaderActivity.class)
                .putExtra("id", e.id).putExtra("url", e.url));
    }

    private void options(int position) {
        Library.Entry e = entries.get(position);
        String[] items = {"Edit", "Move earlier", "Remove from shelf"};
        new AlertDialog.Builder(this).setTitle(e.title).setItems(items, (d, which) -> {
            if (which == 0) {
                edit(e);
                return;
            }
            if (which == 1 && position > 0) {
                entries.add(position - 1, entries.remove(position));
            } else if (which == 2) {
                entries.remove(position);
                library.coverFile(e.id).delete();
            }
            library.save(entries);
            refresh();
        }).show();
    }

    private void edit(Library.Entry existing) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        EditText url = field(form, "Web address", existing == null ? "" : existing.url);
        EditText name = field(form, "Title (optional)", existing == null ? "" : existing.title);
        EditText cover = field(form, "Cover image address (optional)", existing == null ? "" : existing.cover);
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        cover.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Add a visual novel" : "Edit")
                .setView(form)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String address = Library.webAddress(url.getText().toString());
            if (address == null) {
                url.setError("Enter a web address");
                return;
            }
            for (Library.Entry other : entries) {
                if (other != existing && Addresses.same(other.url, address)) {
                    url.setError("Already on your shelf as " + other.title);
                    return;
                }
            }
            Library.Entry e = existing == null ? new Library.Entry() : existing;
            e.url = address;
            e.title = name.getText().toString().trim();
            if (e.title.isEmpty()) e.title = Uri.parse(address).getHost();
            String newCover = cover.getText().toString().trim();
            boolean coverChanged = !newCover.equals(e.cover);
            e.cover = newCover;
            if (existing == null) entries.add(e);
            library.save(entries);
            if (coverChanged && !newCover.isEmpty()) {   // refresh() downloads it
                library.coverFile(e.id).delete();
                fetchedCovers.remove(e.id + newCover);
            }
            dialog.dismiss();
            refresh();
        });
    }

    private void download(Library.Entry e) {
        File target = library.coverFile(e.id);
        new Thread(() -> {
            File temp = new File(target.getPath() + ".tmp");
            try {
                URLConnection c = new URL(e.cover).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(temp)) {
                    byte[] buffer = new byte[8192];
                    int total = 0;
                    for (int n; (n = in.read(buffer)) > 0; ) {
                        total += n;
                        if (total > 8 * 1024 * 1024) throw new IOException("Cover too large");
                        out.write(buffer, 0, n);
                    }
                }
                if (decode(temp) == null || !temp.renameTo(target)) throw new IOException("Not an image");
                runOnUiThread(adapter::notifyDataSetChanged);
            } catch (Exception failed) {
                temp.delete();
                runOnUiThread(() -> Toast.makeText(this, "Couldn't load the cover", Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    /** Decodes at roughly card size to keep memory low on cheap TVs. */
    private Bitmap decode(File file) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), o);
        o.inSampleSize = 1;
        while (o.outWidth / (o.inSampleSize * 2) >= 480) o.inSampleSize *= 2;
        o.inJustDecodeBounds = false;
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(file.getPath(), o);
    }

    private EditText field(LinearLayout form, String hint, String value) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setText(value);
        field.setSingleLine();
        form.addView(field, new LinearLayout.LayoutParams(-1, -2));
        return field;
    }

    private TextView text(String value, int sp, String color) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(Color.parseColor(color));
        return t;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable box(String fill, String stroke, int width) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(fill));
        d.setCornerRadius(dp(10));
        d.setStroke(dp(width), Color.parseColor(stroke));
        return d;
    }

    private final class Shelf extends BaseAdapter {
        @Override
        public int getCount() {
            return entries == null ? 0 : entries.size() + 1;
        }

        @Override
        public Object getItem(int position) {
            return null;
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View recycled, ViewGroup parent) {
            LinearLayout card = new LinearLayout(LibraryActivity.this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(6), dp(6), dp(6), dp(6));
            StateListDrawable background = new StateListDrawable();
            GradientDrawable focused = box("#3A2A45", "#FF8FB1", 3);
            background.addState(new int[]{android.R.attr.state_activated}, focused);
            background.addState(new int[]{android.R.attr.state_pressed}, focused);
            background.addState(new int[]{}, box("#241C31", "#3B3049", 1));
            card.setBackground(background);

            boolean add = position == entries.size();
            Library.Entry e = add ? null : entries.get(position);
            FrameLayout art = new FrameLayout(LibraryActivity.this) {
                @Override
                protected void onMeasure(int w, int h) {
                    int height = MeasureSpec.getSize(w) * 9 / 16;
                    super.onMeasure(w, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
                }
            };
            Bitmap bitmap = add ? null : decode(library.coverFile(e.id));
            if (bitmap != null) {
                ImageView image = new ImageView(LibraryActivity.this);
                image.setImageBitmap(bitmap);
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                art.addView(image, new FrameLayout.LayoutParams(-1, -1));
            } else {
                String letter = add ? "＋" : e.title.substring(0, e.title.offsetByCodePoints(0, 1));
                TextView placeholder = text(letter, 40, "#FF8FB1");
                placeholder.setTypeface(Typeface.SERIF);
                placeholder.setGravity(Gravity.CENTER);
                art.addView(placeholder, new FrameLayout.LayoutParams(-1, -1));
            }
            card.addView(art, new LinearLayout.LayoutParams(-1, -2));

            TextView label = text(add ? "Add a story" : e.title, 15, "#F5EEFA");
            label.setSingleLine();
            label.setEllipsize(TextUtils.TruncateAt.END);
            label.setGravity(Gravity.CENTER);
            label.setPadding(0, dp(6), 0, dp(2));
            card.addView(label);

            GridView grid = (GridView) parent;
            card.setActivated(grid.hasFocus() && position == grid.getSelectedItemPosition());
            return card;
        }
    }
}
