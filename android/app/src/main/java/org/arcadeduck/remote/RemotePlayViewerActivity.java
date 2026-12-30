// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.widget.FrameLayout;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.arcadeduck.Prefs;
import org.arcadeduck.R;
import org.arcadeduck.TouchControlsView;
import org.arcadeduck.VirtualPad;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Collections;

/** Discovers a Remote Play host, receives its H.264 stream and shows player 2's picture. */
public final class RemotePlayViewerActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "RemotePlayViewer";
    private static final String MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_AVC;

    private final Object mLock = new Object();
    private final Object mControlLock = new Object();
    private NsdManager mNsdManager;
    private NsdManager.DiscoveryListener mDiscoveryListener;
    private LinearLayout mHostList;
    private TextView mStatus;
    private TextView mHint;
    private FrameLayout mVideoContainer;
    private AspectSurfaceView mVideoView;
    private int mStreamWidth;
    private int mStreamHeight;
    private Surface mVideoSurface;
    private Socket mSocket;
    private BufferedWriter mControlWriter;
    private DatagramSocket mUdpSocket;
    private Thread mVideoThread;
    private volatile boolean mVideoRunning;
    private volatile boolean mConnected;
    private MediaCodec mDecoder;
    private RemotePlayAudioPlayer mAudioPlayer;
    private TouchControlsView mTouchControls;
    private int mAudioSampleRate = 44100;
    private int mControllerPreset = -1;
    private final Set<String> mHostKeys = new HashSet<>();
    private final Set<String> mResolving = new HashSet<>();

    // Reassembly of one access unit.
    private int mAssemblyFrame = -1;
    private int mAssemblyCount;
    private int mAssemblyTimestampMs;
    private int mReceivedFragments;
    private boolean mAssemblyKeyframe;
    private boolean mAssemblyCodecConfig;
    private boolean mWaitForKeyframe = true;
    private volatile boolean mResetAssembly;
    private byte[][] mAssemblyData;
    private boolean[] mAssemblyReceived;

    // Latency / loss statistics.
    private final Map<Long, Long> mDecodeStartNs = new HashMap<>();
    private int mLastVideoSequence;
    private int mLostFragments;
    private int mReceivedFragmentsTotal;
    private int mStatsFrames;
    private long mStatsDecodeNs;
    private long mStatsStartNs;
    private volatile long mRttMs = -1;
    private Thread mPingThread;
    private volatile boolean mPingRunning;

    // Input events arrive on the UI thread, which may not touch the network.
    private final java.util.concurrent.LinkedBlockingQueue<JSONObject> mControlQueue =
        new java.util.concurrent.LinkedBlockingQueue<>();
    private Thread mControlSenderThread;
    private volatile boolean mControlSenderRunning;
    private final boolean[] mHatState = new boolean[4];
    private LinearLayout mEditBar;
    private TextView mEditSizeLabel;
    private TextView mEditVisibilityButton;
    private int mVideoContainerBeforeEdit = View.GONE;
    /** Game whose touch layout is used, once the host reported it; null = the global one. */
    private volatile String mTouchGameId;
    private final Handler mTouchHideHandler = new Handler(Looper.getMainLooper());
    private final Runnable mHideTouchControls = () -> {
        if (mTouchControls != null) {
            Log.i(TAG, "Touch controls auto-hidden");
            mTouchControls.setVisibility(View.INVISIBLE);
        }
    };

    // Controls side menu.
    private FrameLayout mMenuOverlay;
    private LinearLayout mMenuPanel;
    private TextView mTouchSizeLabel;
    private TextView mHapticsButton;
    private View mEdgeSwipeZone;
    private final java.util.List<TextView> mPresetButtons = new java.util.ArrayList<>();
    private boolean mPresetOverridden;
    private float mEdgeSwipeStartX;
    private float mEdgeSwipeStartY;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(0xFF101217);

        // The video owns the whole screen; the touch overlay sits on top of it.
        mVideoContainer = new FrameLayout(this);
        mVideoContainer.setVisibility(View.GONE);
        mVideoView = new AspectSurfaceView(this);
        mVideoView.getHolder().addCallback(this);
        mVideoContainer.addView(
            mVideoView,
            new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                                         FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // The same touch overlay as the host, but its events are forwarded over the network.
        mTouchControls = new TouchControlsView(this);
        mTouchControls.setInputSink(new RemoteInputSink());
        mTouchControls.setLayout(Prefs.getTouchLayout(this, null, isLandscape()));
        mTouchControls.setControlScale(Prefs.getTouchScale(this) / 100.0f);
        mTouchControls.setControlAlpha(Prefs.getTouchAlpha(this) / 100.0f);
        mTouchControls.setEditListener(new TouchControlsView.EditListener() {
            @Override
            public void onControlSelected(int button) {
                updateEditSizeLabel();
            }

            @Override
            public void onControlSelectedForMapping(int button) {}
        });
        mVideoContainer.addView(
            mTouchControls,
            new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                         FrameLayout.LayoutParams.MATCH_PARENT));
        outer.addView(mVideoContainer, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                                    FrameLayout.LayoutParams.MATCH_PARENT));

        mHint = text("Swipe from the left edge to connect", 16.0f, 0xFFB8C4D8);
        mHint.setGravity(Gravity.CENTER);
        outer.addView(mHint, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                         FrameLayout.LayoutParams.WRAP_CONTENT,
                                                         Gravity.CENTER));

        // Swiping in from the left edge opens the side menu. Every action lives there, so the
        // game picture can use the whole screen.
        mEdgeSwipeZone = new View(this);
        mEdgeSwipeZone.setOnTouchListener(this::handleEdgeSwipe);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Without this the system back gesture takes the left edge on gesture navigation.
            mEdgeSwipeZone.addOnLayoutChangeListener(
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    if (right > 0 && bottom > 0)
                        v.setSystemGestureExclusionRects(java.util.Collections.singletonList(
                            new android.graphics.Rect(0, 0, right, bottom)));
                });
        }
        outer.addView(mEdgeSwipeZone,
                       new FrameLayout.LayoutParams(dp(24), FrameLayout.LayoutParams.MATCH_PARENT,
                                                    Gravity.START | Gravity.TOP));

        buildControlMenu(outer);
        mEditBar = buildEditBar();
        mEditBar.setVisibility(View.GONE);
        outer.addView(mEditBar, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                             FrameLayout.LayoutParams.WRAP_CONTENT,
                                                             Gravity.BOTTOM));
        setContentView(outer);
        hideSystemUi();
        LocalNetworkPermission.request(this, 1);
        restartDiscovery();
        restartTouchAutoHide();
    }

    /** Hides the touch overlay after the configured idle time; the next touch brings it back. */
    private void restartTouchAutoHide() {
        mTouchHideHandler.removeCallbacks(mHideTouchControls);
        final int seconds = Prefs.getTouchAutoHideSeconds(this);
        if (seconds <= 0)
            return;
        mTouchHideHandler.postDelayed(mHideTouchControls, seconds * 1000L);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            if (mTouchControls != null && mTouchControls.getVisibility() != View.VISIBLE) {
                Log.i(TAG, "Touch controls shown on touch");
                mTouchControls.setVisibility(View.VISIBLE);
            }
            restartTouchAutoHide();
        }
        return super.dispatchTouchEvent(event);
    }

    @Override
    protected void onResume() {
        super.onResume();
        restartTouchAutoHide();
    }

    @Override
    protected void onPause() {
        mTouchHideHandler.removeCallbacks(mHideTouchControls);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus)
            hideSystemUi();
    }

    /** Full screen: the navigation bar would otherwise cover the left-edge swipe zone in landscape. */
    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        final Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            final WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
                                                        View.SYSTEM_UI_FLAG_FULLSCREEN |
                                                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                                                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
                                                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                                                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (mEditBar != null && mEditBar.getVisibility() == View.VISIBLE) {
            finishEditingControls();
            return;
        }
        if (mMenuOverlay != null && mMenuOverlay.getVisibility() == View.VISIBLE) {
            closeControlMenu();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        stopDiscovery();
        closeSocket();
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (mTouchControls != null) {
            mTouchControls.setControlScale(Prefs.getTouchScale(this) / 100.0f);
            mTouchControls.setLayout(Prefs.getTouchLayout(this, mTouchGameId, isLandscape()));
            if (mControllerPreset >= 0)
                mTouchControls.applyControllerPreset(mControllerPreset);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        mVideoSurface = holder.getSurface();
        startVideoIfReady();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        mVideoSurface = null;
        stopVideo();
    }

    private void restartDiscovery() {
        stopDiscovery();
        if (!mConnected) {
            mHostList.removeAllViews();
            mHostKeys.clear();
            mStatus.setText("Scanning for hosts…");
        }

        // mDNS first, then a broadcast probe for networks where multicast does not traverse
        // (for example a phone hotspot).
        probeForHosts();

        mNsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);
        if (mNsdManager == null) {
            Log.w(TAG, "DNS-SD is not available, relying on the broadcast probe");
            return;
        }

        mDiscoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String serviceType) {
                Log.d(TAG, "Discovery started for " + serviceType);
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                Log.d(TAG, "Service found: " + serviceInfo.getServiceName() + " / " + serviceInfo.getServiceType());
                synchronized (mResolving) {
                    if (!mResolving.add(serviceInfo.getServiceName()))
                        return;
                }
                try {
                    mNsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                        @Override
                        public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                            Log.w(TAG, "Resolve failed for " + info.getServiceName() + ": " + errorCode);
                            synchronized (mResolving) {
                                mResolving.remove(info.getServiceName());
                            }
                        }

                        @Override
                        public void onServiceResolved(NsdServiceInfo info) {
                            Log.d(TAG, "Resolved " + info.getServiceName() + " at " + info.getHost() + ":" +
                                           info.getPort());
                            synchronized (mResolving) {
                                mResolving.remove(info.getServiceName());
                            }
                            runOnUiThread(() -> addHost(info));
                        }
                    });
                } catch (IllegalArgumentException e) {
                    Log.w(TAG, "resolveService rejected", e);
                    synchronized (mResolving) {
                        mResolving.remove(serviceInfo.getServiceName());
                    }
                }
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                Log.d(TAG, "Service lost: " + serviceInfo.getServiceName());
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
                Log.d(TAG, "Discovery stopped for " + serviceType);
            }

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "Discovery failed for " + serviceType + ": " + errorCode);
                runOnUiThread(() -> mStatus.setText("Discovery failed: " + errorCode));
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "Stop discovery failed for " + serviceType + ": " + errorCode);
            }
        };

        try {
            mNsdManager.discoverServices(RemotePlayProtocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD,
                                        mDiscoveryListener);
        } catch (IllegalArgumentException e) {
            mStatus.setText("Discovery could not start");
        }
    }

    private void stopDiscovery() {
        if (mNsdManager == null || mDiscoveryListener == null)
            return;
        try {
            mNsdManager.stopServiceDiscovery(mDiscoveryListener);
        } catch (IllegalArgumentException ignored) {
        }
        mDiscoveryListener = null;
    }

    private void addHost(NsdServiceInfo info) {
        final InetAddress address = info.getHost();
        if (address == null)
            return;

        addHost(info.getServiceName(), address.getHostAddress(), info.getPort());
    }

    private void addHost(String name, String host, int port) {
        if (!mHostKeys.add(host + ":" + port))
            return;

        final String label = name + "\n" + host + ":" + port;
        final TextView entry = text(label, 15.0f, 0xFFFFFFFF);
        entry.setPadding(dp(12), dp(12), dp(12), dp(12));
        entry.setFocusable(true);
        entry.setFocusableInTouchMode(true);
        entry.setOnClickListener(v -> showPairingDialog(host, port));
        mHostList.addView(entry);
        if (!mConnected)
            mStatus.setText("Tap a host, then enter its pairing code");
    }

    /** Broadcasts a discovery probe; the host answers with its control port. */
    private void probeForHosts() {
        new Thread(() -> {
            DatagramSocket socket = null;
            try {
                socket = new DatagramSocket();
                socket.setBroadcast(true);
                socket.setSoTimeout(250);

                final ByteBuffer probe = RemotePlayProtocol.encodeDiscoveryProbe();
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
                for (InetAddress broadcast : broadcasts) {
                    socket.send(new DatagramPacket(probe.array(), probe.remaining(), broadcast,
                                                   RemotePlayProtocol.DEFAULT_PORT));
                }

                final byte[] buffer = new byte[64];
                final DatagramPacket response = new DatagramPacket(buffer, buffer.length);
                final long deadline = SystemClock.elapsedRealtime() + 1500;
                final Set<String> seen = new HashSet<>();
                while (SystemClock.elapsedRealtime() < deadline) {
                    try {
                        socket.receive(response);
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    }

                    final int port = RemotePlayProtocol.decodeDiscoveryReply(buffer, response.getLength());
                    if (port <= 0)
                        continue;

                    final String host = response.getAddress().getHostAddress();
                    if (!seen.add(host + ":" + port))
                        continue;
                    Log.i(TAG, "Broadcast host: " + host + ":" + port);
                    runOnUiThread(() -> addHost("Broadcast", host, port));
                }
            } catch (Exception e) {
                Log.w(TAG, "Broadcast discovery failed", e);
            } finally {
                if (socket != null)
                    socket.close();
            }
        }, "RemotePlayProbe").start();
    }

    private void showManualConnectDialog() {
        final EditText address = new EditText(this);
        address.setHint("Host address");
        final EditText port = new EditText(this);
        port.setHint("Port");
        port.setText(Integer.toString(RemotePlayProtocol.DEFAULT_PORT));
        final EditText code = new EditText(this);
        code.setHint("Pairing code");

        final LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.addView(address);
        layout.addView(port);
        layout.addView(code);

        new AlertDialog.Builder(this)
            .setTitle("Manual connect")
            .setView(layout)
            .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                final String host = address.getText().toString().trim();
                final int portNumber;
                try {
                    portNumber = Integer.parseInt(port.getText().toString().trim());
                } catch (NumberFormatException e) {
                    Toast.makeText(this, "Invalid port", Toast.LENGTH_SHORT).show();
                    return;
                }
                connect(host, portNumber, code.getText().toString().trim());
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void showPairingDialog(String host, int port) {
        final EditText code = new EditText(this);
        code.setHint("Pairing code shown on the host");
        new AlertDialog.Builder(this)
            .setTitle(host + ":" + port)
            .setView(code)
            .setPositiveButton("Connect", (dialog, which) -> connect(host, port, code.getText().toString().trim()))
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void connect(String host, int port, String code) {
        closeSocket();
        mStreamWidth = 0;
        mStreamHeight = 0;
        mStatus.setText("Connecting to " + host + ":" + port + "…");

        final Thread thread = new Thread(() -> {
            try {
                mUdpSocket = new DatagramSocket();
                mUdpSocket.setSoTimeout(500);

                final Socket socket = new Socket(host, port);
                socket.setTcpNoDelay(true);
                synchronized (mLock) {
                    mSocket = socket;
                }

                final BufferedWriter writer =
                    new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                synchronized (mControlLock) {
                    mControlWriter = writer;
                }
                startControlSender();

                final JSONObject hello = new JSONObject();
                hello.put("t", RemotePlayProtocol.MSG_HELLO);
                hello.put("v", RemotePlayProtocol.VERSION);
                hello.put("code", code);
                hello.put("udp", mUdpSocket.getLocalPort());
                writer.write(hello.toString());
                writer.write('\n');
                writer.flush();

                mPingRunning = true;
                mPingThread = new Thread(() -> {
                    while (mPingRunning) {
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException e) {
                            break;
                        }
                        synchronized (mControlLock) {
                            if (mControlWriter == null)
                                break;
                            try {
                                final long now = SystemClock.elapsedRealtime();
                                mControlWriter.write(new JSONObject()
                                                         .put("t", RemotePlayProtocol.MSG_PING)
                                                         .put("ts", now)
                                                         .toString());
                                mControlWriter.write('\n');
                                mControlWriter.flush();
                            } catch (Exception e) {
                                break;
                            }
                        }
                    }
                }, "RemotePlayPing");
                mPingThread.start();

                final BufferedReader reader =
                    new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    final JSONObject message = new JSONObject(line);
                    final String type = message.optString("t", "");
                    if (RemotePlayProtocol.MSG_ACCEPT.equals(type)) {
                        mConnected = true;
                        mPresetOverridden = false;
                        // The guest takes the other player slot than the host.
                        final boolean hostP2 = message.optBoolean("p2", false);
                        final boolean viewerP2 = !hostP2;
                        Prefs.setPlayAsP2(RemotePlayViewerActivity.this, viewerP2);
                        Log.i(TAG, "Host play-as-P2=" + hostP2 + ", viewer play-as-P2=" + viewerP2);
                        // Use the streamed game's touch layout, like the in-game menu does.
                        mTouchGameId = message.optString("game", "");
                        Log.i(TAG, "Using the touch layout of '" + mTouchGameId + "'");
                        runOnUiThread(() -> {
                            if (mTouchGameId != null && !mTouchGameId.isEmpty()) {
                                mControllerPreset = Prefs.getControllerPreset(RemotePlayViewerActivity.this,
                                                                              mTouchGameId);
                                mTouchControls.setLayout(
                                    Prefs.getTouchLayout(RemotePlayViewerActivity.this, mTouchGameId,
                                                         isLandscape()));
                                updatePresetButtons();
                            }
                            mStatus.setText(viewerP2 ? "Connected as player 2" : "Connected as player 1");
                            setVideoVisible(true);
                            closeControlMenu();
                        });
                    } else if (RemotePlayProtocol.MSG_PONG.equals(type)) {
                        final long sent = message.optLong("ts", 0);
                        if (sent > 0)
                            mRttMs = SystemClock.elapsedRealtime() - sent;
                    } else if ("stream".equals(type)) {
                        final int width = message.optInt("width", 1280);
                        final int height = message.optInt("height", 720);
                        mAudioSampleRate = message.optInt("audio", 44100);
                        mControllerPreset = message.optInt("pad", -1);
                        final int preset = mControllerPreset;
                        runOnUiThread(() -> {
                            final boolean changed = width != mStreamWidth || height != mStreamHeight;
                            mStreamWidth = width;
                            mStreamHeight = height;
                            mVideoView.setAspect(width, height);
                            if (preset >= 0 && mTouchControls != null && !mPresetOverridden)
                                mTouchControls.applyControllerPreset(preset);
                            if (changed) {
                                // Resolution changed (host rotated). Keep the decoder alive;
                                // it gets new SPS/PPS inline. The receive thread resets its
                                // reassembly state and waits for the next IDR.
                                mResetAssembly = true;
                            }
                            startVideoIfReady();
                        });
                    } else if (RemotePlayProtocol.MSG_BYE.equals(type)) {
                        final String reason = message.optString("reason", "");
                        mConnected = false;
                        stopVideo();
                        runOnUiThread(() -> {
                            mStatus.setText(describeBye(reason));
                            setVideoVisible(false);
                            mStreamWidth = 0;
                            mStreamHeight = 0;
                        });
                        break;
                    }
                }
            } catch (Exception e) {
                mConnected = false;
                stopVideo();
                runOnUiThread(() -> mStatus.setText("Connection failed: " + e.getMessage()));
            } finally {
                closeSocket();
            }
        }, "RemotePlayViewerConnect");
        thread.start();
    }

    private void startVideoIfReady() {
        if (!mConnected || mVideoSurface == null || mDecoder != null || mStreamWidth <= 0 || mStreamHeight <= 0)
            return;

        try {
            mDecoder = MediaCodec.createDecoderByType(MIME_TYPE);
            final MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE, mStreamWidth, mStreamHeight);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            mDecoder.configure(format, mVideoSurface, null, 0);
            mDecoder.start();
        } catch (Exception e) {
            Log.e(TAG, "Could not start decoder", e);
            mDecoder = null;
            return;
        }

        mWaitForKeyframe = true;
        mStatsStartNs = System.nanoTime();
        mVideoRunning = true;
        mVideoThread = new Thread(this::receiveVideo, "RemotePlayDecode");
        mVideoThread.start();
    }

    private void stopVideo() {
        mVideoRunning = false;
        if (mTouchControls != null)
            mTouchControls.releaseAll();
        // Keep the UDP socket: on rotation the Surface is recreated and the same
        // connection must resume. The receive loop uses a 500 ms timeout.
        if (mVideoThread != null) {
            try {
                mVideoThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mVideoThread = null;
        }
        if (mDecoder != null) {
            try {
                mDecoder.stop();
            } catch (RuntimeException e) {
                Log.w(TAG, "Decoder stop failed", e);
            }
            mDecoder.release();
            mDecoder = null;
        }
        if (mAudioPlayer != null) {
            mAudioPlayer.stop();
            mAudioPlayer = null;
        }
    }

    private void receiveVideo() {
        final byte[] packetBuffer = new byte[2048];
        final DatagramPacket packet = new DatagramPacket(packetBuffer, packetBuffer.length);
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

        while (mVideoRunning) {
            if (mResetAssembly) {
                mResetAssembly = false;
                mAssemblyFrame = -1;
                mAssemblyReceived = null;
                mWaitForKeyframe = true;
                requestKeyframe();
            }

            try {
                mUdpSocket.receive(packet);
            } catch (Exception e) {
                if (!mVideoRunning)
                    break;
                continue;
            }

            final ByteBuffer frame = ByteBuffer.wrap(packet.getData(), packet.getOffset(), packet.getLength());
            if (RemotePlayProtocol.getPacketType(frame) == RemotePlayProtocol.PACKET_AUDIO) {
                handleAudioPacket(frame);
                continue;
            }

            final RemotePlayProtocol.VideoHeader header = RemotePlayProtocol.decodeVideoHeader(frame);
            if (header == null)
                continue;

            if (mLastVideoSequence != 0 && header.sequence > mLastVideoSequence + 1)
                mLostFragments += header.sequence - mLastVideoSequence - 1;
            mLastVideoSequence = header.sequence;
            mReceivedFragmentsTotal++;

            if (header.frameNumber != mAssemblyFrame)
                beginAssembly(header);

            final int payloadOffset = RemotePlayProtocol.VIDEO_HEADER_SIZE;
            final int payloadSize = packet.getLength() - payloadOffset;
            if (payloadSize <= 0 || header.fragmentIndex >= mAssemblyCount ||
                mAssemblyReceived[header.fragmentIndex]) {
                continue;
            }

            final byte[] data = new byte[payloadSize];
            System.arraycopy(packet.getData(), packet.getOffset() + payloadOffset, data, 0, payloadSize);
            mAssemblyData[header.fragmentIndex] = data;
            mAssemblyReceived[header.fragmentIndex] = true;
            mReceivedFragments++;

            if (mReceivedFragments == mAssemblyCount) {
                if (mWaitForKeyframe && !mAssemblyKeyframe && !mAssemblyCodecConfig) {
                    // Decode from a fresh IDR; older frames may belong to the previous stream.
                    // Codec configuration (SPS/PPS) is still queued so the IDR can decode.
                    mAssemblyFrame = -1;
                    requestKeyframe();
                    continue;
                }
                if (mAssemblyKeyframe)
                    mWaitForKeyframe = false;

                final int total = totalSize();
                final byte[] accessUnit = new byte[total];
                int offset = 0;
                for (byte[] fragment : mAssemblyData) {
                    System.arraycopy(fragment, 0, accessUnit, offset, fragment.length);
                    offset += fragment.length;
                }
                mAssemblyFrame = -1;

                final long presentationTimeUs = mAssemblyTimestampMs * 1000L;
                final int index = mDecoder.dequeueInputBuffer(5000);
                if (index >= 0) {
                    final ByteBuffer input = mDecoder.getInputBuffer(index);
                    if (input != null) {
                        input.clear();
                        input.put(accessUnit);
                        mDecoder.queueInputBuffer(index, 0, accessUnit.length, presentationTimeUs, 0);
                        mDecodeStartNs.put(presentationTimeUs, System.nanoTime());
                    }
                }

                while (true) {
                    final int output = mDecoder.dequeueOutputBuffer(info, 0);
                    if (output < 0)
                        break;
                    mDecoder.releaseOutputBuffer(output, true);

                    final Long decodeStart = mDecodeStartNs.remove(info.presentationTimeUs);
                    if (decodeStart != null) {
                        mStatsFrames++;
                        mStatsDecodeNs += System.nanoTime() - decodeStart;
                        if (mStatsFrames >= 60)
                            logViewerStats();
                    }
                }
            }
        }
    }

    private void handleAudioPacket(ByteBuffer packet) {
        if (packet.remaining() < RemotePlayProtocol.AUDIO_HEADER_SIZE)
            return;

        final ByteBuffer buffer = packet.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        buffer.get(); // version
        buffer.get(); // packet type
        final int frames = buffer.getShort() & 0xFFFF;
        buffer.getInt(); // sequence
        buffer.getInt(); // timestamp

        final int bytes = Math.min(frames * 4, buffer.remaining());
        if (bytes <= 0)
            return;

        final byte[] pcm = new byte[bytes];
        buffer.get(pcm);

        if (mAudioPlayer == null) {
            mAudioPlayer = new RemotePlayAudioPlayer();
            mAudioPlayer.start(mAudioSampleRate);
        }
        mAudioPlayer.queue(pcm);
    }

    private void beginAssembly(RemotePlayProtocol.VideoHeader header) {
        if (mAssemblyFrame >= 0 && mReceivedFragments < mAssemblyCount)
            requestKeyframe();

        mAssemblyFrame = header.frameNumber;
        mAssemblyCount = header.fragmentCount;
        mAssemblyTimestampMs = header.timestampMs;
        mAssemblyKeyframe = header.isKeyframe();
        mAssemblyCodecConfig = header.isCodecConfig();
        mReceivedFragments = 0;
        mAssemblyData = new byte[mAssemblyCount][];
        mAssemblyReceived = new boolean[mAssemblyCount];
    }

    private void logViewerStats() {
        final long elapsed = Math.max(1, System.nanoTime() - mStatsStartNs);
        final double seconds = elapsed / 1_000_000_000.0;
        final double fps = mStatsFrames / seconds;
        final double decodeMs = mStatsDecodeNs / 1_000_000.0 / Math.max(1, mStatsFrames);
        final int totalFragments = mReceivedFragmentsTotal + mLostFragments;
        final double loss = totalFragments > 0 ? (100.0 * mLostFragments / totalFragments) : 0.0;
        Log.i(TAG, String.format(Locale.ROOT, "stats: fps=%.1f dec=%.1f ms rtt=%d ms loss=%.1f%%", fps,
                                 decodeMs, mRttMs, loss));
        mStatsStartNs = System.nanoTime();
        mStatsFrames = 0;
        mStatsDecodeNs = 0;
        mLostFragments = 0;
        mReceivedFragmentsTotal = 0;
    }

    private int totalSize() {
        int total = 0;
        for (byte[] fragment : mAssemblyData)
            total += fragment.length;
        return total;
    }

    private void requestKeyframe() {
        synchronized (mControlLock) {
            if (mControlWriter == null)
                return;
            try {
                mControlWriter.write(new JSONObject().put("t", RemotePlayProtocol.MSG_KEYFRAME).toString());
                mControlWriter.write('\n');
                mControlWriter.flush();
            } catch (Exception e) {
                Log.w(TAG, "Keyframe request failed", e);
            }
        }
    }

    private static String describeBye(String reason) {
        switch (reason) {
            case "version":
                return "Host version is too old, please update";
            case "code":
                return "Pairing code is incorrect";
            case "busy":
                return "Host already has a viewer";
            default:
                return "Disconnected: " + reason;
        }
    }

    private void closeSocket() {
        mConnected = false;
        mPingRunning = false;
        if (mPingThread != null) {
            mPingThread.interrupt();
            mPingThread = null;
        }
        stopControlSender();
        stopVideo();

        final Socket socket;
        synchronized (mLock) {
            socket = mSocket;
            mSocket = null;
        }
        synchronized (mControlLock) {
            mControlWriter = null;
        }
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
        if (mUdpSocket != null) {
            try {
                mUdpSocket.close();
            } catch (Exception ignored) {
            }
            mUdpSocket = null;
        }
    }

    private TextView text(String value, float size, int color) {
        final TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    // --- Controls menu ---

    private static final int TOUCH_SCALE_MIN = 50;
    private static final int TOUCH_SCALE_MAX = 300;

    private static final int[] CONTROLLER_PRESETS = {
        TouchControlsView.CONTROLLER_DRUM,       TouchControlsView.CONTROLLER_STICK,
        TouchControlsView.CONTROLLER_TWIN_STICK, TouchControlsView.CONTROLLER_DPAD,
        TouchControlsView.CONTROLLER_DANCE_PAD,  TouchControlsView.CONTROLLER_LIGHTGUN,
        TouchControlsView.CONTROLLER_WHEEL,      TouchControlsView.CONTROLLER_DUALSHOCK,
    };
    private static final int[] CONTROLLER_PRESET_NAMES = {
        R.string.controller_drum,  R.string.controller_stick, R.string.controller_twin_stick,
        R.string.controller_dpad,  R.string.controller_dance_pad, R.string.controller_lightgun,
        R.string.controller_wheel, R.string.controller_ds,
    };

    private LinearLayout.LayoutParams menuParams() {
        final LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(6);
        return params;
    }

    private TextView menuAction(String label) {
        final TextView view = text(label, 15.0f, 0xFFFFFFFF);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(16), dp(10), dp(16), dp(10));
        view.setBackgroundColor(0xFF232836);
        // Focusable (also in touch mode) so a gamepad's D-pad can reach the entries.
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        return view;
    }

    private void buildControlMenu(FrameLayout outer) {
        mMenuOverlay = new FrameLayout(this);
        mMenuOverlay.setVisibility(View.GONE);

        final View scrim = new View(this);
        scrim.setBackgroundColor(0xB3000000);
        scrim.setOnClickListener(v -> closeControlMenu());
        mMenuOverlay.addView(scrim, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                                FrameLayout.LayoutParams.MATCH_PARENT));

        mMenuPanel = new LinearLayout(this);
        mMenuPanel.setOrientation(LinearLayout.VERTICAL);
        mMenuPanel.setBackgroundColor(0xFF171A21);
        mMenuPanel.setPadding(dp(16), dp(20), dp(16), dp(20));
        mMenuOverlay.addView(mMenuPanel,
                             new FrameLayout.LayoutParams(dp(300), FrameLayout.LayoutParams.MATCH_PARENT,
                                                          Gravity.START));

        final ScrollView scroll = new ScrollView(this);
        final LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(content);
        mMenuPanel.addView(scroll,
                           new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        content.addView(text("Remote Play", 24.0f, 0xFFFFFFFF));

        mStatus = text("Scanning for hosts…", 14.0f, 0xFFB8C4D8);
        mStatus.setPadding(0, dp(4), 0, dp(8));
        content.addView(mStatus);

        final TextView scan = menuAction("Scan");
        scan.setOnClickListener(v -> restartDiscovery());
        content.addView(scan, menuParams());

        // Discovered hosts; tapping one asks for its pairing code.
        mHostList = new LinearLayout(this);
        mHostList.setOrientation(LinearLayout.VERTICAL);
        mHostList.setPadding(0, dp(4), 0, dp(4));
        content.addView(mHostList);

        final TextView manual = menuAction("Manual connect");
        manual.setOnClickListener(v -> showManualConnectDialog());
        content.addView(manual, menuParams());

        final TextView disconnect = menuAction("Disconnect");
        disconnect.setOnClickListener(v -> {
            closeSocket();
            setVideoVisible(false);
            mStatus.setText("Disconnected");
        });
        content.addView(disconnect, menuParams());

        final TextView controllerTitle = text("Controller type", 14.0f, 0xFFB8C4D8);
        controllerTitle.setPadding(0, dp(16), 0, 0);
        content.addView(controllerTitle);
        for (int i = 0; i < CONTROLLER_PRESETS.length; i++) {
            final int preset = CONTROLLER_PRESETS[i];
            final TextView presetButton = menuAction(getString(CONTROLLER_PRESET_NAMES[i]));
            presetButton.setOnClickListener(v -> setControllerPreset(preset));
            mPresetButtons.add(presetButton);
            content.addView(presetButton, menuParams());
        }

        mTouchSizeLabel = text("", 14.0f, 0xFFB8C4D8);
        mTouchSizeLabel.setPadding(0, dp(20), 0, 0);
        content.addView(mTouchSizeLabel);

        final SeekBar sizeBar = new SeekBar(this);
        sizeBar.setMax(TOUCH_SCALE_MAX - TOUCH_SCALE_MIN);
        sizeBar.setProgress(
            Math.max(TOUCH_SCALE_MIN, Math.min(TOUCH_SCALE_MAX, Prefs.getTouchScale(this))) - TOUCH_SCALE_MIN);
        sizeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                setTouchSize(TOUCH_SCALE_MIN + progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        content.addView(sizeBar);
        updateTouchSizeLabel();

        final TextView editControls = menuAction("Edit Controls");
        editControls.setOnClickListener(v -> startEditingControls());
        content.addView(editControls, menuParams());

        mHapticsButton = menuAction("");
        mHapticsButton.setOnClickListener(v -> toggleHaptics());
        content.addView(mHapticsButton, menuParams());
        updateHapticsButton();

        final TextView close = menuAction("Close");
        close.setOnClickListener(v -> closeControlMenu());
        content.addView(close, menuParams());

        updatePresetButtons();

        outer.addView(mMenuOverlay, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                                                                 FrameLayout.LayoutParams.MATCH_PARENT));
    }

    private void setVideoVisible(boolean visible) {
        mVideoContainer.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (mHint != null)
            mHint.setVisibility(visible ? View.GONE : View.VISIBLE);
    }

    private void openControlMenu() {
        if (mMenuOverlay == null || mMenuOverlay.getVisibility() == View.VISIBLE)
            return;
        // The layout editor owns the screen until it is done.
        if (mEditBar != null && mEditBar.getVisibility() == View.VISIBLE)
            return;

        mMenuOverlay.setVisibility(View.VISIBLE);
        final int panelWidth = mMenuPanel.getWidth() > 0 ? mMenuPanel.getWidth() : dp(300);
        mMenuPanel.setTranslationX(-panelWidth);
        mMenuPanel.animate().translationX(0.0f).setDuration(200).start();
    }

    /** Opens the controls menu when the touch starts at the left edge and moves right. */
    private boolean handleEdgeSwipe(View view, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mEdgeSwipeStartX = event.getX();
                mEdgeSwipeStartY = event.getY();
                return true;
            case MotionEvent.ACTION_UP: {
                final float dx = event.getX() - mEdgeSwipeStartX;
                final float dy = event.getY() - mEdgeSwipeStartY;
                if (dx > dp(40) && Math.abs(dy) < dp(80))
                    openControlMenu();
                return true;
            }
            default:
                return true;
        }
    }

    private void closeControlMenu() {
        if (mMenuOverlay == null || mMenuOverlay.getVisibility() != View.VISIBLE)
            return;

        final int panelWidth = mMenuPanel.getWidth() > 0 ? mMenuPanel.getWidth() : dp(300);
        mMenuPanel.animate()
            .translationX(-panelWidth)
            .setDuration(180)
            .withEndAction(() -> mMenuOverlay.setVisibility(View.GONE))
            .start();
    }

    private void setControllerPreset(int preset) {
        final int previous = mControllerPreset;
        mControllerPreset = preset;
        mPresetOverridden = true;
        if (mTouchControls != null) {
            if (preset != TouchControlsView.CONTROLLER_CUSTOM && preset != previous) {
                mTouchControls.switchControllerPreset(preset);
                if (mTouchGameId != null && !mTouchGameId.isEmpty()) {
                    Prefs.setTouchLayout(this, mTouchGameId, true, null);
                    Prefs.setTouchLayout(this, mTouchGameId, false, null);
                    Prefs.setTouchLayout(this, mTouchGameId, isLandscape(),
                                         mTouchControls.serializeLayout());
                }
            } else {
                mTouchControls.applyControllerPreset(preset);
            }
        }
        updatePresetButtons();
    }

    // --- Touch layout editor ---

    private LinearLayout buildEditBar() {
        final LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(0xE6171A21);
        bar.setPadding(dp(12), dp(6), dp(12), dp(6));
        // Keep touches on the bar from reaching the controls behind it.
        bar.setClickable(true);

        // Row 1: selected control, hide/show, done.
        final LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL);
        mEditSizeLabel = text("", 13.0f, 0xFFFFFFFF);
        mEditSizeLabel.setSingleLine(true);
        mEditSizeLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row1.addView(mEditSizeLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        mEditVisibilityButton = editBarButton(getString(R.string.edit_hide), this::toggleEditingVisibility);
        row1.addView(mEditVisibilityButton, editBarParams());
        row1.addView(editBarButton(getString(R.string.done), this::finishEditingControls), editBarParams());
        bar.addView(row1, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                       LinearLayout.LayoutParams.WRAP_CONTENT));

        // Row 2: size and reserved margin.
        final LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL);
        row2.addView(text(getString(R.string.edit_size), 12.0f, 0xFFB8C4D8), editBarParams());
        row2.addView(editBarButton("-", () -> adjustEditingScale(-0.1f)), editBarParams());
        row2.addView(editBarButton("+", () -> adjustEditingScale(0.1f)), editBarParams());
        row2.addView(text(getString(R.string.edit_margin), 12.0f, 0xFFB8C4D8), editBarParams());
        row2.addView(editBarButton("-", () -> adjustEditingMargin(-0.1f)), editBarParams());
        row2.addView(editBarButton("+", () -> adjustEditingMargin(0.1f)), editBarParams());
        bar.addView(row2, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                                                       LinearLayout.LayoutParams.WRAP_CONTENT));
        return bar;
    }

    private TextView editBarButton(String label, Runnable action) {
        final TextView button = text(label, 13.0f, 0xFFFFFFFF);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(14), dp(6), dp(14), dp(6));
        button.setBackgroundColor(0xFF232836);
        button.setFocusable(true);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private LinearLayout.LayoutParams editBarParams() {
        final LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        params.leftMargin = dp(6);
        return params;
    }

    private void startEditingControls() {
        closeControlMenu();
        mVideoContainerBeforeEdit = mVideoContainer.getVisibility();
        mVideoContainer.setVisibility(View.VISIBLE);
        mHint.setVisibility(View.GONE);
        mTouchControls.setVisibility(View.VISIBLE);
        // Only the controls of the currently shown preset are editable.
        mTouchControls.setEditPreset(mControllerPreset);
        mTouchControls.setMappingMode(false);
        mTouchControls.setEditMode(true);
        mEditBar.setVisibility(View.VISIBLE);
        updateEditSizeLabel();
    }

    private void finishEditingControls() {
        Prefs.setTouchLayout(this, mTouchGameId, isLandscape(), mTouchControls.serializeLayout());
        mTouchControls.setEditMode(false);
        mEditBar.setVisibility(View.GONE);
        mVideoContainer.setVisibility(mVideoContainerBeforeEdit);
        mHint.setVisibility((mVideoContainerBeforeEdit == View.VISIBLE) ? View.GONE : View.VISIBLE);
        openControlMenu();
    }

    private void updateEditSizeLabel() {
        final int button = (mTouchControls != null) ? mTouchControls.getSelectedButton() : -1;
        if (button < 0) {
            mEditSizeLabel.setText(R.string.edit_select_hint);
            mEditVisibilityButton.setEnabled(false);
            return;
        }

        mEditSizeLabel.setText(getString(R.string.edit_size_label, TouchControlsView.controlName(button),
                                         Math.round(mTouchControls.getSelectedScale() * 100.0f),
                                         Math.round(mTouchControls.getControlAlpha(button) * 100.0f),
                                         Math.round(mTouchControls.getControlMargin(button) * 100.0f)));
        mEditVisibilityButton.setEnabled(true);
        mEditVisibilityButton.setText(mTouchControls.isControlVisible(button) ? R.string.edit_hide :
                                                                                R.string.edit_show);
    }

    private void toggleEditingVisibility() {
        final int button = mTouchControls.getSelectedButton();
        if (button < 0)
            return;
        mTouchControls.setControlVisible(button, !mTouchControls.isControlVisible(button));
        updateEditSizeLabel();
    }

    private void adjustEditingScale(float delta) {
        mTouchControls.adjustSelectedScale(delta);
        updateEditSizeLabel();
    }

    private void adjustEditingMargin(float delta) {
        final int button = mTouchControls.getSelectedButton();
        if (button < 0)
            return;
        mTouchControls.adjustControlMargin(button, delta);
        updateEditSizeLabel();
    }

    private void updatePresetButtons() {
        for (int i = 0; i < mPresetButtons.size(); i++) {
            final boolean selected = (CONTROLLER_PRESETS[i] == mControllerPreset);
            mPresetButtons.get(i).setBackgroundColor(selected ? 0xFF2F6FED : 0xFF232836);
        }
    }

    private void setTouchSize(int percent) {
        final int value = Math.max(TOUCH_SCALE_MIN, Math.min(TOUCH_SCALE_MAX, percent));
        Prefs.setTouchScale(this, value);
        if (mTouchControls != null)
            mTouchControls.setControlScale(value / 100.0f);
        updateTouchSizeLabel();
    }

    private void updateTouchSizeLabel() {
        if (mTouchSizeLabel != null)
            mTouchSizeLabel.setText("Touch size: " + Prefs.getTouchScale(this) + "%");
    }

    private void toggleHaptics() {
        Prefs.setHaptics(this, !Prefs.getHaptics(this));
        updateHapticsButton();
    }

    private void updateHapticsButton() {
        if (mHapticsButton != null)
            mHapticsButton.setText(getString(Prefs.getHaptics(this) ? R.string.menu_haptics_on :
                                                                     R.string.menu_haptics_off));
    }

    // --- Input forwarding ---

    /** Sends the touch overlay's pad events to the host. */
    private final class RemoteInputSink implements TouchControlsView.InputSink {
        @Override
        public void setButton(int index, boolean pressed) {
            try {
                sendControl(new JSONObject().put("t", RemotePlayProtocol.MSG_PAD)
                                    .put("c", getViewerController()).put("b", index).put("down", pressed));
            } catch (JSONException e) {
                Log.w(TAG, "pad button send failed", e);
            }
        }

        @Override
        public void setAxis(int index, float value) {
            try {
                sendControl(new JSONObject().put("t", RemotePlayProtocol.MSG_PAD_AXIS)
                                    .put("c", getViewerController()).put("a", index).put("v", (double) value));
            } catch (JSONException e) {
                Log.w(TAG, "pad axis send failed", e);
            }
        }

        @Override
        public void setPointerPosition(float x, float y) {
            try {
                sendControl(new JSONObject().put("t", RemotePlayProtocol.MSG_POINTER)
                                    .put("x", (double) x).put("y", (double) y));
            } catch (JSONException e) {
                Log.w(TAG, "pointer send failed", e);
            }
        }
    }

    private boolean isLandscape() {
        return getResources().getConfiguration().orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE;
    }

    private static final int[] FORWARDED_AXES = {MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z,
                                                  MotionEvent.AXIS_RZ, MotionEvent.AXIS_LTRIGGER,
                                                  MotionEvent.AXIS_RTRIGGER};

    private int getViewerController() {
        return Prefs.getPlayAsP2(this) ? 2 : 1;
    }

    private void sendControl(JSONObject message) {
        if (mControlSenderRunning)
            mControlQueue.offer(message);
    }

    private void startControlSender() {
        mControlSenderRunning = true;
        mControlSenderThread = new Thread(this::runControlSender, "RemotePlayControlOut");
        mControlSenderThread.start();
    }

    private void runControlSender() {
        while (mControlSenderRunning || !mControlQueue.isEmpty()) {
            final JSONObject message;
            try {
                message = mControlQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }
            if (message == null)
                continue;

            synchronized (mControlLock) {
                if (mControlWriter == null)
                    continue;
                try {
                    mControlWriter.write(message.toString());
                    mControlWriter.write('\n');
                    mControlWriter.flush();
                } catch (Exception e) {
                    Log.w(TAG, "control send failed", e);
                }
            }
        }
    }

    private void stopControlSender() {
        mControlSenderRunning = false;
        if (mControlSenderThread != null) {
            mControlSenderThread.interrupt();
            try {
                mControlSenderThread.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            mControlSenderThread = null;
        }
        mControlQueue.clear();
    }

    private void sendKey(int keyCode, boolean down) {
        try {
            final int controller = getViewerController();
            Log.i(TAG, "sending key: player=" + controller + " code=" + keyCode + " down=" + down);
            sendControl(new JSONObject().put("t", RemotePlayProtocol.MSG_KEY)
                                .put("c", controller).put("code", keyCode).put("down", down));
        } catch (JSONException e) {
            Log.w(TAG, "key event encode failed", e);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        final int keyCode = event.getKeyCode();
        final boolean forwardable = KeyEvent.isGamepadButton(keyCode) || isDirectionKey(keyCode);

        // The viewer's own UI (host list, side menu, dialogs) gets the keys first.
        if (isUiGamepadMode() &&
            (forwardable || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER))
            return dispatchUiGamepadKey(event);

        // Otherwise they belong to the game running on the host.
        if (mConnected && forwardable) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0)
                sendKey(keyCode, true);
            else if (event.getAction() == KeyEvent.ACTION_UP)
                sendKey(keyCode, false);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private static boolean isDirectionKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return true;
            default:
                return false;
        }
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            if (mConnected && !isUiGamepadMode()) {
                try {
                    final JSONArray values = new JSONArray();
                    for (int axis : FORWARDED_AXES)
                        values.put((double) event.getAxisValue(axis));
                    sendControl(new JSONObject().put("t", RemotePlayProtocol.MSG_AXES)
                                        .put("c", getViewerController()).put("v", values));
                } catch (JSONException e) {
                    Log.w(TAG, "axis event encode failed", e);
                }
            }

            // Some pads report the D-pad as a hat axis instead of key events. It navigates
            // the viewer's UI while that has the keys, and reaches the host otherwise.
            sendHat(event.getAxisValue(MotionEvent.AXIS_HAT_X), event.getAxisValue(MotionEvent.AXIS_HAT_Y));
            return true;
        }
        return super.onGenericMotionEvent(event);
    }

    private void sendHat(float hatX, float hatY) {
        final boolean[] state = {hatY < -0.5f, hatY > 0.5f, hatX < -0.5f, hatX > 0.5f};
        final int[] buttons = {VirtualPad.UP, VirtualPad.DOWN, VirtualPad.LEFT, VirtualPad.RIGHT};
        final int[] directions = {View.FOCUS_UP, View.FOCUS_DOWN, View.FOCUS_LEFT, View.FOCUS_RIGHT};
        final boolean uiMode = isUiGamepadMode();
        for (int i = 0; i < state.length; i++) {
            if (state[i] == mHatState[i])
                continue;
            mHatState[i] = state[i];
            if (uiMode) {
                if (state[i])
                    moveUiFocus(directions[i]);
                continue;
            }
            try {
                sendControl(new JSONObject().put("t", RemotePlayProtocol.MSG_PAD)
                                    .put("c", getViewerController()).put("b", buttons[i])
                                    .put("down", state[i]));
            } catch (JSONException e) {
                Log.w(TAG, "hat event encode failed", e);
            }
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    // --- Gamepad UI navigation ---

    /** True while the viewer's own UI should receive the gamepad keys. */
    private boolean isUiGamepadMode() {
        if (!mConnected)
            return true;
        return mMenuOverlay != null && mMenuOverlay.getVisibility() == View.VISIBLE;
    }

    private void ensureUiFocus() {
        final View current = getCurrentFocus();
        if (current != null && current.isShown())
            return;
        if (current != null)
            current.clearFocus();

        if (mMenuOverlay != null && mMenuOverlay.getVisibility() == View.VISIBLE)
            focusFirst(mMenuPanel);
        else
            focusFirst(getWindow().getDecorView());
    }

    private static boolean focusFirst(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE)
            return false;
        if (view.isFocusable() && view.requestFocus())
            return true;
        if (view instanceof android.view.ViewGroup) {
            final android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (focusFirst(group.getChildAt(i)))
                    return true;
            }
        }
        return false;
    }

    private boolean moveUiFocus(int direction) {
        // Hat axes arrive as motion events, which do not leave touch mode on their own;
        // until something does, the focus system ignores most views.
        final View decor = getWindow().getDecorView();
        if (decor.isInTouchMode())
            decor.requestFocusFromTouch();

        final View focused = getCurrentFocus();
        if (focused != null) {
            final View next = focused.focusSearch(direction);
            if (next != null && next != focused && next.requestFocus())
                return true;
        }

        // Nothing in that direction (the focus can sit on a full-screen scrim): enter the
        // open menu from its first entry.
        if (mMenuOverlay != null && mMenuOverlay.getVisibility() == View.VISIBLE)
            return focusFirst(mMenuPanel);
        return focusFirst(getWindow().getDecorView());
    }

    private boolean dispatchUiGamepadKey(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN)
            ensureUiFocus();

        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_BUTTON_START:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            {
                // Drop auto-repeat so holding the button does not confirm multiple items.
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() > 0)
                    return true;

                // Let the focused Android view handle it as a normal confirm key.
                final KeyEvent confirm =
                    new KeyEvent(event.getDownTime(), event.getEventTime(), event.getAction(),
                                 KeyEvent.KEYCODE_DPAD_CENTER, event.getRepeatCount());
                return super.dispatchKeyEvent(confirm);
            }

            case KeyEvent.KEYCODE_BUTTON_B:
                if (event.getAction() == KeyEvent.ACTION_UP)
                    onBackPressed();
                return true;

            default:
            {
                final int direction = (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP) ? View.FOCUS_UP :
                                      (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_DOWN) ? View.FOCUS_DOWN :
                                      (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_LEFT) ? View.FOCUS_LEFT :
                                      (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_RIGHT) ? View.FOCUS_RIGHT :
                                                                                            -1;
                if (direction >= 0) {
                    // One move per press, not one per auto-repeat event.
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0)
                        moveUiFocus(direction);
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        }
    }

    /** Letterboxes the stream instead of stretching it to the screen. */
    private static final class AspectSurfaceView extends SurfaceView {
        private int mAspectWidth = 16;
        private int mAspectHeight = 9;

        AspectSurfaceView(Context context) {
            super(context);
        }

        void setAspect(int width, int height) {
            if (width <= 0 || height <= 0)
                return;
            mAspectWidth = width;
            mAspectHeight = height;
            requestLayout();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            int height = MeasureSpec.getSize(heightMeasureSpec);
            if (width > 0 && height > 0) {
                if (width * mAspectHeight > height * mAspectWidth)
                    width = height * mAspectWidth / mAspectHeight;
                else
                    height = width * mAspectHeight / mAspectWidth;
            }
            setMeasuredDimension(width, height);
        }
    }
}
