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
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;

/**
 * Lockstep netplay peer. One host and one client exchange pad packets over TCP, one per
 * emulated frame, and compare periodic state CRCs. The host hands its save state over at the
 * start so both machines begin on the same frame (the state is captured and loaded at a frame
 * boundary by the native session).
 */
public final class NetplayPeer {
    public static final int DEFAULT_PORT = 38435;

    public interface Listener {
        void onNetplayStatus(String message);

        void onNetplayStopped();
    }

    private static final String TAG = "NetplayPeer";
    private static final int VERSION = 1;
    private static final int PACKET_SIZE = 2 * (4 + 6 * 4);

    private ServerSocket mServer;
    private Socket mSocket;
    private BufferedWriter mWriter;
    private BufferedReader mReader;
    private Thread mAcceptThread;
    private Thread mReadThread;
    private Thread mSendThread;
    private volatile boolean mRunning;
    private volatile boolean mReleasePending;
    private Listener mListener;
    private String mPairingCode;
    private File mStateFile;
    private final ByteBuffer mInPacket = ByteBuffer.allocateDirect(PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer mOutPacket = ByteBuffer.allocateDirect(PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final int[] mCrc = new int[2];

    public String getPairingCode() {
        return mPairingCode;
    }

    public boolean isRunning() {
        return mRunning;
    }

    public void startHost(File stateFile, Listener listener) {
        stop();
        mListener = listener;
        mStateFile = stateFile;
        mPairingCode = String.format(Locale.ROOT, "%06d", new SecureRandom().nextInt(1000000));
        mRunning = true;
        mAcceptThread = new Thread(this::acceptLoop, "NetplayAccept");
        mAcceptThread.start();
        listener.onNetplayStatus("Netplay host: port " + DEFAULT_PORT + ", code " + mPairingCode + "\nIP " +
                                 getLocalAddresses());
    }

    public void join(String host, int port, String code, File stateFile, Listener listener) {
        stop();
        mListener = listener;
        mStateFile = stateFile;
        mRunning = true;
        new Thread(() -> joinLoop(host, port, code), "NetplayJoin").start();
        listener.onNetplayStatus("Connecting to " + host + ":" + port + "...");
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
                sendMessage(new JSONObject().put("t", "bye").put("reason", "code"));
                stop();
                return;
            }

            final String hostGame = NativeBridge.getRunningGameId();
            final String clientGame = hello.optString("game", "");
            if (hostGame == null || hostGame.isEmpty() || !hostGame.equals(clientGame)) {
                sendMessage(new JSONObject().put("t", "bye")
                                .put("reason", "game " + clientGame + " is not " + hostGame));
                stop();
                return;
            }

            sendMessage(new JSONObject().put("t", "accept").put("v", VERSION).put("game", hostGame));
            startIoThreads();

            // Capture the state at a frame boundary and hold the machine until the client has
            // loaded it (the first received packet releases the hold).
            NativeBridge.netplayStart(1);
            mReleasePending = true;
            NativeBridge.netplayRequestStateSave(mStateFile.getAbsolutePath());
            for (int i = 0; i < 600 && !NativeBridge.netplayIsStateSaveComplete(); i++)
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

            // Persist the host's cabinet NVRAM on the client too, so the restore finds matching
            // backing data.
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
            sendMessage(new JSONObject().put("t", "sync"));
        } catch (Exception e) {
            Log.w(TAG, "accept failed", e);
            stop();
        }
    }

    private void joinLoop(String host, int port, String code) {
        try {
            final Socket socket = new Socket(host, port);
            socket.setTcpNoDelay(true);
            setupStreams(socket);

            sendMessage(new JSONObject().put("t", "hello").put("v", VERSION).put("code", code)
                            .put("game", NativeBridge.getRunningGameId()));

            final JSONObject response = readMessage();
            if (response == null || !"accept".equals(response.optString("t"))) {
                final String reason = (response != null) ? response.optString("reason") : "no answer";
                mListener.onNetplayStatus("Netplay refused: " + reason);
                stop();
                return;
            }

            final JSONObject stateMessage = readMessage();
            if (stateMessage == null || !"state".equals(stateMessage.optString("t"))) {
                mListener.onNetplayStatus("Netplay: no state received");
                stop();
                return;
            }

            final byte[] state = Base64.getDecoder().decode(stateMessage.getString("data"));
            Files.write(mStateFile.toPath(), state);
            Log.i(TAG, "State received: " + state.length + " bytes");

            // The host also sends its NVRAM components, then a sync marker.
            for (;;) {
                final JSONObject message = readMessage();
                if (message == null) {
                    mListener.onNetplayStatus("Netplay: connection lost while syncing");
                    stop();
                    return;
                }
                if ("nvram".equals(message.optString("t"))) {
                    final byte[] data = Base64.getDecoder().decode(message.optString("data", ""));
                    final ByteBuffer buffer = ByteBuffer.allocateDirect(data.length).order(ByteOrder.LITTLE_ENDIAN);
                    buffer.put(data);
                    final boolean ok = NativeBridge.netplayInstallNVRAM(message.optString("id"), buffer);
                    Log.i(TAG, "NVRAM " + message.optString("id") + " installed=" + ok + " (" + data.length +
                                   " bytes)");
                } else if ("sync".equals(message.optString("t"))) {
                    break;
                }
            }

            startIoThreads();
            NativeBridge.netplayRequestStateLoad(mStateFile.getAbsolutePath(), 2, true);
            mListener.onNetplayStatus("Netplay syncing...");
            sendMessage(new JSONObject().put("t", "ready"));
        } catch (Exception e) {
            Log.w(TAG, "join failed", e);
            mListener.onNetplayStatus("Netplay failed: " + e.getMessage() +
                                      " (enter the host IP, the port is fixed at " + DEFAULT_PORT + ")");
            stop();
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
                    mListener.onNetplayStatus("Netplay ended by the peer");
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
