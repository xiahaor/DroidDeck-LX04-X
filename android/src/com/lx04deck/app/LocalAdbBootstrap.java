package com.lx04deck.app;

import android.util.Log;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Self-bootstraps /data/local/tmp/droiddeck_helper.sh on userdebug LX04 devices
 * (ro.adb.secure unset/0, adbd running as root on 127.0.0.1:5555) so offline
 * restarts never need a PC to bring the root helper back online.
 */
final class LocalAdbBootstrap {
    private static final String TAG = "DroidDeckBootstrap";
    private static final String LOOPBACK = "127.0.0.1";
    private static final int HELPER_PORT = 18199;
    private static final int ADB_PORT = 5555;

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_WRTE = 0x45545257;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_VERSION = 0x01000000;
    private static final int MAX_DATA = 4096;

    // Fixed command only: no dynamic user input is ever sent to adbd.
    // Trailing sleep keeps adbd's shell session open long enough for setsid to detach cleanly.
    private static final String START_HELPER_CMD =
            "shell:(setsid /data/local/tmp/droiddeck_helper.sh </dev/null >/dev/null 2>&1 &); sleep 0.4; echo OK\0";

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static volatile long lastAttemptMs = 0L;

    private LocalAdbBootstrap() {
    }

    static boolean isHelperAlive() {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress(LOOPBACK, HELPER_PORT), 350);
            return true;
        } catch (IOException ignored) {
            return false;
        } finally {
            closeQuietly(s);
        }
    }

    static void ensureAsync(boolean force) {
        new Thread(() -> ensureBlocking(force), "DDHelperBootstrap").start();
    }

    static boolean ensureBlocking(boolean force) {
        if (isHelperAlive()) return true;
        long now = System.currentTimeMillis();
        if (!force && now - lastAttemptMs < 4000L) return false;
        if (!RUNNING.compareAndSet(false, true)) {
            // Wait briefly for the in-flight bootstrap to finish
            for (int i = 0; i < 10; i++) {
                sleepQuietly(200);
                if (isHelperAlive()) return true;
            }
            return false;
        }
        lastAttemptMs = now;
        try {
            if (isHelperAlive()) return true;
            boolean sent = sendStartViaLocalAdb();
            if (!sent) return false;
            for (int i = 0; i < 8; i++) {
                sleepQuietly(250);
                if (isHelperAlive()) {
                    Log.i(TAG, "helper self-bootstrapped via 127.0.0.1:" + ADB_PORT);
                    return true;
                }
            }
            Log.w(TAG, "helper command sent but port " + HELPER_PORT + " did not come up");
            return false;
        } finally {
            RUNNING.set(false);
        }
    }

    private static boolean sendStartViaLocalAdb() {
        Socket sock = null;
        try {
            sock = new Socket();
            sock.connect(new InetSocketAddress(LOOPBACK, ADB_PORT), 1500);
            sock.setSoTimeout(3000);
            OutputStream out = sock.getOutputStream();
            InputStream in = sock.getInputStream();

            writePacket(out, A_CNXN, A_VERSION, MAX_DATA, "host::\0".getBytes(StandardCharsets.UTF_8));
            Packet cnxn = readPacket(in);
            if (cnxn.command == A_AUTH) {
                Log.w(TAG, "local adbd requires auth (ro.adb.secure=1), cannot self-bootstrap");
                return false;
            }
            if (cnxn.command != A_CNXN) {
                Log.w(TAG, "unexpected ADB handshake cmd=0x" + Integer.toHexString(cnxn.command));
                return false;
            }

            writePacket(out, A_OPEN, 1, 0, START_HELPER_CMD.getBytes(StandardCharsets.UTF_8));
            // Wait for adbd to finish spawning the detached shell (A_CLSE) or short deadline
            long deadline = System.currentTimeMillis() + 1800L;
            StringBuilder reply = new StringBuilder();
            while (System.currentTimeMillis() < deadline) {
                Packet p = readPacket(in);
                if (p.command == A_CLSE) break;
                if (p.command == A_WRTE) {
                    if (p.data.length > 0 && reply.length() < 256) {
                        reply.append(new String(p.data, StandardCharsets.UTF_8));
                    }
                    writePacket(out, A_OKAY, 1, p.arg0, new byte[0]);
                } else if (p.command == A_OKAY) {
                    // Remote shell opened; wait until adbd sends A_CLSE (command returned)
                    continue;
                }
            }
            if (reply.length() > 0) {
                Log.i(TAG, "adbd reply: " + reply.toString().trim());
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "local ADB bootstrap failed: " + e.getMessage());
            return false;
        } finally {
            closeQuietly(sock);
        }
    }

    private static final class Packet {
        final int command;
        final int arg0;
        final int arg1;
        final byte[] data;

        Packet(int command, int arg0, int arg1, byte[] data) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.data = data;
        }
    }

    private static void writePacket(OutputStream out, int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int sum = 0;
        for (byte b : data) sum += (b & 0xFF);
        ByteBuffer hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        hdr.putInt(cmd);
        hdr.putInt(arg0);
        hdr.putInt(arg1);
        hdr.putInt(data.length);
        hdr.putInt(sum);
        hdr.putInt(cmd ^ 0xFFFFFFFF);
        out.write(hdr.array());
        if (data.length > 0) out.write(data);
        out.flush();
    }

    private static Packet readPacket(InputStream in) throws IOException {
        byte[] hdrBytes = readExact(in, 24);
        ByteBuffer hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = hdr.getInt();
        int arg0 = hdr.getInt();
        int arg1 = hdr.getInt();
        int len = hdr.getInt();
        hdr.getInt(); // checksum
        int magic = hdr.getInt();
        if ((cmd ^ 0xFFFFFFFF) != magic) {
            throw new IOException("invalid ADB packet magic");
        }
        if (len < 0 || len > 1024 * 1024) {
            throw new IOException("invalid ADB payload length: " + len);
        }
        byte[] data = len > 0 ? readExact(in, len) : new byte[0];
        return new Packet(cmd, arg0, arg1, data);
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int r = in.read(buf, off, len - off);
            if (r < 0) throw new EOFException("EOF");
            off += r;
        }
        return buf;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }
}
