package jp.kazuki.streamcast;

import android.util.Log;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Minimal one-request-per-connection HTTP server (no external deps).
 *
 * Endpoints:
 *   GET  /ping   -> {"ok":true,"app":"streamcast","version":"1.0"}
 *   POST /play   -> JSON body, see MainActivity.handlePlay
 *   POST /stop   -> stop playback
 *   GET  /status -> playback status JSON
 * CORS preflight (OPTIONS) is answered so a Chrome extension can call us.
 */
public class CastServer {

    public interface Handler {
        /** Returns a JSON string to send back with HTTP 200. */
        String onPlayRequest(JSONObject body, int session) throws Exception;
        String onStopRequest(int session) throws Exception;
        String onStatusRequest() throws Exception;
    }

    private static final String TAG = "StreamCast";
    public static final int PORT = 8765;

    private final Handler handler;
    private ServerSocket serverSocket;
    private Thread thread;
    private volatile boolean running;
    // Incremented on every start/stop so requests accepted by a previous
    // server session can be told apart from the current one.
    private volatile int session;

    public CastServer(Handler handler) {
        this.handler = handler;
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        final int mySession = ++session;
        thread = new Thread(() -> serveLoop(mySession), "cast-server");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        session++; // invalidate requests from the session being stopped
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        serverSocket = null;
        thread = null;
    }

        /** True while the given session is the live one. */
    public boolean isCurrentSession(int s) {
        return running && s == session;
    }

    private void serveLoop(int mySession) {
        ServerSocket socket = null;
        try {
            // A rapid stop/start can race the previous session's socket:
            // it may still hold the port briefly before its session check
            // closes it. Retry the bind while this session is current.
            for (int attempt = 0; ; attempt++) {
                socket = new ServerSocket();
                socket.setReuseAddress(true);
                try {
                    socket.bind(new java.net.InetSocketAddress(PORT));
                    break;
                } catch (java.net.BindException e) {
                    socket.close();
                    socket = null;
                    if (!isCurrentSession(mySession) || attempt >= 50) throw e;
                    Thread.sleep(100);
                }
            }
            synchronized (this) {
                if (!running || mySession != session) {
                    socket.close();
                    return;
                }
                serverSocket = socket;
            }
            Log.i(TAG, "Listening on port " + PORT);
            while (running && mySession == session) {
                Socket conn = socket.accept();
                Thread t = new Thread(() -> handle(conn, mySession), "cast-conn");
                t.setDaemon(true);
                t.start();
            }
        } catch (IOException e) {
            if (isCurrentSession(mySession)) Log.e(TAG, "Server error", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                if (socket != null) socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void handle(Socket socket, int mySession) {
        try (Socket s = socket) {
            s.setSoTimeout(10000);
            InputStream in = s.getInputStream();

            // Read header block as raw bytes (body may be UTF-8 JSON, and
            // Content-Length counts bytes, not chars).
            java.io.ByteArrayOutputStream headerBuf = new java.io.ByteArrayOutputStream();
            int matched = 0;
            int b;
            while ((b = in.read()) >= 0) {
                headerBuf.write(b);
                if (b == "\r\n\r\n".charAt(matched)) {
                    matched++;
                    if (matched == 4) break;
                } else {
                    matched = (b == '\r') ? 1 : 0;
                }
                if (headerBuf.size() > 65536) return;
            }
            String headerText = new String(headerBuf.toByteArray(), StandardCharsets.ISO_8859_1);
            String[] headerLines = headerText.split("\r\n");
            if (headerLines.length == 0) return;
            String[] parts = headerLines[0].split(" ");
            if (parts.length < 2) {
                respond(s, 400, "{\"ok\":false,\"error\":\"bad request\"}");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String path = parts[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);

            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < headerLines.length; i++) {
                int colon = headerLines[i].indexOf(':');
                if (colon > 0) {
                    headers.put(headerLines[i].substring(0, colon).trim().toLowerCase(Locale.US),
                            headerLines[i].substring(colon + 1).trim());
                }
            }

            String body = "";
            String lenHeader = headers.get("content-length");
            if (lenHeader != null) {
                int len = Integer.parseInt(lenHeader);
                if (len > 0 && len <= 1024 * 1024) {
                    byte[] buf = new byte[len];
                    int read = 0;
                    while (read < len) {
                        int n = in.read(buf, read, len - read);
                        if (n < 0) break;
                        read += n;
                    }
                    body = new String(buf, 0, read, StandardCharsets.UTF_8);
                }
            }

            if ("OPTIONS".equals(method)) {
                respond(s, 204, "");
                return;
            }

            try {
                switch (path) {
                    case "/ping":
                        respond(s, 200, "{\"ok\":true,\"app\":\"streamcast\",\"version\":\"1.0\"}");
                        break;
                    case "/play":
                        if (!"POST".equals(method)) {
                            respond(s, 405, "{\"ok\":false,\"error\":\"POST only\"}");
                        } else {
                            JSONObject json = body.isEmpty() ? new JSONObject() : new JSONObject(body);
                            respond(s, 200, handler.onPlayRequest(json, mySession));
                        }
                        break;
                    case "/stop":
                        respond(s, 200, handler.onStopRequest(mySession));
                        break;
                    case "/status":
                        respond(s, 200, handler.onStatusRequest());
                        break;
                    default:
                        respond(s, 404, "{\"ok\":false,\"error\":\"not found\"}");
                }
            } catch (Exception e) {
                Log.e(TAG, "Handler error", e);
                String msg = e.getMessage() == null ? "error" : e.getMessage().replace("\"", "'");
                respond(s, 500, "{\"ok\":false,\"error\":\"" + msg + "\"}");
            }
        } catch (Exception e) {
            Log.w(TAG, "Connection error: " + e.getMessage());
        }
    }

    private void respond(Socket socket, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String status;
        switch (code) {
            case 200: status = "200 OK"; break;
            case 204: status = "204 No Content"; break;
            case 400: status = "400 Bad Request"; break;
            case 404: status = "404 Not Found"; break;
            case 405: status = "405 Method Not Allowed"; break;
            default: status = code + " Error";
        }
        String head = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }
}
