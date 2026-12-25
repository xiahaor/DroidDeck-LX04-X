package com.lx04deck.app;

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
 * Broadcasts UDP discovery packet on LAN to find running DroidDeck PC hosts.
 *
 * Sends to every IPv4 interface broadcast address (e.g. 192.168.31.255) in
 * addition to the limited broadcast 255.255.255.255, because some Wi-Fi APs
 * drop limited broadcast but forward subnet-directed broadcast.  Sends a few
 * rounds so a single lost packet does not abort discovery.
 */
public class DiscoveryClient {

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

    private static List<InetAddress> broadcastTargets() {
        Set<String> seen = new HashSet<>();
        List<InetAddress> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                try {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        InetAddress addr = ia.getAddress();
                        if (addr instanceof Inet4Address) {
                            InetAddress bc = ia.getBroadcast();
                            if (bc != null && seen.add(bc.getHostAddress())) out.add(bc);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        try {
            InetAddress limited = InetAddress.getByName("255.255.255.255");
            if (seen.add(limited.getHostAddress())) out.add(limited);
        } catch (Exception ignored) {
        }
        return out;
    }

    public static void discoverAsync(int discoveryPort, Callback callback) {
        Thread t = new Thread(() -> {
            List<HostOffer> result = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            DatagramSocket sock = null;
            try {
                sock = new DatagramSocket();
                sock.setBroadcast(true);
                sock.setSoTimeout(400);
                byte[] req = "DROIDDECK_DISCOVER".getBytes(StandardCharsets.UTF_8);
                List<InetAddress> targets = broadcastTargets();
                if (targets.isEmpty()) {
                    targets.add(InetAddress.getByName("255.255.255.255"));
                }

                long start = System.currentTimeMillis();
                long deadline = start + 2400;
                byte[] buf = new byte[1024];
                int rounds = 0;
                while (System.currentTimeMillis() < deadline) {
                    if (rounds < 3 && (rounds == 0 || System.currentTimeMillis() - start > rounds * 600)) {
                        for (InetAddress target : targets) {
                            try {
                                sock.send(new DatagramPacket(req, req.length, target, discoveryPort));
                            } catch (Exception ignored) {
                            }
                        }
                        rounds++;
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
                            }
                        }
                    } catch (Exception timeout) {
                        // keep waiting until deadline
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (sock != null) sock.close();
            }
            callback.onResult(result);
        }, "LX04Discover");
        t.setDaemon(true);
        t.start();
    }
}
