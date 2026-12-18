// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;


import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;

/** LAN host for Remote Play: DNS-SD advertisement plus the TCP control channel. */
public final class RemotePlayHost {
    private static final String TAG = "RemotePlayHost";
    private static final int MAX_LINE = 8192;
    private static RemotePlayHost sInstance;

    public interface Listener {
        void onRemotePlayStatus(String message);

        void onViewerConnected(boolean connected);

        void onKeyFrameRequested();

        /** A key event forwarded by the viewer. controller is 1 or 2. */
        void onViewerKeyEvent(int controller, int keyCode, boolean pressed);

        /** Joystick axes forwarded by the viewer, in the fixed order sent by the viewer. */
        void onViewerAxes(int controller, float[] values);

        /** A touch overlay button forwarded by the viewer, using VirtualPad indices. */
        void onViewerPadButton(int controller, int button, boolean pressed);

        /** A touch overlay axis forwarded by the viewer, using VirtualPad indices. */
        void onViewerPadAxis(int controller, int axis, float value);

        /** Light gun aim forwarded by the viewer, in normalized coordinates. */
        void onViewerPointer(float x, float y);
    }

    private final Object mLock = new Object();
    private Context mAppContext;
    private Listener mListener;
    private ServerSocket mServerSocket;
    private Thread mAcceptThread;
    private NsdManager mNsdManager;
    private NsdManager.RegistrationListener mRegistrationListener;
    private Socket mViewerSocket;
    private BufferedWriter mViewerWriter;
    private Thread mViewerThread;
    private String mPairingCode = "";
    private int mPort = RemotePlayProtocol.DEFAULT_PORT;
    private boolean mRunning;

    private final Object mVideoLock = new Object();
    private DatagramSocket mVideoSocket;
    private DatagramSocket mDiscoverySocket;
    private Thread mDiscoveryThread;
    private volatile boolean mDiscoveryRunning;
    private InetAddress mViewerAddress;
    private int mViewerUdpPort;
    private int mVideoFrameNumber;
    private int mVideoSequence;
    private int mAudioSequence;

    private RemotePlayHost() {}

    public static synchronized RemotePlayHost getInstance() {
        if (sInstance == null)
            sInstance = new RemotePlayHost();
        return sInstance;
    }

    public boolean isRunning() {
        synchronized (mLock) {
            return mRunning;
        }
    }

    public String getPairingCode() {
        synchronized (mLock) {
            return mPairingCode;
        }
    }

    public int getPort() {
        synchronized (mLock) {
            return mPort;
        }
    }

    public String getLocalAddress() {
        try {
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!network.isUp() || network.isLoopback())
                    continue;
                for (InetAddress address : Collections.list(network.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress())
                        return address.getHostAddress();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not enumerate addresses", e);
        }
        return "127.0.0.1";
    }

    public void start(Context context, int port, Listener listener) {
        synchronized (mLock) {
            if (mRunning)
                return;

            mAppContext = context.getApplicationContext();
            mListener = listener;
            mPort = port;
            mPairingCode = String.format(java.util.Locale.ROOT, "%06d", new SecureRandom().nextInt(1000000));
            mRunning = true;
        }

        mAcceptThread = new Thread(this::acceptLoop, "RemotePlayAccept");
        mAcceptThread.start();
        registerService();
        startDiscoveryResponder();
        notifyStatus("Remote Play listening on " + getLocalAddress() + ":" + mPort + ", code " + mPairingCode);
    }

    public void stop() {
        final Socket viewer;
        final ServerSocket server;
        synchronized (mLock) {
            if (!mRunning)
                return;
            mRunning = false;
            viewer = mViewerSocket;
            server = mServerSocket;
            mViewerSocket = null;
            mViewerWriter = null;
            mServerSocket = null;
        }

        // Closing the socket is enough; writing a bye here would race the viewer thread's writes.
        closeQuietly(viewer);
        closeQuietly(server);
        unregisterService();
        stopDiscoveryResponder();
        notifyViewerConnected(false);
        notifyStatus("Remote Play stopped");
    }

    /** Answers UDP broadcast probes, used when mDNS does not traverse the network. */
    private void startDiscoveryResponder() {
        if (mDiscoveryRunning)
            return;

        mDiscoveryRunning = true;
        mDiscoveryThread = new Thread(this::discoveryLoop, "RemotePlayDiscovery");
        mDiscoveryThread.start();
    }

    private void discoveryLoop() {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.setBroadcast(true);
            socket.bind(new InetSocketAddress(mPort));
            synchronized (mLock) {
                mDiscoverySocket = socket;
            }

            final byte[] buffer = new byte[64];
            final DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            while (mDiscoveryRunning) {
                try {
                    socket.receive(packet);
                } catch (IOException e) {
                    break;
                }

                if (packet.getLength() < RemotePlayProtocol.DISCOVERY_MAGIC.length)
                    continue;
                boolean magic = true;
                for (int i = 0; i < RemotePlayProtocol.DISCOVERY_MAGIC.length; i++) {
                    if (buffer[i] != RemotePlayProtocol.DISCOVERY_MAGIC[i]) {
                        magic = false;
                        break;
                    }
                }
                if (!magic)
                    continue;

                final ByteBuffer reply = RemotePlayProtocol.encodeDiscoveryReply(mPort);
                try {
                    socket.send(new DatagramPacket(reply.array(), reply.remaining(), packet.getAddress(),
                                                   packet.getPort()));
                } catch (IOException e) {
                    Log.w(TAG, "Discovery reply failed", e);
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "Discovery responder failed", e);
        } finally {
            if (socket != null)
                socket.close();
            synchronized (mLock) {
                mDiscoverySocket = null;
            }
        }
    }

    private void stopDiscoveryResponder() {
        mDiscoveryRunning = false;
        final DatagramSocket socket;
        synchronized (mLock) {
            socket = mDiscoverySocket;
            mDiscoverySocket = null;
        }
        closeQuietly(socket);

        if (mDiscoveryThread != null) {
            try {
                mDiscoveryThread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mDiscoveryThread = null;
        }
    }

    private void acceptLoop() {
        ServerSocket server;
        synchronized (mLock) {
            try {
                server = new ServerSocket(mPort);
                mServerSocket = server;
            } catch (IOException e) {
                Log.e(TAG, "Could not listen on port " + mPort, e);
                notifyStatus("Remote Play could not listen on port " + mPort);
                synchronized (mLock) {
                    mRunning = false;
                }
                return;
            }
        }

        while (true) {
            try {
                final Socket socket = server.accept();
                synchronized (mLock) {
                    if (!mRunning) {
                        closeQuietly(socket);
                        break;
                    }
                    if (mViewerSocket != null) {
                        reject(socket, "busy");
                        continue;
                    }
                    mViewerSocket = socket;
                }
                mViewerThread = new Thread(() -> handleViewer(socket), "RemotePlayViewer");
                mViewerThread.start();
            } catch (IOException e) {
                synchronized (mLock) {
                    if (!mRunning)
                        break;
                }
                Log.w(TAG, "accept failed", e);
            }
        }
    }

    private void reject(Socket socket, String reason) {
        try (Socket ignored = socket;
             BufferedWriter writer =
                 new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
            writer.write(new JSONObject().put("t", RemotePlayProtocol.MSG_BYE).put("reason", reason).toString() + "\n");
            writer.flush();
        } catch (IOException | JSONException ignored) {
        }
    }

    private void handleViewer(Socket socket) {
        try (BufferedReader reader =
                 new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter writer =
                 new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
            synchronized (mLock) {
                mViewerWriter = writer;
            }

            boolean accepted = false;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.length() > MAX_LINE) {
                    send(writer, bye("message too large"));
                    break;
                }

                final JSONObject message;
                try {
                    message = new JSONObject(line);
                } catch (JSONException e) {
                    send(writer, bye("invalid message"));
                    break;
                }

                final String type = message.optString("t", "");
                if (!accepted) {
                    if (!RemotePlayProtocol.MSG_HELLO.equals(type)) {
                        send(writer, bye("expected hello"));
                        break;
                    }
                    if (message.optInt("v", 0) != RemotePlayProtocol.VERSION) {
                        send(writer, bye("version"));
                        break;
                    }
                    if (!mPairingCode.equals(message.optString("code", ""))) {
                        send(writer, bye("code"));
                        break;
                    }

                    accepted = true;
                    synchronized (mVideoLock) {
                        mViewerAddress = socket.getInetAddress();
                        mViewerUdpPort = message.optInt("udp", 0);
                        mVideoFrameNumber = 0;
                        mVideoSequence = 0;
                        mAudioSequence = 0;
                        try {
                            if (mVideoSocket == null)
                                mVideoSocket = new DatagramSocket();
                        } catch (Exception e) {
                            Log.w(TAG, "Could not create video socket", e);
                        }
                    }
                    // The host plays player 1 while a viewer is connected, so the viewer is
                    // always player 2. The game id lets the viewer use the same touch layout.
                    send(writer, new JSONObject().put("t", RemotePlayProtocol.MSG_ACCEPT)
                                     .put("v", RemotePlayProtocol.VERSION)
                                     .put("p2", false)
                                     .put("game", org.arcadeduck.NativeBridge.getRunningGameId()));
                    notifyViewerConnected(true);
                    continue;
                }

                switch (type) {
                    case RemotePlayProtocol.MSG_PING:
                        send(writer, new JSONObject().put("t", RemotePlayProtocol.MSG_PONG)
                                         .put("ts", message.optLong("ts")));
                        break;
                    case RemotePlayProtocol.MSG_KEYFRAME:
                        notifyKeyFrameRequested();
                        break;
                    case RemotePlayProtocol.MSG_KEY:
                        notifyViewerKeyEvent(message.optInt("c", 2), message.optInt("code", 0),
                                             message.optBoolean("down", false));
                        break;
                    case RemotePlayProtocol.MSG_AXES: {
                        final JSONArray array = message.optJSONArray("v");
                        if (array != null) {
                            final float[] values = new float[array.length()];
                            for (int i = 0; i < values.length; i++)
                                values[i] = (float) array.optDouble(i, 0.0);
                            notifyViewerAxes(message.optInt("c", 2), values);
                        }
                        break;
                    }
                    case RemotePlayProtocol.MSG_PAD:
                        notifyViewerPadButton(message.optInt("c", 2), message.optInt("b", -1),
                                              message.optBoolean("down", false));
                        break;
                    case RemotePlayProtocol.MSG_PAD_AXIS:
                        notifyViewerPadAxis(message.optInt("c", 2), message.optInt("a", -1),
                                            (float) message.optDouble("v", 0.0));
                        break;
                    case RemotePlayProtocol.MSG_POINTER:
                        notifyViewerPointer((float) message.optDouble("x", 0.0),
                                            (float) message.optDouble("y", 0.0));
                        break;
                    case RemotePlayProtocol.MSG_BYE:
                        return;
                    default:
                        break;
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "viewer connection failed", e);
        } catch (JSONException e) {
            Log.w(TAG, "viewer message failed", e);
        } finally {
            synchronized (mLock) {
                mViewerSocket = null;
                mViewerWriter = null;
            }
            synchronized (mVideoLock) {
                mViewerAddress = null;
                mViewerUdpPort = 0;
                if (mVideoSocket != null) {
                    mVideoSocket.close();
                    mVideoSocket = null;
                }
            }
            closeQuietly(socket);
            notifyViewerConnected(false);
        }
    }

    private static JSONObject bye(String reason) throws JSONException {
        return new JSONObject().put("t", RemotePlayProtocol.MSG_BYE).put("reason", reason);
    }

    private static void send(BufferedWriter writer, JSONObject message) {
        try {
            synchronized (writer) {
                writer.write(message.toString());
                writer.write('\n');
                writer.flush();
            }
        } catch (IOException e) {
            Log.w(TAG, "send failed", e);
        }
    }

    /** Tells the viewer the encoded picture size, so it can configure its decoder and aspect. */
    public void sendStreamInfo(int width, int height, int audioRate, int controllerPreset) {
        final BufferedWriter writer;
        synchronized (mLock) {
            writer = mViewerWriter;
        }
        if (writer == null)
            return;

        final JSONObject message;
        try {
            message = new JSONObject().put("t", "stream").put("width", width).put("height", height)
                              .put("audio", audioRate).put("pad", controllerPreset);
        } catch (JSONException e) {
            Log.w(TAG, "stream info failed", e);
            return;
        }

        // The caller is the UI thread; socket writes are not allowed there.
        new Thread(() -> send(writer, message), "RemotePlayStreamInfo").start();
    }

    private void registerService() {
        mNsdManager = (NsdManager) mAppContext.getSystemService(Context.NSD_SERVICE);
        if (mNsdManager == null)
            return;

        final NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName("ArcadeDuck Remote Play");
        info.setServiceType(RemotePlayProtocol.SERVICE_TYPE);
        info.setPort(mPort);
        mRegistrationListener = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo serviceInfo) {
                Log.i(TAG, "DNS-SD registered as " + serviceInfo.getServiceName());
            }

            @Override
            public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
                Log.w(TAG, "DNS-SD registration failed: " + errorCode);
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo serviceInfo) {}

            @Override
            public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {}
        };
        mNsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, mRegistrationListener);
    }

    private void unregisterService() {
        if (mNsdManager != null && mRegistrationListener != null) {
            try {
                mNsdManager.unregisterService(mRegistrationListener);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "DNS-SD unregister failed", e);
            }
            mRegistrationListener = null;
        }
    }

    private void notifyStatus(String message) {
        final Listener listener;
        synchronized (mLock) {
            listener = mListener;
        }
        if (listener != null)
            listener.onRemotePlayStatus(message);
    }

    /** Fragments and sends one encoded access unit to the connected viewer. */
    public void sendVideo(ByteBuffer data, int offset, int size, boolean keyFrame, boolean codecConfig,
                          long ptsUs) {
        synchronized (mVideoLock) {
            if (mVideoSocket == null || mViewerAddress == null || mViewerUdpPort == 0 || size <= 0)
                return;

            final int fragmentCount =
                (size + RemotePlayProtocol.MAX_UDP_PAYLOAD - 1) / RemotePlayProtocol.MAX_UDP_PAYLOAD;
            final int frameNumber = ++mVideoFrameNumber;
            final int timestampMs = (int) (ptsUs / 1000);
            for (int i = 0; i < fragmentCount; i++) {
                final int payloadOffset = i * RemotePlayProtocol.MAX_UDP_PAYLOAD;
                final int payloadSize = Math.min(RemotePlayProtocol.MAX_UDP_PAYLOAD, size - payloadOffset);
                final RemotePlayProtocol.VideoHeader header = new RemotePlayProtocol.VideoHeader();
                header.flags = (keyFrame ? RemotePlayProtocol.VIDEO_FLAG_KEYFRAME : 0) |
                               (codecConfig ? RemotePlayProtocol.VIDEO_FLAG_CODEC_CONFIG : 0);
                header.sequence = ++mVideoSequence;
                header.frameNumber = frameNumber;
                header.fragmentIndex = i;
                header.fragmentCount = fragmentCount;
                header.timestampMs = timestampMs;

                final ByteBuffer packet = RemotePlayProtocol.encodeVideoHeader(header, payloadSize);
                final ByteBuffer source = data.duplicate();
                source.position(offset + payloadOffset).limit(offset + payloadOffset + payloadSize);
                packet.put(source);
                try {
                    mVideoSocket.send(new DatagramPacket(packet.array(), packet.position(), mViewerAddress,
                                                         mViewerUdpPort));
                } catch (Exception e) {
                    Log.w(TAG, "Video send failed", e);
                    return;
                }
            }
        }
    }

    /** Sends one packet of interleaved stereo 16-bit PCM to the connected viewer. */
    public void sendAudio(ByteBuffer pcm, int frames, long sampleRate, long ptsUs) {
        synchronized (mVideoLock) {
            if (mVideoSocket == null || mViewerAddress == null || mViewerUdpPort == 0 || frames <= 0)
                return;

            final int maxFrames =
                (RemotePlayProtocol.MAX_UDP_PAYLOAD - RemotePlayProtocol.AUDIO_HEADER_SIZE) / 4;
            final int packetFrames = Math.min(frames, maxFrames);
            final ByteBuffer packet =
                RemotePlayProtocol.encodeAudio(++mAudioSequence, (int) (ptsUs / 1000), pcm, packetFrames);
            try {
                mVideoSocket.send(new DatagramPacket(packet.array(), packet.position(), mViewerAddress,
                                                     mViewerUdpPort));
            } catch (Exception e) {
                Log.w(TAG, "Audio send failed", e);
            }
        }
    }

    private void notifyKeyFrameRequested() {
        final Listener listener;
        synchronized (mLock) {
            listener = mListener;
        }
        if (listener != null)
            listener.onKeyFrameRequested();
    }

    private void notifyViewerKeyEvent(int controller, int keyCode, boolean pressed) {
        Log.i(TAG, "viewer key: player=" + controller + " code=" + keyCode + " down=" + pressed);
        final Listener listener;
        synchronized (mLock) {
            listener = mListener;
        }
        if (listener != null)
            listener.onViewerKeyEvent(controller, keyCode, pressed);
    }

    private void notifyViewerAxes(int controller, float[] values) {
        final Listener listener;
        synchronized (mLock) {
            listener = mListener;
        }
        if (listener != null)
            listener.onViewerAxes(controller, values);
    }

    private void notifyViewerPadButton(int controller, int button, boolean pressed) {
        Log.i(TAG, "viewer pad: player=" + controller + " button=" + button + " down=" + pressed);
        final Listener listener;
        synchronized (mLock) {
            listener = mListener;
        }
        if (listener != null)
            listener.onViewerPadButton(controller, button, pressed);
    }

    private void notifyViewerPadAxis(int controller, int axis, float value) {
        final Listener listener;
        synchronized (mLock) {
            listener = mListener;
        }
        if (listener != null)
            listener.onViewerPadAxis(controller, axis, value);
    }

    private void notifyViewerPointer(float x, float y) {
        final Listener listener;
        synchronized (mLock) {
            listener = mListener;
        }
        if (listener != null)
            listener.onViewerPointer(x, y);
    }

    private void notifyViewerConnected(boolean connected) {
        final Listener listener;
        synchronized (mLock) {
            listener = mListener;
        }
        if (listener != null)
            listener.onViewerConnected(connected);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null)
            return;
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
    }
}
