package com.goomero.cleartv.tv;

import android.util.Base64;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Lightweight RFC 6455 TLS WebSocket client for Twitch IRC (wss://irc-ws.chat.twitch.tv:443).
 * Supports anonymous read-only mode (justinfan...) when signed out and authenticated mode when signed in.
 * Zero external libraries; never logs OAuth tokens.
 */
public final class TwitchChatClient {
    private static final String TAG = "CTV.TwitchChat";
    private static final String HOST = "irc-ws.chat.twitch.tv";
    private static final int PORT = 443;
    private static final SecureRandom RNG = new SecureRandom();

    public interface Listener {
        void onConnected(String channel, boolean authenticated);
        void onMessage(TwitchIrc.ChatMessage message);
        void onStatus(String status);
        void onRoomId(String roomId);
    }

    private final String channel;
    private final String oauthToken;
    private final String login;
    private final Listener listener;
    private final Object sendLock = new Object();

    private volatile boolean running;
    private volatile Socket socket;
    private volatile OutputStream out;
    private Thread thread;

    public TwitchChatClient(String channel, String oauthToken, String login, Listener listener) {
        this.channel = channel == null ? "" : channel.toLowerCase(Locale.ROOT).trim();
        this.oauthToken = oauthToken == null ? "" : oauthToken.trim();
        this.login = login == null ? "" : login.toLowerCase(Locale.ROOT).trim();
        this.listener = listener;
    }

    public boolean isAuthenticated() {
        return !oauthToken.isEmpty() && !login.isEmpty();
    }

    public void start() {
        if (running || channel.isEmpty()) return;
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                runLoop();
            }
        }, "ctv-twitch-chat-" + channel);
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        Socket s = socket;
        socket = null;
        out = null;
        if (s != null) {
            // Closing a TLS socket writes a close_notify record, which is network I/O. Doing it on the
            // main thread throws NetworkOnMainThreadException (a RuntimeException), which crashed
            // PlayerActivity when Live Chat was hidden. Always close on a background thread.
            final Socket toClose = s;
            Thread closer = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        toClose.close();
                    } catch (Exception ignored) {
                    }
                }
            }, "ctv-twitch-chat-close");
            closer.setDaemon(true);
            closer.start();
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    /** Sends a chat message when authenticated; returns false when signed out or disconnected. */
    public boolean sendMessage(final String text) {
        if (!isAuthenticated() || text == null) return false;
        final String clean = text.replace('\r', ' ').replace('\n', ' ').trim();
        if (clean.isEmpty()) return false;
        final OutputStream os = out;
        if (os == null) return false;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    sendTextFrame(os, "PRIVMSG #" + channel + " :" + clean + "\r\n");
                } catch (IOException e) {
                    Log.w(TAG, "send failed: " + e.getMessage());
                }
            }
        }, "ctv-twitch-chat-tx").start();
        return true;
    }

    private void runLoop() {
        int attempt = 0;
        while (running && attempt < 3) {
            attempt++;
            try {
                if (listener != null) listener.onStatus(attempt == 1 ? "Connecting to chat…" : "Reconnecting…");
                connectAndRead();
            } catch (IOException e) {
                if (running) Log.w(TAG, "chat #" + channel + " io: " + e.getMessage());
            }
            if (!running) break;
            try {
                Thread.sleep(2000L * attempt);
            } catch (InterruptedException e) {
                break;
            }
        }
        if (running && listener != null) listener.onStatus("Chat disconnected");
    }

    private void connectAndRead() throws IOException {
        SSLSocket ssl = (SSLSocket) SSLSocketFactory.getDefault().createSocket(HOST, PORT);
        ssl.setSoTimeout(0);
        ssl.startHandshake();
        socket = ssl;

        InputStream in = new BufferedInputStream(ssl.getInputStream(), 8192);
        OutputStream os = ssl.getOutputStream();
        out = os;

        byte[] keyBytes = new byte[16];
        RNG.nextBytes(keyBytes);
        String wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
        String req = "GET / HTTP/1.1\r\n"
                + "Host: " + HOST + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "User-Agent: " + Http.DESKTOP_UA + "\r\n\r\n";
        os.write(req.getBytes(StandardCharsets.US_ASCII));
        os.flush();

        // Read HTTP 101 response headers
        String statusLine = readAsciiLine(in);
        if (statusLine == null || !statusLine.contains("101")) {
            throw new IOException("WebSocket upgrade failed: " + statusLine);
        }
        String hdr;
        while ((hdr = readAsciiLine(in)) != null && !hdr.isEmpty()) {
            // drain headers
        }

        // Authenticate and join channel
        sendTextFrame(os, "CAP REQ :twitch.tv/tags twitch.tv/commands\r\n");
        if (isAuthenticated()) {
            sendTextFrame(os, "PASS oauth:" + oauthToken + "\r\n");
            sendTextFrame(os, "NICK " + login + "\r\n");
        } else {
            int rand = 10000 + RNG.nextInt(89999);
            sendTextFrame(os, "NICK justinfan" + rand + "\r\n");
        }
        sendTextFrame(os, "JOIN #" + channel + "\r\n");
        Log.i(TAG, "connected to #" + channel + " (auth=" + isAuthenticated() + ")");
        if (listener != null) listener.onConnected(channel, isAuthenticated());

        while (running) {
            int b0 = in.read();
            if (b0 < 0) break;
            int b1 = in.read();
            if (b1 < 0) break;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                int hi = in.read(), lo = in.read();
                if (hi < 0 || lo < 0) break;
                len = ((hi & 0xFF) << 8) | (lo & 0xFF);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    int x = in.read();
                    if (x < 0) return;
                    len = (len << 8) | (x & 0xFF);
                }
            }
            if (len > 1024 * 1024) throw new IOException("Oversized WS frame: " + len);
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                readFully(in, mask);
            }
            byte[] payload = new byte[(int) len];
            readFully(in, payload);
            if (mask != null) {
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            }

            if (opcode == 0x8) { // Close
                break;
            } else if (opcode == 0x9) { // WS Ping -> Pong
                sendControlFrame(os, 0xA, payload);
            } else if (opcode == 0x1) { // Text
                String frameText = new String(payload, StandardCharsets.UTF_8);
                for (String line : frameText.split("\r?\n")) {
                    if (line.isEmpty()) continue;
                    String pong = TwitchIrc.pongFor(line);
                    if (pong != null) {
                        sendTextFrame(os, pong + "\r\n");
                        continue;
                    }
                    String room = TwitchIrc.parseRoomId(line);
                    if (!room.isEmpty() && listener != null) listener.onRoomId(room);
                    TwitchIrc.ChatMessage msg = TwitchIrc.parsePrivmsg(line);
                    if (msg != null && listener != null) {
                        listener.onMessage(msg);
                    }
                }
            }
        }
    }

    private void sendTextFrame(OutputStream os, String text) throws IOException {
        sendFrame(os, 0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    private void sendControlFrame(OutputStream os, int opcode, byte[] payload) throws IOException {
        sendFrame(os, opcode, payload);
    }

    private void sendFrame(OutputStream os, int opcode, byte[] payload) throws IOException {
        synchronized (sendLock) {
            byte[] mask = new byte[4];
            RNG.nextBytes(mask);
            ByteArrayOutputStream buf = new ByteArrayOutputStream(payload.length + 14);
            buf.write(0x80 | (opcode & 0x0F));
            int n = payload.length;
            if (n < 126) {
                buf.write(0x80 | n);
            } else if (n <= 0xFFFF) {
                buf.write(0x80 | 126);
                buf.write((n >> 8) & 0xFF);
                buf.write(n & 0xFF);
            } else {
                buf.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) buf.write((int) ((n >> (i * 8)) & 0xFF));
            }
            buf.write(mask);
            for (int i = 0; i < n; i++) buf.write(payload[i] ^ mask[i & 3]);
            os.write(buf.toByteArray());
            os.flush();
        }
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b < 0 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new IOException("EOF");
            off += n;
        }
    }
}
