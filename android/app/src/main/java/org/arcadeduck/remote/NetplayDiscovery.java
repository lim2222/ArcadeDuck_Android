// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * UDP broadcast discovery for netplay. The host answers probes on the fixed port while it is
 * hosting, so the guest can fill in the address and pairing code without typing them.
 */
public final class NetplayDiscovery {
    private static final String TAG = "NetplayDiscovery";

    /** UDP port, the same number as the TCP control port. */
    public static final int UDP_PORT = NetplayPeer.DEFAULT_PORT;
    private static final byte[] MAGIC = {'A', 'D', 'U', 'C', 'K', 'N', 'P', '1'};
    private static final int MAX_PACKET = 256;

    /** One hosting device, as reported by its probe reply. */
    public static final class HostInfo {
        public final String address;
        public final int port;
        public final String code;
        public final String game;

        HostInfo(String address, int port, String code, String game) {
            this.address = address;
            this.port = port;
            this.code = code;
            this.game = game;
        }

        public String displayName() {
            return address + " \u00B7 " + game;
        }
    }

    private NetplayDiscovery() {}

    static byte[] encodeProbe() {
        return MAGIC;
    }

    static boolean isProbe(byte[] data, int length) {
        if (length < MAGIC.length)
            return false;
        for (int i = 0; i < MAGIC.length; i++) {
            if (data[i] != MAGIC[i])
                return false;
        }
        return true;
    }

    static byte[] encodeReply(int port, String code, String game) {
        final byte[] codeBytes = code.getBytes(StandardCharsets.UTF_8);
        final byte[] gameBytes = game.getBytes(StandardCharsets.UTF_8);
        final ByteBuffer buffer =
            ByteBuffer.allocate(MAGIC.length + 2 + 1 + codeBytes.length + 1 + gameBytes.length);
        buffer.put(MAGIC);
        buffer.putShort((short) port);
        buffer.put((byte) codeBytes.length);
        buffer.put(codeBytes);
        buffer.put((byte) gameBytes.length);
        buffer.put(gameBytes);
        return buffer.array();
    }

    /** Parses a reply, or returns null when the packet is not one. */
    static HostInfo decodeReply(String address, byte[] data, int length) {
        if (length < MAGIC.length + 3 || !isProbe(data, length))
            return null;

        try {
            final ByteBuffer buffer = ByteBuffer.wrap(data, 0, length);
            buffer.position(MAGIC.length);
            final int port = buffer.getShort() & 0xFFFF;
            final int codeLength = buffer.get() & 0xFF;
            if (codeLength > buffer.remaining())
                return null;
            final byte[] code = new byte[codeLength];
            buffer.get(code);
            final int gameLength = buffer.get() & 0xFF;
            if (gameLength > buffer.remaining())
                return null;
            final byte[] game = new byte[gameLength];
            buffer.get(game);
            return new HostInfo(address, port, new String(code, StandardCharsets.UTF_8),
                                new String(game, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Broadcasts a probe and collects the answers for the given time. Blocking: call it off
     * the UI thread.
     */
    public static List<HostInfo> probe(int timeoutMs) {
        final List<HostInfo> hosts = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);

            final Set<InetAddress> broadcasts = new HashSet<>();
            broadcasts.add(InetAddress.getByName("255.255.255.255"));
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!network.isUp() || network.isLoopback())
                    continue;
                for (InterfaceAddress address : network.getInterfaceAddresses()) {
                    final InetAddress broadcast = address.getBroadcast();
                    if (broadcast != null)
                        broadcasts.add(broadcast);
                }
            }
            final byte[] probe = encodeProbe();
            for (InetAddress broadcast : broadcasts) {
                socket.send(new DatagramPacket(probe, probe.length, broadcast, UDP_PORT));
            }

            socket.setSoTimeout(timeoutMs);
            final byte[] buffer = new byte[MAX_PACKET];
            final long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                final DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (IOException e) {
                    break; // timeout
                }
                final String address = packet.getAddress().getHostAddress();
                final HostInfo host = decodeReply(address, packet.getData(), packet.getLength());
                if (host != null && seen.add(address + ":" + host.port))
                    hosts.add(host);
            }
        } catch (IOException e) {
            Log.w(TAG, "Discovery probe failed", e);
        } finally {
            if (socket != null)
                socket.close();
        }
        return hosts;
    }
}
