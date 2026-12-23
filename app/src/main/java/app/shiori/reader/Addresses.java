package app.shiori.reader;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** Decides whether two addresses are the same story. Plain Java, no Android classes. */
final class Addresses {
    private Addresses() {
    }

    static boolean same(String a, String b) {
        return key(a).equals(key(b));
    }

    /**
     * Ignores differences that are only typing: http or https, capitals in the host, default
     * ports, a trailing slash or index.html. Paths stay case sensitive.
     */
    static String key(String address) {
        String text = address.trim();
        try {
            URI u = new URI(text);
            if (u.getRawAuthority() == null) return text;
            String host = u.getRawAuthority().toLowerCase(Locale.ROOT).replaceFirst(":(80|443)$", "");
            String path = u.getRawPath().replaceFirst("/index\\.html?$", "/").replaceFirst("/+$", "");
            String query = u.getRawQuery() == null ? "" : "?" + u.getRawQuery();
            String part = u.getRawFragment();
            return host + path + query + (part == null || part.isEmpty() ? "" : "#" + part);
        } catch (URISyntaxException unusual) {
            return text;
        }
    }
}
