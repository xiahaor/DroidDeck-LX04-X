package com.lx04deck.app;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.util.Log;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Discovers running DroidDeck PC hosts on the LAN over UDP.
 *
 * Acquires a short-lived WifiManager.MulticastLock during the scan (some
 * MediaTek/Android 8.1 Wi-Fi stacks drop broadcast/discovery traffic after
 * long uptime or reconnects without it), derives broadcast targets from both
 * NetworkInterface and WifiManager DhcpInfo, probes the last-known host via
 * unicast immediately, and falls back to a fast /24 UDP unicast sweep if
 * broadcast yields no replies.
 */
public class DiscoveryClient {

    private static final String TAG = "DroidDeckDiscover";

    public static class HostOffer {
        public final String name;
        public final String host;
        public final int port;

        public HostOffer(String name, String host, int port) {
            this.name = name;
            this.host = host;
            this.port = port;
        }

        @Override
        public String toString() {
            return name + " (" + host + ":" + port + ")";
        }
    }

    public interface Callback {
        void onResult(List<HostOffer> hosts);
    }

    private static final class NetworkInfoSnapshot {
        final List<InetAddress> broadcasts = new ArrayList<>();
        final Set<String> broadcastKeys = new HashSet<>();
        final Set<String> selfIps = new HashSet<>();
        final List<String> slash24Prefixes = new ArrayList<>();
        final Set<String> prefixKeys = new HashSet<>();

        void addBroadcast(InetAddress addr) {
            if (addr == null) return;
            String key = addr.getHostAddress();
            if (key != null && broadcastKeys.add(key)) {
                broadcasts.add(addr);
            }
        }

        void addLocalIp(String ip) {
            if (ip == null || ip.isEmpty() || ip.startsWith("127.")) return;
            selfIps.add(ip);
            int lastDot = ip.lastIndexOf('.');
            if (lastDot > 0) {
                String prefix = ip.substring(0, lastDot + 1);
                if (prefixKeys.add(prefix)) {
                    slash24Prefixes.add(prefix);
                }
            }
        }
    }

    private static String intToIp(int ip) {
        return (ip & 0xFF) + "."
                + ((ip >> 8) & 0xFF) + "."
                + ((ip >> 16) & 0xFF) + "."
                + ((ip >> 24) & 0xFF);
    }

    private static NetworkInfoSnapshot inspectNetworks(Context context) {
        NetworkInfoSnapshot snap = new NetworkInfoSnapshot();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        InetAddress addr = ia.getAddress();
                        if (addr instanceof Inet4Address) {
                            String ip = addr.getHostAddress();
                            snap.addLocalIp(ip);
                            InetAddress bc = ia.getBroadcast();
                            if (bc != null) {
                                snap.addBroadcast(bc);
                            } else if (ip != null && !ip.startsWith("127.")) {
                                int lastDot = ip.lastIndexOf('.');
                                if (lastDot > 0) {
                                    try {
                                        snap.addBroadcast(InetAddress.getByName(ip.substring(0, lastDot + 1) + "255"));
                                    } catch (Exception ignored) {
                                    }
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "NetworkInterface scan failed: " + e.getMessage());
        }

        if (context != null) {
            try {
                WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    DhcpInfo dhcp = wm.getDhcpInfo();
                    if (dhcp != null && dhcp.ipAddress != 0) {
                        snap.addLocalIp(intToIp(dhcp.ipAddress));
                        int mask = dhcp.netmask != 0 ? dhcp.netmask : 0x00FFFFFF;
                        int broadcast = (dhcp.ipAddress & mask) | (~mask);
                        snap.addBroadcast(InetAddress.getByName(intToIp(broadcast)));
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "DhcpInfo read failed: " + e.getMessage());
            }
        }

        try {
            snap.addBroadcast(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
        }
        return snap;
    }

    private static boolean isValidIpv4(String s) {
        if (s == null || s.isEmpty()) return false;
        String[] parts = s.split("\\.");
        if (parts.length != 4) return false;
        try {
            for (String p : parts) {
                int v = Integer.parseInt(p);
                if (v < 0 || v > 255) return false;
            }
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void sendProbe(DatagramSocket sock, byte[] req, InetAddress target, int port) {
        try {
            sock.send(new DatagramPacket(req, req.length, target, port));
        } catch (Exception ignored) {
        }
    }

    private static void sendSlash24UnicastSweep(DatagramSocket sock, byte[] req, NetworkInfoSnapshot snap, int port) {
        int sent = 0;
        long t0 = System.currentTimeMillis();
        for (String prefix : snap.slash24Prefixes) {
            String[] octets = prefix.split("\\.");
            if (octets.length < 3) continue;
            byte a, b, c;
            try {
                a = (byte) Integer.parseInt(octets[0]);
                b = (byte) Integer.parseInt(octets[1]);
                c = (byte) Integer.parseInt(octets[2]);
            } catch (NumberFormatException e) {
                continue;
            }
            byte[] raw = new byte[]{a, b, c, 0};
            for (int host = 1; host <= 254; host++) {
                String ip = prefix + host;
                if (snap.selfIps.contains(ip)) continue;
                try {
                    raw[3] = (byte) host;
                    sock.send(new DatagramPacket(req, req.length, InetAddress.getByAddress(raw), port));
                    sent++;
                } catch (Exception ignored) {
                }
            }
        }
        Log.i(TAG, "unicast /24 fallback sweep sent=" + sent
                + " ms=" + (System.currentTimeMillis() - t0)
                + " prefixes=" + snap.slash24Prefixes);
    }

    public static void discoverAsync(int discoveryPort, Callback callback) {
        discoverAsync(null, discoveryPort, "", false, callback);
    }

    public static void discoverAsync(Context context, int discoveryPort, String lastKnownHost, Callback callback) {
        discoverAsync(context, discoveryPort, lastKnownHost, false, callback);
    }

    public static void discoverAsync(
            Context context, int discoveryPort, String lastKnownHost, boolean stopEarly, Callback callback) {
        final Context appCtx = context != null ? context.getApplicationContext() : null;
        final String hintHost = lastKnownHost != null ? lastKnownHost.trim() : "";
        Thread t = new Thread(() -> {
            List<HostOffer> result = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            WifiManager.MulticastLock mlock = null;
            DatagramSocket sock = null;
            try {
                if (appCtx != null) {
                    try {
                        WifiManager wm = (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE);
                        if (wm != null) {
                            mlock = wm.createMulticastLock("DroidDeckDiscover");
                            mlock.setReferenceCounted(false);
                            mlock.acquire();
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "multicast lock failed: " + e.getMessage());
                    }
                }

                sock = new DatagramSocket();
                sock.setReuseAddress(true);
                sock.setBroadcast(true);
                sock.setSoTimeout(300);
                byte[] req = "DROIDDECK_DISCOVER".getBytes(StandardCharsets.UTF_8);

                NetworkInfoSnapshot snap = inspectNetworks(appCtx);
                InetAddress hintAddr = null;
                if (isValidIpv4(hintHost) && !hintHost.startsWith("127.")) {
                    try {
                        hintAddr = InetAddress.getByName(hintHost);
                    } catch (Exception ignored) {
                    }
                }
                Log.i(TAG, "scan start port=" + discoveryPort
                        + " bcast=" + snap.broadcastKeys
                        + " self=" + snap.selfIps
                        + " hint=" + (hintAddr != null ? hintHost : "-"));

                long start = System.currentTimeMillis();
                long deadline = start + 2400;
                long firstHitAt = 0L;
                boolean sweepDone = false;
                int rounds = 0;
                byte[] buf = new byte[1024];

                while (System.currentTimeMillis() < deadline) {
                    long elapsed = System.currentTimeMillis() - start;
                    if (stopEarly && firstHitAt > 0L && (System.currentTimeMillis() - firstHitAt) >= 450L) {
                        break;
                    }
                    // Always send all broadcast rounds when stopEarly=false so a fast wired host
                    // (e.g. NAS replying in 15ms) never suppresses slower Wi-Fi hosts (e.g. PC waking from DTIM).
                    if (rounds == 0 || (rounds < 3 && elapsed >= rounds * 650L)) {
                        for (InetAddress target : snap.broadcasts) {
                            sendProbe(sock, req, target, discoveryPort);
                        }
                        if (hintAddr != null) {
                            sendProbe(sock, req, hintAddr, discoveryPort);
                        }
                        rounds++;
                        // Home Wi-Fi APs frequently drop broadcast packets between wireless clients
                        // while still forwarding unicast (e.g. wired NAS answers 6/6, Wi-Fi PC 0/6).
                        // On manual scans (stopEarly=false), always run the lightweight /24 unicast
                        // sweep (~4.5 KB) even if one host already replied to broadcast.
                        if (rounds == 2 && !sweepDone && !snap.slash24Prefixes.isEmpty()
                                && (!stopEarly || result.isEmpty())) {
                            sweepDone = true;
                            sendSlash24UnicastSweep(sock, req, snap, discoveryPort);
                            // Guarantee at least 900ms after the sweep completes to collect replies.
                            long minEnd = System.currentTimeMillis() + 900L;
                            if (minEnd > deadline) deadline = minEnd;
                        }
                    }
                    try {
                        DatagramPacket resp = new DatagramPacket(buf, buf.length);
                        sock.receive(resp);
                        String text = new String(resp.getData(), 0, resp.getLength(), StandardCharsets.UTF_8);
                        JSONObject obj = new JSONObject(text);
                        String respType = obj.optString("type");
                        if ("DROIDDECK_OFFER".equals(respType) || "LX04DECK_OFFER".equals(respType)) {
                            String host = obj.optString("host", "").trim();
                            if (host.isEmpty()) host = resp.getAddress().getHostAddress();
                            int port = obj.optInt("port", 18191);
                            if (port < 1 || port > 65535) continue;
                            String name = obj.optString("name", "PC");
                            String key = host + ":" + port;
                            if (seen.add(key)) {
                                result.add(new HostOffer(name, host, port));
                                if (firstHitAt == 0L) firstHitAt = System.currentTimeMillis();
                            }
                        }
                    } catch (Exception timeout) {
                        // keep waiting until deadline
                    }
                }
                Log.i(TAG, "scan done found=" + result.size() + " sweep=" + sweepDone
                        + " ms=" + (System.currentTimeMillis() - start));
            } catch (Exception e) {
                Log.w(TAG, "scan error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            } finally {
                if (sock != null) sock.close();
                if (mlock != null) {
                    try {
                        if (mlock.isHeld()) mlock.release();
                    } catch (Exception ignored) {
                    }
                }
            }
            callback.onResult(result);
        }, "LX04Discover");
        t.setDaemon(true);
        t.start();
    }
}
