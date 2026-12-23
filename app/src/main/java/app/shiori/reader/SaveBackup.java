package app.shiori.reader;

import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateFormat;
import android.webkit.WebView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Copies a game's localStorage and small IndexedDB stores into the app's files (not the cache),
 * so saves survive the web engine throwing site data away. The page side is in assets/saves.js.
 *
 * A marker key in localStorage tells a normal start from a wiped one. An empty check would not
 * work, because games often write default settings as soon as they load.
 */
final class SaveBackup {
    private static final String MARKER = "__shiori_marker";
    private static final long JOB_TIMEOUT_MS = 20_000;

    private interface Result {
        /** null if the page failed or didn't answer. */
        void done(JSONObject value);
    }

    private final ReaderActivity activity;
    private final WebView web;
    private final SaveStore store;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final String script;
    private final List<Runnable> waiting = new ArrayList<>();
    private String origin;          // non-null once it is safe to write backups
    private String lastWritten = "";
    private boolean dumping;
    private boolean fullWanted;
    private boolean rotated;
    private boolean warned;
    private int jobs;
    private AlertDialog prompt;
    boolean incomplete;             // some IndexedDB data could not be copied

    SaveBackup(ReaderActivity activity, WebView web) {
        this.activity = activity;
        this.web = web;
        store = new SaveStore(activity.getFilesDir());
        try (InputStream in = activity.getAssets().open("saves.js")) {
            script = new String(SaveStore.readAll(in, 1 << 20), StandardCharsets.UTF_8);
        } catch (IOException broken) {
            throw new IllegalStateException(broken);
        }
    }

    void close() {
        handler.removeCallbacksAndMessages(null);
        if (prompt != null) prompt.dismiss();
    }

    /** Call when a page finishes loading. Applies received saves or restores wiped ones. */
    void pageLoaded() {
        origin = null;
        if (prompt != null && prompt.isShowing()) return;
        web.evaluateJavascript("(function(){try{"
                + "if(navigator.storage&&navigator.storage.persist)navigator.storage.persist();"
                + "return JSON.stringify({origin:location.origin,"
                + "marked:localStorage.getItem('" + MARKER + "')!==null})"
                + "}catch(e){return null}})()", result -> {
            JSONObject page = parse(result);
            if (page == null || activity.isFinishing()) return;
            String site = page.optString("origin");
            if (!site.startsWith("http")) return;
            boolean marked = page.optBoolean("marked");
            File incoming = store.file(site, "incoming");
            if (incoming.exists() && sameContent(site, "incoming", "latest")) incoming.delete();
            if (incoming.exists()) offerIncoming(site, marked);
            else checkWiped(site, marked);
        });
    }

    private void checkWiped(String site, boolean marked) {
        if (marked || !store.file(site, "latest").exists()) {
            ready(site);
            return;
        }
        show(new AlertDialog.Builder(activity)
                .setTitle("Restore your saves?")
                .setMessage("This game's storage is empty, but Shiori has a backup from "
                        + when(site, "latest") + ".")
                .setPositiveButton("Restore", (d, w) -> restore(site, "latest"))
                .setNegativeButton("Start fresh", (d, w) -> {
                    // Keep the old backup reachable from the menu.
                    store.file(site, "latest").renameTo(store.file(site, "previous"));
                    rotated = true;
                    ready(site);
                }));
    }

    private void offerIncoming(String site, boolean marked) {
        String current = store.file(site, "latest").exists()
                ? "Saves on this device are from " + when(site, "latest") + "."
                : "This device has no backup for this game yet.";
        show(new AlertDialog.Builder(activity)
                .setTitle("Use saves from your other device?")
                .setMessage("Received saves are from " + when(site, "incoming") + ".\n" + current)
                .setPositiveButton("Use received", (d, w) -> restore(site, "incoming"))
                .setNegativeButton("Keep these", (d, w) -> {
                    store.file(site, "incoming").delete();
                    checkWiped(site, marked);
                })
                .setNeutralButton("Ask later", (d, w) -> checkWiped(site, marked)));
    }

    private void show(AlertDialog.Builder builder) {
        prompt = builder.setCancelable(false).setOnDismissListener(d -> activity.immersive()).show();
    }

    private void ready(String site) {
        web.evaluateJavascript("try{localStorage.setItem('" + MARKER + "','1')}catch(e){}", null);
        origin = site;
    }

    /** Runs one job in the page and polls for its answer. */
    private void job(String call, Result result) {
        String id = "j" + (++jobs);
        web.evaluateJavascript(script + ";window.__shiori." + call.replace("$id", "'" + id + "'"), null);
        long deadline = System.currentTimeMillis() + JOB_TIMEOUT_MS;
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                web.evaluateJavascript("window.__shiori?window.__shiori.take('" + id + "'):null", raw -> {
                    JSONObject answer = parse(raw);
                    if (answer != null) {
                        result.done(answer.optBoolean("ok") ? answer : null);
                    } else if (System.currentTimeMillis() > deadline) {
                        result.done(null);
                    } else {
                        handler.postDelayed(this, 100);
                    }
                });
            }
        }, 50);
    }

    /**
     * Saves a copy if anything changed, then runs {@code done} (which may be null). The quick
     * form copies localStorage only; the full one includes IndexedDB.
     */
    void snapshot(boolean full, Runnable done) {
        if (origin == null) {
            if (done != null) done.run();
            return;
        }
        if (done != null) waiting.add(done);
        if (dumping) {
            fullWanted |= full;
            return;
        }
        dumping = true;
        job("dump($id," + full + ")", answer -> {
            dumping = false;
            if (answer != null) write(answer.optJSONObject("value"), full);
            if (fullWanted && !full) {
                fullWanted = false;
                snapshot(true, null);
                return;
            }
            fullWanted = false;
            List<Runnable> ready = new ArrayList<>(waiting);
            waiting.clear();
            for (Runnable r : ready) r.run();
        });
    }

    private void write(JSONObject dump, boolean full) {
        if (dump == null || origin == null || !origin.equals(dump.optString("origin"))) return;
        JSONObject data = dump.optJSONObject("data");
        if (data == null) return;
        JSONObject idb = dump.optJSONObject("idb");
        if (full && idb != null) {
            JSONArray skipped = idb.optJSONArray("skipped");
            incomplete = idb.optBoolean("unsupported") || (skipped != null && skipped.length() > 0);
        }
        try {
            // A quick copy, or an empty database list, keeps the databases already backed up.
            if (!has(idb) && store.file(origin, "latest").exists()) {
                idb = load(origin, "latest").optJSONObject("idb");
            }
            // Never replace a real backup with nothing.
            if (data.length() == 0 && !has(idb)) return;
            JSONObject backup = new JSONObject().put("data", data);
            if (has(idb)) backup.put("idb", idb);
            String content = backup.toString();
            if (content.equals(lastWritten)) return;
            File latest = store.file(origin, "latest");
            if (!rotated && latest.exists()) {
                store.write(origin, "previous",
                        store.text(origin, "latest").getBytes(StandardCharsets.UTF_8));
            }
            rotated = true;
            store.write(origin, "latest", backup.put("time", System.currentTimeMillis())
                    .toString().getBytes(StandardCharsets.UTF_8));
            lastWritten = content;
        } catch (IOException | JSONException failed) {
            if (!warned) {
                Toast.makeText(activity, "Couldn't back up saves. Is storage full?",
                        Toast.LENGTH_LONG).show();
            }
            warned = true;
        }
    }

    private static boolean has(JSONObject idb) {
        JSONArray dbs = idb == null ? null : idb.optJSONArray("dbs");
        return dbs != null && dbs.length() > 0;
    }

    private JSONObject load(String site, String slot) throws IOException, JSONException {
        JSONObject backup = new JSONObject(store.text(site, slot));
        // The first backup format was the bare localStorage map.
        if (backup.optJSONObject("data") == null) return new JSONObject().put("data", backup);
        return backup;
    }

    private boolean sameContent(String site, String a, String b) {
        try {
            JSONObject first = load(site, a);
            JSONObject second = load(site, b);
            first.remove("time");
            second.remove("time");
            return first.toString().equals(second.toString());
        } catch (IOException | JSONException different) {
            return false;
        }
    }

    /** Lets the user pick an older copy from the menu. */
    void chooseRestore() {
        String site = origin;
        if (site == null) return;
        List<String> slots = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (String slot : new String[]{"latest", "previous"}) {
            if (store.file(site, slot).exists()) {
                slots.add(slot);
                labels.add((slot.equals("latest") ? "Latest: " : "Earlier: ") + when(site, slot));
            }
        }
        if (slots.isEmpty()) {
            Toast.makeText(activity, "No save backup for this game yet", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle("Replace current saves with")
                .setItems(labels.toArray(new String[0]), (d, which) -> restore(site, slots.get(which)))
                .setNegativeButton("Cancel", null)
                .setOnDismissListener(d -> activity.immersive())
                .show();
    }

    /** Keeps a copy of what is there now as "previous", then replaces it and reloads. */
    private void restore(String site, String slot) {
        JSONObject backup;
        try {
            backup = load(site, slot);
        } catch (IOException | JSONException damaged) {
            Toast.makeText(activity, "That backup can't be read", Toast.LENGTH_LONG).show();
            return;
        }
        origin = null;   // no snapshots until the page has reloaded
        lastWritten = "";
        Toast.makeText(activity, "Restoring saves…", Toast.LENGTH_SHORT).show();
        job("dump($id,true)", current -> {
            keepAsPrevious(site, current == null ? null : current.optJSONObject("value"));
            String json = backup.toString()
                    .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
            job("restore($id," + JSONObject.quote(site) + "," + json + ")", answer -> {
                if (answer == null) {
                    Toast.makeText(activity, "Couldn't restore all saves. An earlier copy is in "
                            + "the menu.", Toast.LENGTH_LONG).show();
                } else if (slot.equals("incoming")) {
                    store.file(site, "incoming").delete();
                }
                web.reload();
            });
        });
    }

    private void keepAsPrevious(String site, JSONObject current) {
        if (current == null) return;
        JSONObject data = current.optJSONObject("data");
        JSONObject idb = current.optJSONObject("idb");
        if ((data == null || data.length() == 0) && !has(idb)) return;
        try {
            JSONObject backup = new JSONObject().put("data", data)
                    .put("time", System.currentTimeMillis());
            if (has(idb)) backup.put("idb", idb);
            store.write(site, "previous", backup.toString().getBytes(StandardCharsets.UTF_8));
            rotated = true;
        } catch (IOException | JSONException full) {
            Toast.makeText(activity, "Couldn't keep a copy of the current saves",
                    Toast.LENGTH_LONG).show();
        }
    }

    private String when(String site, String slot) {
        long time = store.file(site, slot).lastModified();
        try {
            time = load(site, slot).optLong("time", time);
        } catch (IOException | JSONException useFileTime) {
            // Older backups have no time inside.
        }
        return DateFormat.getMediumDateFormat(activity).format(time) + " "
                + DateFormat.getTimeFormat(activity).format(time);
    }

    /** evaluateJavascript wraps a returned string in JSON quotes; undo both layers. */
    private static JSONObject parse(String result) {
        try {
            Object value = new JSONTokener(result).nextValue();
            return value instanceof String ? new JSONObject((String) value) : null;
        } catch (JSONException bad) {
            return null;
        }
    }
}
