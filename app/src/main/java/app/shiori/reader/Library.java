package app.shiori.reader;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** The user's shortcuts, stored as JSON in SharedPreferences. */
final class Library {
    static final class Entry {
        String id = UUID.randomUUID().toString();
        String title = "";
        String url = "";
        String cover = "";
    }

    private final SharedPreferences prefs;
    private final File coverDir;

    Library(Context context) {
        prefs = context.getSharedPreferences("library", Context.MODE_PRIVATE);
        coverDir = new File(context.getFilesDir(), "covers");
        coverDir.mkdirs();
    }

    File coverFile(String id) {
        return new File(coverDir, id + ".jpg");
    }

    /** Returns a usable http(s) address, adding https:// if needed, or null. */
    static String webAddress(String text) {
        if (text == null) return null;
        String address = text.trim();
        if (address.isEmpty()) return null;
        if (!address.contains("://")) address = "https://" + address;
        boolean web = address.startsWith("http://") || address.startsWith("https://");
        String host = Uri.parse(address).getHost();
        return web && host != null && !host.isEmpty() ? address : null;
    }

    /** Adds received entries. An address already on the shelf is updated, not duplicated. */
    void merge(List<Entry> incoming) {
        List<Entry> list = load();
        for (Entry in : incoming) {
            Entry match = null;
            for (Entry e : list) {
                if (Addresses.same(e.url, in.url)) match = e;
            }
            if (match == null) {
                if (in.title.isEmpty()) in.title = Uri.parse(in.url).getHost();
                list.add(in);
                continue;
            }
            if (!in.title.isEmpty()) match.title = in.title;
            if (!in.cover.isEmpty() && !in.cover.equals(match.cover)) {
                match.cover = in.cover;
                coverFile(match.id).delete();
            }
        }
        save(list);
    }

    List<Entry> load() {
        List<Entry> list = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs.getString("entries", "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                Entry e = new Entry();
                e.id = o.getString("id");
                e.title = o.getString("title");
                e.url = o.getString("url");
                e.cover = o.optString("cover");
                list.add(e);
            }
        } catch (JSONException ignored) {
            // A damaged list shows as empty; game saves live elsewhere.
        }
        return list;
    }

    void save(List<Entry> list) {
        JSONArray array = new JSONArray();
        try {
            for (Entry e : list) {
                array.put(new JSONObject().put("id", e.id).put("title", e.title)
                        .put("url", e.url).put("cover", e.cover));
            }
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        prefs.edit().putString("entries", array.toString()).apply();
    }
}
