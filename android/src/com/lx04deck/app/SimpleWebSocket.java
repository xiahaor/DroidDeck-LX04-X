package com.lx04deck.app;

import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal RFC 6455 WebSocket client with zero third-party dependencies.
 */
public class SimpleWebSocket {

    private static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;
    private static final int READ_TIMEOUT_MS = 45000;

    public interface Listener {
        void onOpen();
        void onMessage(String text);
        void onClose(String reason);
    }

    private final String host;
    private final int port;
    private final String path;
    private final String token;
    private final Listener listener;
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "LX04WS-Send");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running = false;
    private volatile Socket socket;
    private volatile OutputStream out;

    public SimpleWebSocket(String host, int port, String path, Listener listener) {
        this(host, port, path, "", listener);
    }

    public SimpleWebSocket(String host, int port, String path, String token, Listener listener) {
        this.host = host;
        this.port = port;
        this.path = path;
        this.token = token != null ? token.replace("\r", "").replace("\n", "").trim() : "";
        this.listener = listener;
    }

    public void connect() {
        running = true;
        Thread t = new Thread(this::runLoop, "LX04WS");
        t.setDaemon(true);
        t.start();
    }

    public void close() {
        running = false;
        Socket s = socket;
        out = null;
        try {
            if (s != null) s.close();
        } catch (Exception ignored) {
        }
        writer.shutdownNow();
    }

    public void sendText(String text) {
        if (!running || out == null) return;
        final byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        try {
            writer.execute(() -> {
                if (!running) return;
                try {
                    writeFrame(0x81, payload);
                } catch (Exception e) {
                    close();
                }
            });
        } catch (Exception ignored) {
        }
    }

    private synchronized void writeFrame(int firstByte, byte[] payload) throws IOException {
        if (out == null) return;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        buf.write(firstByte);
        int len = payload.length;
        if (len <= 125) {
            buf.write(0x80 | len);
        } else if (len <= 65535) {
            buf.write(0x80 | 126);
            buf.write((len >> 8) & 0xFF);
            buf.write(len & 0xFF);
        } else {
            buf.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) {
                buf.write((int) (((long) len >> (8 * i)) & 0xFF));
            }
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        buf.write(mask);
        for (int i = 0; i < len; i++) {
            buf.write(payload[i] ^ mask[i % 4]);
        }
        out.write(buf.toByteArray());
        out.flush();
    }

    private void runLoop() {
        String closeReason = "已断开";
        try {
            Socket s = new Socket();
            socket = s;
            s.connect(new InetSocketAddress(host, port), 5000);
            s.setTcpNoDelay(true);
            s.setSoTimeout(READ_TIMEOUT_MS);
            out = s.getOutputStream();
            InputStream in = new BufferedInputStream(s.getInputStream());

            byte[] keyBytes = new byte[16];
            random.nextBytes(keyBytes);
            String key = Base64.encodeToString(keyBytes, Base64.NO_WRAP);

            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + (token.isEmpty() ? "" : ("X-DroidDeck-Token: " + token + "\r\n"))
                    + "\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String header = readHttpHeaders(in);
            int lineEnd = header.indexOf("\r\n");
            String statusLine = lineEnd >= 0 ? header.substring(0, lineEnd) : header;
            if (!statusLine.startsWith("HTTP/1.1 101") && !statusLine.startsWith("HTTP/1.0 101")) {
                if (statusLine.contains(" 401")) {
                    throw new IOException("需要配对令牌 (401)");
                }
                if (statusLine.contains(" 403")) {
                    throw new IOException("连接被拒绝 (403)");
                }
                throw new IOException("握手失败");
            }

            listener.onOpen();

            ByteArrayOutputStream frag = new ByteArrayOutputStream();
            while (running) {
                int b0 = in.read();
                if (b0 < 0) break;
                int b1 = in.read();
                if (b1 < 0) break;

                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long payloadLen = b1 & 0x7F;
                if (payloadLen == 126) {
                    byte[] lenBytes = readExact(in, 2);
                    payloadLen = ((lenBytes[0] & 0xFF) << 8) | (lenBytes[1] & 0xFF);
                } else if (payloadLen == 127) {
                    byte[] lenBytes = readExact(in, 8);
                    payloadLen = 0;
                    for (int i = 0; i < 8; i++) {
                        payloadLen = (payloadLen << 8) | (lenBytes[i] & 0xFF);
                    }
                }
                if (payloadLen < 0 || payloadLen > MAX_FRAME_BYTES) {
                    throw new IOException("数据帧过大");
                }

                byte[] maskKey = null;
                if (masked) {
                    maskKey = readExact(in, 4);
                }
                byte[] data = readExact(in, (int) payloadLen);
                if (masked && maskKey != null) {
                    for (int i = 0; i < data.length; i++) {
                        data[i] ^= maskKey[i % 4];
                    }
                }

                if (opcode == 0x8) {
                    closeReason = "服务端关闭连接";
                    break;
                } else if (opcode == 0x9) {
                    writeFrame(0x8A, data);
                } else if (opcode == 0x1 || opcode == 0x0) {
                    if (frag.size() + data.length > MAX_FRAME_BYTES) {
                        throw new IOException("分片消息过大");
                    }
                    frag.write(data);
                    if (fin) {
                        String msg = new String(frag.toByteArray(), StandardCharsets.UTF_8);
                        frag.reset();
                        listener.onMessage(msg);
                    }
                }
            }
        } catch (Exception e) {
            closeReason = e.getMessage() != null ? e.getMessage() : "连接异常";
        } finally {
            running = false;
            Socket s = socket;
            out = null;
            try {
                if (s != null) s.close();
            } catch (Exception ignored) {
            }
            writer.shutdownNow();
            listener.onClose(closeReason);
        }
    }

    private String readHttpHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) throw new EOFException("EOF");
            buf.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = 0;
        }
        return new String(buf.toByteArray(), StandardCharsets.US_ASCII);
    }

    private byte[] readExact(InputStream in, int len) throws IOException {
        byte[] outBytes = new byte[len];
        int offset = 0;
        while (offset < len) {
            int r = in.read(outBytes, offset, len - offset);
            if (r < 0) throw new EOFException("EOF");
            offset += r;
        }
        return outBytes;
    }
}
