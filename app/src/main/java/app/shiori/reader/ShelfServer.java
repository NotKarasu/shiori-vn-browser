package app.shiori.reader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A tiny PIN protected web form for the local network. Plain Java, no Android classes. */
final class ShelfServer {
    interface Receiver {
        /** Returns how many entries were accepted. */
        int receive(Map<String, String> form);
    }

    interface Saves {
        List<String> sites();

        byte[] read(String site);

        boolean receive(String site, byte[] data);
    }

    static final int MAX_SAVE = 16 * 1024 * 1024;
    private static final int MAX_BODY = 256 * 1024;
    private static final int MAX_WRONG_PINS = 10;

    final String pin = String.format("%06d", new SecureRandom().nextInt(1_000_000));
    private final Receiver receiver;
    private final Saves saves;
    private final ServerSocket socket;
    private int wrongPins;

    ShelfServer(int preferredPort, Receiver receiver, Saves saves) throws IOException {
        this.receiver = receiver;
        this.saves = saves;
        ServerSocket s;
        try {
            s = new ServerSocket(preferredPort);
        } catch (IOException busy) {
            s = new ServerSocket(0);
        }
        socket = s;
        Thread thread = new Thread(this::run, "shelf-server");
        thread.setDaemon(true);
        thread.start();
    }

    int port() {
        return socket.getLocalPort();
    }

    void stop() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Already closed.
        }
    }

    private void run() {
        while (!socket.isClosed()) {
            try (Socket client = socket.accept()) {
                client.setSoTimeout(5000);
                serve(client.getInputStream(), client.getOutputStream());
            } catch (IOException | RuntimeException badRequest) {
                // Drop this client and keep listening.
            }
        }
    }

    private void serve(InputStream in, OutputStream out) throws IOException {
        String request = line(in);
        int length = 0;
        for (String header; !(header = line(in)).isEmpty(); ) {
            int colon = header.indexOf(':');
            if (colon > 0 && header.substring(0, colon).equalsIgnoreCase("Content-Length")) {
                length = Integer.parseInt(header.substring(colon + 1).trim());
            }
        }
        String[] parts = request.split(" ");
        if (parts.length > 1 && parts[1].startsWith("/saves?")) {
            serveSaves(parts[0], parts[1].substring("/saves?".length()), length, in, out);
            return;
        }
        if (request.startsWith("GET / ")) {
            reply(out, "200 OK", page("", false));
            return;
        }
        if (request.startsWith("GET /?pin=")) {
            // The QR code link. Wrong PINs here count against the same limit as the form.
            String given = request.substring("GET /?pin=".length()).split(" ", 2)[0];
            if (wrongPins >= MAX_WRONG_PINS) {
                reply(out, "429 Too Many Requests", page("Locked. Reopen the screen on the TV.", false));
            } else if (!pin.equals(given)) {
                wrongPins++;
                reply(out, "403 Forbidden", page("Wrong PIN", false));
            } else {
                reply(out, "200 OK", page("", true));
            }
            return;
        }
        if (!request.startsWith("POST / ")) {
            reply(out, "404 Not Found", page("Not found", false));
            return;
        }
        if (length < 0 || length > MAX_BODY) {
            reply(out, "413 Payload Too Large", page("Too much data", false));
            return;
        }
        byte[] body = body(in, length);
        Map<String, String> form = parse(new String(body, StandardCharsets.UTF_8));
        if (wrongPins >= MAX_WRONG_PINS) {
            reply(out, "429 Too Many Requests", page("Locked. Reopen the screen on the TV.", false));
        } else if (!pin.equals(form.get("pin"))) {
            wrongPins++;
            reply(out, "403 Forbidden", page("Wrong PIN", false));
        } else {
            int count = receiver.receive(form);
            if (count > 0 && form.containsKey("text")) {
                reply(out, "200 OK", page("Sent. It's on the TV's clipboard.", false));
            } else if (count > 0) reply(out, "200 OK", page("Added to the shelf: " + count, false));
            else reply(out, "400 Bad Request", page("Nothing usable was sent", false));
        }
    }

    /** Save transfer between two copies of the app. The PIN is checked before reading the body. */
    private void serveSaves(String method, String query, int length, InputStream in, OutputStream out)
            throws IOException {
        Map<String, String> args = parse(query);
        if (wrongPins >= MAX_WRONG_PINS) {
            send(out, "429 Too Many Requests", "text/plain", new byte[0]);
            return;
        }
        if (!pin.equals(args.get("pin"))) {
            wrongPins++;
            send(out, "403 Forbidden", "text/plain", new byte[0]);
            return;
        }
        String site = args.get("site");
        if (method.equals("GET") && site == null) {
            // One site per line. Sites can't contain line breaks.
            StringBuilder list = new StringBuilder();
            for (String s : saves.sites()) list.append(s).append('\n');
            send(out, "200 OK", "text/plain", list.toString().getBytes(StandardCharsets.UTF_8));
        } else if (method.equals("GET")) {
            byte[] data = saves.read(site);
            if (data == null) send(out, "404 Not Found", "text/plain", new byte[0]);
            else send(out, "200 OK", "application/json", data);
        } else if (method.equals("POST") && site != null && length >= 0 && length <= MAX_SAVE) {
            boolean stored = saves.receive(site, body(in, length));
            send(out, stored ? "200 OK" : "400 Bad Request", "text/plain", new byte[0]);
        } else {
            send(out, "400 Bad Request", "text/plain", new byte[0]);
        }
    }

    private static byte[] body(InputStream in, int length) throws IOException {
        byte[] body = new byte[length];
        for (int read = 0; read < length; ) {
            int n = in.read(body, read, length - read);
            if (n < 0) throw new IOException("Body cut short");
            read += n;
        }
        return body;
    }

    private static Map<String, String> parse(String encoded) throws IOException {
        Map<String, String> values = new HashMap<>();
        for (String pair : encoded.split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0) {
                values.put(decode(pair.substring(0, equals)), decode(pair.substring(equals + 1)));
            }
        }
        return values;
    }

    private static String decode(String value) throws IOException {
        return URLDecoder.decode(value, "UTF-8");
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0 || bytes.size() > 8192) throw new IOException("Bad header");
            if (c != '\r') bytes.write(c);
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Only fixed text goes into the page, never anything the client sent. */
    private String page(String message, boolean trusted) {
        // Only a client that already proved it knows the PIN gets it filled in.
        String app = trusted
                ? "<p><a id=app>Send my whole shelf from the Shiori app</a></p>"
                + "<script>document.getElementById('app').href='shiori://send?host='"
                + "+encodeURIComponent(location.host)+'&pin=" + pin + "'</script>"
                + "<p>Or add a single link:</p>"
                : "";
        return "<!doctype html><meta charset=utf-8>"
                + "<meta name=viewport content='width=device-width,initial-scale=1'><title>Shiori</title>"
                + "<style>textarea{box-sizing:border-box;width:100%;padding:.8em;border-radius:8px;border:1px solid #3B3049;background:#241C31;color:#F5EEFA}body{background:#17121F;color:#F5EEFA;font-family:sans-serif;max-width:28em;"
                + "margin:auto;padding:1.5em}h1{color:#FF8FB1}input,button{box-sizing:border-box;width:100%;"
                + "font-size:1em;padding:.8em;font-family:inherit;margin:.3em 0;border-radius:8px;border:1px solid #3B3049;display:block;"
                + "background:#241C31;color:#F5EEFA}button{background:#FF8FB1;color:#17121F}a{color:#FF8FB1}</style>"
                + "<h1>栞 Shiori</h1><p>" + message + "</p>" + app
                + "<form method=post action=/>"
                + "<input name=pin placeholder='PIN shown on the TV' inputmode=numeric required"
                + (trusted ? " value=" + pin : "") + ">"
                + "<input name=url placeholder='Web address' required>"
                + "<input name=title placeholder='Title (optional)'>"
                + "<input name=cover placeholder='Cover image address (optional)'>"
                + "<button>Add to TV</button></form>"
                + "<h2>Send text to the TV</h2><form method=post action=/>"
                + "<input name=pin placeholder='PIN shown on the TV' inputmode=numeric required"
                + (trusted ? " value=" + pin : "") + ">"
                + "<textarea name=text rows=5 placeholder='Paste a token or other text' required "
                + "autocapitalize=off autocomplete=off spellcheck=false></textarea>"
                + "<button>Copy to TV clipboard</button></form>";
    }

    private static void reply(OutputStream out, String status, String html) throws IOException {
        send(out, status, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(OutputStream out, String status, String type, byte[] body)
            throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
