// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import android.util.Log;

import org.arcadeduck.NativeBridge;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Lockstep netplay peer. One host and one client exchange pad packets over TCP, one per
 * emulated frame, and compare periodic state CRCs.
 *
 * <p>Join syncs before boot: the host sends its NVRAM components first, the client installs
 * them, then boots the same game, and only then the host hands its save state over at a frame
 * boundary. Loading a state into a machine that was booted with the host's NVRAM avoids the
 * persistent-device mismatch that makes the restore fail.
 */
public final class NetplayPeer {
    public static final int DEFAULT_PORT = 38435;

    public interface Listener {
        void onNetplayStatus(String message);

        void onNetplayStopped();
    }

    /** Starts the client's game; completion is reported with {@link #notifyGameBooted}. */
    public interface GameLauncher {
        /**
         * Requests that the game named by the host is started. Returns false when it cannot be
         * started at all; otherwise the activity later calls {@link #notifyGameBooted}.
         */
        boolean launchGame(String gameId);
    }

    private static final String TAG = "NetplayPeer";
    private static final int VERSION = 2;
    private static final int PACKET_SIZE = 2 * (4 + 6 * 4);

    private ServerSocket mServer;
    private Socket mSocket;
    private BufferedWriter mWriter;
    private BufferedReader mReader;
    private Thread mAcceptThread;
    private Thread mReadThread;
    private Thread mSendThread;
    private Thread mDiscoveryThread;
    private volatile boolean mDiscoveryRunning;
    private DatagramSocket mDiscoverySocket;
    private volatile boolean mRunning;
    private volatile boolean mReleasePending;
    private volatile CountDownLatch mBootLatch;
    private volatile boolean mBootOk;
    private Listener mListener;
    private String mPairingCode;
    private File mStateFile;
    private int mInputDelayOverride = -1;
    private final ByteBuffer mInPacket = ByteBuffer.allocateDirect(PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer mOutPacket = ByteBuffer.allocateDirect(PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final int[] mCrc = new int[2];

    public String getPairingCode() {
        return mPairingCode;
    }

    /** Forces the input delay, for testing; -1 (the default) derives it from the round trip. */
    public void setInputDelayOverride(int frames) {
        mInputDelayOverride = frames;
    }

    /** Frames of input delay that absorb a round trip of rttMs without stalling frames. */
    private static int computeInputDelay(long rttMs) {
        if (rttMs < 20)
            return 0;
        int delay = (int) ((rttMs + 8) / 17);
        if (rttMs >= 50)
            delay++;
        return Math.min(delay, 20);
    }

    public boolean isRunning() {
        return mRunning;
    }

    public void startHost(File stateFile, Listener listener) {
        startHost(stateFile, null, listener);
    }

    /** code may be null for a random pairing code (automation passes a fixed one). */
    public void startHost(File stateFile, String code, Listener listener) {
        stop();
        mListener = listener;
        mStateFile = stateFile;
        mPairingCode = (code != null && !code.isEmpty()) ? code :
            String.format(Locale.ROOT, "%06d", new SecureRandom().nextInt(1000000));
        mRunning = true;
        mAcceptThread = new Thread(this::acceptLoop, "NetplayAccept");
        mAcceptThread.start();
        startDiscovery();
        Log.i(TAG, "Hosting on port " + DEFAULT_PORT + ", pairing code " + mPairingCode);
        listener.onNetplayStatus("LAN Play host: port " + DEFAULT_PORT + ", code " + mPairingCode + "\nIP " +
                                 getLocalAddresses());
    }

    public void join(String host, int port, String code, String gameId, File stateFile, Listener listener,
                     GameLauncher launcher) {
        stop();
        mListener = listener;
        mStateFile = stateFile;
        mRunning = true;
        new Thread(() -> joinLoop(host, port, code, gameId, launcher), "NetplayJoin").start();
        listener.onNetplayStatus("Connecting to " + host + ":" + port + "...");
    }

    /** Reports the result of the game launch requested by {@link GameLauncher#launchGame}. */
    public void notifyGameBooted(boolean ok) {
        mBootOk = ok;
        final CountDownLatch latch = mBootLatch;
        if (latch != null)
            latch.countDown();
    }

    /** IPv4 addresses of this device, so the host can tell the other player where to connect. */
    public static String getLocalAddresses() {
        final StringBuilder addresses = new StringBuilder();
        try {
            for (java.net.NetworkInterface network : java.util.Collections.list(
                     java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!network.isUp() || network.isLoopback())
                    continue;
                for (java.net.InetAddress address : java.util.Collections.list(network.getInetAddresses())) {
                    if (!(address instanceof java.net.Inet4Address) || address.isLoopbackAddress())
                        continue;
                    if (addresses.length() > 0)
                        addresses.append(", ");
                    addresses.append(address.getHostAddress());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not enumerate addresses", e);
        }
        return addresses.length() > 0 ? addresses.toString() : "127.0.0.1";
    }

    private void acceptLoop() {
        try {
            mServer = new ServerSocket(DEFAULT_PORT);
            final Socket socket = mServer.accept();
            socket.setTcpNoDelay(true);
            setupStreams(socket);

            final JSONObject hello = readMessage();
            if (hello == null || !"hello".equals(hello.optString("t")) ||
                !mPairingCode.equals(hello.optString("code"))) {
                sendMessage(new JSONObject().put("t", "bye").put("reason", "wrong pairing code"));
                stop();
                return;
            }

            final String hostGame = NativeBridge.getRunningGameId();
            final String clientGame = hello.optString("game", "");
            if (hostGame == null || hostGame.isEmpty() || !hostGame.equalsIgnoreCase(clientGame)) {
                sendMessage(new JSONObject().put("t", "bye")
                                .put("reason", "the host runs " + hostGame + ", you selected " + clientGame));
                stop();
                return;
            }

            sendMessage(new JSONObject().put("t", "accept").put("v", VERSION).put("game", hostGame));

            // NVRAM first: the client installs it and boots with it, so the state restore finds
            // the same persistent devices in memory.
            sendNVRAM(hostGame);

            final JSONObject nvramAck = readMessageAnsweringPings();
            if (nvramAck == null || !"nvram-ok".equals(nvramAck.optString("t"))) {
                Log.e(TAG, "client did not install the NVRAM");
                stop();
                return;
            }

            final JSONObject booted = readMessageAnsweringPings();
            if (booted == null || !"booted".equals(booted.optString("t"))) {
                Log.e(TAG, "client game did not boot");
                stop();
                return;
            }

            // The client measured the round trip; both machines must use the same delay.
            final int inputDelay = booted.optInt("d", 0);
            NativeBridge.netplaySetInputDelay(inputDelay);

            // Capture the state at a frame boundary and hold the machine until the client has
            // loaded it (the first received packet releases the hold).
            NativeBridge.netplayStart(1);
            mReleasePending = true;
            NativeBridge.netplayRequestStateSave(mStateFile.getAbsolutePath());
            for (int i = 0; i < 3000 && !NativeBridge.netplayIsStateSaveComplete(); i++)
                Thread.sleep(10);
            if (!NativeBridge.netplayIsStateSaveComplete()) {
                Log.e(TAG, "state capture timed out");
                stop();
                return;
            }

            final byte[] state = Files.readAllBytes(mStateFile.toPath());
            sendMessage(new JSONObject().put("t", "state")
                            .put("data", Base64.getEncoder().encodeToString(state)));
            Log.i(TAG, "State sent: " + state.length + " bytes");

            startIoThreads();
        } catch (Exception e) {
            Log.w(TAG, "accept failed", e);
            stop();
        }
    }

    private void sendNVRAM(String gameId) throws Exception {
        final File nvramDir = new File(mStateFile.getParentFile(), "netplay-nvram");
        if (nvramDir.exists() || nvramDir.mkdirs()) {
            final File[] oldFiles = nvramDir.listFiles();
            if (oldFiles != null) {
                for (File file : oldFiles)
                    file.delete();
            }
            if (NativeBridge.netplayDumpNVRAM(nvramDir.getAbsolutePath(), "nvram")) {
                final File[] files = nvramDir.listFiles();
                if (files != null) {
                    for (File file : files) {
                        final String name = file.getName();
                        if (!name.startsWith("nvram.") || !name.endsWith(".bin"))
                            continue;
                        final String id = name.substring("nvram.".length(), name.length() - ".bin".length());
                        final byte[] data = Files.readAllBytes(file.toPath());
                        sendMessage(new JSONObject().put("t", "nvram").put("id", id)
                                        .put("data", Base64.getEncoder().encodeToString(data)));
                        Log.i(TAG, "NVRAM sent: " + id + " (" + data.length + " bytes)");
                    }
                }
            }
        }
        sendMessage(new JSONObject().put("t", "nvram-done"));
    }

    private void joinLoop(String host, int port, String code, String gameId, GameLauncher launcher) {
        try {
            final Socket socket = new Socket(host, port);
            socket.setTcpNoDelay(true);
            setupStreams(socket);

            sendMessage(new JSONObject().put("t", "hello").put("v", VERSION).put("code", code).put("game", gameId));

            final JSONObject response = readMessage();
            if (response == null || !"accept".equals(response.optString("t"))) {
                final String reason = (response != null) ? response.optString("reason") : "no answer";
                mListener.onNetplayStatus("LAN Play refused: " + reason);
                stop();
                return;
            }

            final String hostGame = response.optString("game", gameId);

            // The host sends its NVRAM components before the game starts, so the client boots
            // with the same persistent devices.
            mListener.onNetplayStatus("Downloading NVRAM from the host... the game will start automatically");
            for (;;) {
                final JSONObject message = readMessage();
                if (message == null) {
                    mListener.onNetplayStatus("LAN Play: connection lost while syncing");
                    stop();
                    return;
                }
                if ("nvram".equals(message.optString("t"))) {
                    final byte[] data = Base64.getDecoder().decode(message.optString("data", ""));
                    final ByteBuffer buffer = ByteBuffer.allocateDirect(data.length).order(ByteOrder.LITTLE_ENDIAN);
                    buffer.put(data);
                    final boolean ok = NativeBridge.netplayInstallNVRAM(hostGame, message.optString("id"), buffer);
                    Log.i(TAG, "NVRAM " + message.optString("id") + " installed=" + ok + " (" + data.length +
                                   " bytes)");
                } else if ("nvram-done".equals(message.optString("t"))) {
                    break;
                }
            }
            sendMessage(new JSONObject().put("t", "nvram-ok"));

            // Measure the round trip once the link is warm (the first message after connecting
            // often pays a WiFi wake-up); the delay both machines use must cover it. A few
            // probes, taking the minimum, ignore scheduling spikes.
            long rttMs = Long.MAX_VALUE;
            for (int i = 0; i < 3; i++) {
                final long probeStart = android.os.SystemClock.elapsedRealtime();
                sendMessage(new JSONObject().put("t", "ping").put("s", i));
                final JSONObject pong = readMessage();
                if (pong == null || !"pong".equals(pong.optString("t")))
                    break;
                rttMs = Math.min(rttMs, android.os.SystemClock.elapsedRealtime() - probeStart);
            }
            if (rttMs == Long.MAX_VALUE)
                rttMs = 0;
            final int inputDelay = (mInputDelayOverride >= 0) ? mInputDelayOverride : computeInputDelay(rttMs);
            Log.i(TAG, "Round trip " + rttMs + " ms, input delay " + inputDelay + " frames");

            // Boot the game with the host's NVRAM in place, then announce it.
            mListener.onNetplayStatus("NVRAM ready, starting the game...");
            mBootLatch = new CountDownLatch(1);
            mBootOk = false;
            if (!launcher.launchGame(hostGame)) {
                sendMessage(new JSONObject().put("t", "bye").put("reason", "the game could not be started"));
                mListener.onNetplayStatus("LAN Play: the game could not be started");
                stop();
                return;
            }
            if (!mBootLatch.await(180, TimeUnit.SECONDS) || !mBootOk) {
                sendMessage(new JSONObject().put("t", "bye").put("reason", "the game did not start"));
                mListener.onNetplayStatus("LAN Play: the game did not start");
                stop();
                return;
            }
            sendMessage(new JSONObject().put("t", "booted").put("d", inputDelay));
            NativeBridge.netplaySetInputDelay(inputDelay);

            mListener.onNetplayStatus("Downloading the host's save state...");
            final JSONObject stateMessage = readMessage();
            if (stateMessage == null || !"state".equals(stateMessage.optString("t"))) {
                mListener.onNetplayStatus("LAN Play: no state received");
                stop();
                return;
            }

            final byte[] state = Base64.getDecoder().decode(stateMessage.getString("data"));
            Files.write(mStateFile.toPath(), state);
            Log.i(TAG, "State received: " + state.length + " bytes");

            mListener.onNetplayStatus("LAN Play loading state...");
            NativeBridge.netplayRequestStateLoad(mStateFile.getAbsolutePath(), 2, false);
            for (int i = 0; i < 1500 && !NativeBridge.netplayIsActive(); i++)
                Thread.sleep(10);
            if (!NativeBridge.netplayIsActive()) {
                sendMessage(new JSONObject().put("t", "bye").put("reason", "state load failed"));
                mListener.onNetplayStatus("LAN Play: state load failed (see logcat)");
                stop();
                return;
            }

            startIoThreads();
            mListener.onNetplayStatus("LAN Play running: you are player 2 (input delay " + inputDelay + ")");
        } catch (Exception e) {
            Log.w(TAG, "join failed", e);
            mListener.onNetplayStatus("LAN Play failed: " + e.getMessage() +
                                      " (enter the host IP, the port is fixed at " + DEFAULT_PORT + ")");
            stop();
        }
    }

    /** Answers UDP broadcast probes so a guest can fill in the address and pairing code. */
    private void startDiscovery() {
        if (mDiscoveryRunning)
            return;

        mDiscoveryRunning = true;
        mDiscoveryThread = new Thread(this::discoveryLoop, "NetplayDiscovery");
        mDiscoveryThread.start();
    }

    private void discoveryLoop() {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.setBroadcast(true);
            socket.bind(new InetSocketAddress(NetplayDiscovery.UDP_PORT));
            mDiscoverySocket = socket;

            final byte[] buffer = new byte[64];
            final DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            while (mDiscoveryRunning) {
                try {
                    socket.receive(packet);
                } catch (Exception e) {
                    break;
                }

                if (!NetplayDiscovery.isProbe(buffer, packet.getLength()))
                    continue;

                final String game = NativeBridge.getRunningGameId();
                final byte[] reply = NetplayDiscovery.encodeReply(DEFAULT_PORT, mPairingCode,
                                                                  (game != null) ? game : "");
                try {
                    socket.send(new DatagramPacket(reply, reply.length, packet.getAddress(), packet.getPort()));
                } catch (Exception e) {
                    Log.w(TAG, "Discovery reply failed", e);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Discovery responder failed", e);
        } finally {
            if (socket != null)
                socket.close();
            mDiscoverySocket = null;
        }
    }

    private void stopDiscovery() {
        mDiscoveryRunning = false;
        final DatagramSocket socket = mDiscoverySocket;
        mDiscoverySocket = null;
        if (socket != null)
            socket.close();

        if (mDiscoveryThread != null) {
            try {
                mDiscoveryThread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mDiscoveryThread = null;
        }
    }

    private void setupStreams(Socket socket) throws Exception {
        mSocket = socket;
        mWriter = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        mReader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
    }

    private synchronized void sendMessage(JSONObject message) {
        if (mWriter == null)
            return;
        try {
            mWriter.write(message.toString());
            mWriter.write('\n');
            mWriter.flush();
        } catch (Exception e) {
            Log.w(TAG, "send failed", e);
        }
    }

    private JSONObject readMessage() {
        try {
            final String line = mReader.readLine();
            return (line != null) ? new JSONObject(line) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Reads the next message, answering latency probes on the way. */
    private JSONObject readMessageAnsweringPings() {
        for (;;) {
            final JSONObject message = readMessage();
            if (message == null)
                return null;
            if ("ping".equals(message.optString("t"))) {
                try {
                    sendMessage(new JSONObject().put("t", "pong").put("s", message.optLong("s", 0)));
                } catch (org.json.JSONException e) {
                    Log.w(TAG, "pong encode failed", e);
                }
                continue;
            }
            return message;
        }
    }

    private void startIoThreads() {
        mReadThread = new Thread(this::readLoop, "NetplayRead");
        mReadThread.start();
        mSendThread = new Thread(this::sendLoop, "NetplaySend");
        mSendThread.start();
    }

    private void readLoop() {
        for (;;) {
            final JSONObject message = readMessage();
            if (message == null || !mRunning) {
                stop();
                return;
            }

            switch (message.optString("t")) {
                case "in": {
                    final byte[] data = Base64.getDecoder().decode(message.optString("d", ""));
                    if (data.length != PACKET_SIZE)
                        break;
                    mInPacket.clear();
                    mInPacket.put(data);
                    NativeBridge.netplayPushPeerInput(message.optInt("f", 0), mInPacket);
                    if (mReleasePending) {
                        mReleasePending = false;
                        NativeBridge.netplayReleaseStateHold();
                    }
                    break;
                }
                case "crc":
                    NativeBridge.netplayPushPeerCRC(message.optInt("f", 0), message.optInt("c", 0));
                    break;
                case "bye":
                    mListener.onNetplayStatus("LAN Play ended by the peer: " + message.optString("reason"));
                    stop();
                    return;
                default:
                    break;
            }
        }
    }

    private void sendLoop() {
        while (mRunning) {
            final int frame = NativeBridge.netplayPollOutgoingInput(mOutPacket);
            try {
                if (frame >= 0) {
                    final byte[] data = new byte[PACKET_SIZE];
                    mOutPacket.clear();
                    mOutPacket.get(data);
                    sendMessage(new JSONObject().put("t", "in").put("f", frame)
                                    .put("d", Base64.getEncoder().encodeToString(data)));
                }

                if (NativeBridge.netplayPollOutgoingCRC(mCrc)) {
                    sendMessage(new JSONObject().put("t", "crc").put("f", mCrc[0]).put("c", mCrc[1]));
                }
            } catch (org.json.JSONException e) {
                Log.w(TAG, "packet encode failed", e);
            }

            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    public void stop() {
        if (!mRunning && mSocket == null)
            return;

        mRunning = false;
        NativeBridge.netplayStop();
        notifyGameBooted(false);
        stopDiscovery();

        try {
            if (mSocket != null)
                mSocket.close();
        } catch (Exception ignored) {
        }
        try {
            if (mServer != null)
                mServer.close();
        } catch (Exception ignored) {
        }
        mSocket = null;
        mServer = null;
        mReader = null;
        mWriter = null;

        for (Thread thread : new Thread[]{mAcceptThread, mReadThread, mSendThread}) {
            if (thread == null || thread == Thread.currentThread())
                continue;
            try {
                thread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        mAcceptThread = null;
        mReadThread = null;
        mSendThread = null;

        if (mListener != null)
            mListener.onNetplayStopped();
        mListener = null;
    }
}
