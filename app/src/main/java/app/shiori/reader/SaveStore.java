package app.shiori.reader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Backup files, one set per website: "latest", "previous" (from before this session or before a
 * restore) and "incoming" (sent by another device, not applied yet). Plain Java.
 */
final class SaveStore implements ShelfServer.Saves {
    private static final Pattern SITE = Pattern.compile("https?://[A-Za-z0-9._\\-\\[\\]:]{1,200}");
    private final File dir;

    SaveStore(File filesDir) {
        dir = new File(filesDir, "saves");
        dir.mkdirs();
    }

    File file(String site, String slot) {
        try {
            return new File(dir, URLEncoder.encode(site, "UTF-8") + "." + slot);
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Writes through a temporary file, so a full disk can't destroy the older copy. */
    void write(String site, String slot, byte[] data) throws IOException {
        File temp = file(site, slot + "-tmp");
        try {
            try (OutputStream out = new FileOutputStream(temp)) {
                out.write(data);
            }
            if (!temp.renameTo(file(site, slot))) throw new IOException("Rename failed");
        } finally {
            temp.delete();
        }
    }

    static byte[] readAll(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        for (int n; (n = in.read(buffer)) > 0; ) {
            if (out.size() + n > limit) throw new IOException("Too large");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    String text(String site, String slot) throws IOException {
        try (InputStream in = new FileInputStream(file(site, slot))) {
            return new String(readAll(in, ShelfServer.MAX_SAVE), StandardCharsets.UTF_8);
        }
    }

    @Override
    public List<String> sites() {
        List<String> found = new ArrayList<>();
        String[] names = dir.list();
        if (names == null) return found;
        for (String name : names) {
            if (!name.endsWith(".latest")) continue;
            try {
                found.add(URLDecoder.decode(name.substring(0, name.length() - 7), "UTF-8"));
            } catch (IOException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        return found;
    }

    @Override
    public byte[] read(String site) {
        if (!SITE.matcher(site).matches()) return null;
        try {
            return text(site, "latest").getBytes(StandardCharsets.UTF_8);
        } catch (IOException missing) {
            return null;
        }
    }

    @Override
    public boolean receive(String site, byte[] data) {
        if (!SITE.matcher(site).matches() || data.length < 2 || data[0] != '{') return false;
        try {
            write(site, "incoming", data);
            return true;
        } catch (IOException full) {
            return false;
        }
    }
}
