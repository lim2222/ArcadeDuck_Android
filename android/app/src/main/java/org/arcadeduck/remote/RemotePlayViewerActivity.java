// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only

package org.arcadeduck.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** Discovers and connects to a Remote Play host. v1 only shows the control-channel status. */
public final class RemotePlayViewerActivity extends Activity {
    private static final String TAG = "RemotePlayViewer";

    private final Object mLock = new Object();
    private NsdManager mNsdManager;
    private NsdManager.DiscoveryListener mDiscoveryListener;
    private LinearLayout mHostList;
    private TextView mStatus;
    private Socket mSocket;
    private Thread mReadThread;
    private volatile boolean mConnected;
    private final java.util.Set<String> mHostKeys = new java.util.HashSet<>();
    private final java.util.Set<String> mResolving = new java.util.HashSet<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(20));
        root.setBackgroundColor(0xFF101217);

        final TextView title = text("Remote Play Viewer", 24.0f, 0xFFFFFFFF);
        root.addView(title);
        mStatus = text("Searching for hosts…", 14.0f, 0xFFB8C4D8);
        mStatus.setPadding(0, dp(8), 0, dp(12));
        root.addView(mStatus);

        final LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        final Button scan = button("Scan");
        scan.setOnClickListener(v -> restartDiscovery());
        actions.addView(scan);
        final Button manual = button("Manual connect");
        manual.setOnClickListener(v -> showManualConnectDialog());
        actions.addView(manual);
        final Button disconnect = button("Disconnect");
        disconnect.setOnClickListener(v -> {
            closeSocket();
            mStatus.setText("Disconnected");
        });
        actions.addView(disconnect);
        root.addView(actions);

        final ScrollView scroll = new ScrollView(this);
        mHostList = new LinearLayout(this);
        mHostList.setOrientation(LinearLayout.VERTICAL);
        mHostList.setPadding(0, dp(12), 0, dp(12));
        scroll.addView(mHostList);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f));

        setContentView(root);
        restartDiscovery();
    }

    @Override
    protected void onDestroy() {
        stopDiscovery();
        closeSocket();
        super.onDestroy();
    }

    private void restartDiscovery() {
        stopDiscovery();
        if (!mConnected) {
            mHostList.removeAllViews();
            mHostKeys.clear();
            mStatus.setText("Scanning for hosts…");
        }

        mNsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);
        if (mNsdManager == null) {
            mStatus.setText("DNS-SD is not available");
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

        final String host = address.getHostAddress();
        final int port = info.getPort();
        if (!mHostKeys.add(host + ":" + port))
            return;

        final String label = info.getServiceName() + "\n" + host + ":" + port;
        final TextView entry = text(label, 15.0f, 0xFFFFFFFF);
        entry.setPadding(dp(12), dp(12), dp(12), dp(12));
        entry.setOnClickListener(v -> showPairingDialog(host, port));
        mHostList.addView(entry);
        if (!mConnected)
            mStatus.setText("Tap a host, then enter its pairing code");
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
        mStatus.setText("Connecting to " + host + ":" + port + "…");

        final Thread thread = new Thread(() -> {
            try {
                final Socket socket = new Socket(host, port);
                socket.setTcpNoDelay(true);
                synchronized (mLock) {
                    mSocket = socket;
                }

                final BufferedWriter writer =
                    new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                final JSONObject hello = new JSONObject();
                hello.put("t", RemotePlayProtocol.MSG_HELLO);
                hello.put("v", RemotePlayProtocol.VERSION);
                hello.put("code", code);
                writer.write(hello.toString());
                writer.write('\n');
                writer.flush();

                final BufferedReader reader =
                    new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    final JSONObject message = new JSONObject(line);
                    final String type = message.optString("t", "");
                    if (RemotePlayProtocol.MSG_ACCEPT.equals(type)) {
                        mConnected = true;
                        runOnUiThread(() -> mStatus.setText("Connected as player 2"));
                    } else if (RemotePlayProtocol.MSG_BYE.equals(type)) {
                        final String reason = message.optString("reason", "");
                        mConnected = false;
                        runOnUiThread(() -> mStatus.setText(describeBye(reason)));
                        break;
                    }
                }
            } catch (Exception e) {
                mConnected = false;
                runOnUiThread(() -> mStatus.setText("Connection failed: " + e.getMessage()));
            } finally {
                closeSocket();
            }
        }, "RemotePlayViewerConnect");
        mReadThread = thread;
        thread.start();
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
        final Socket socket;
        synchronized (mLock) {
            socket = mSocket;
            mSocket = null;
        }
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private TextView text(String value, float size, int color) {
        final TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private Button button(String label) {
        final Button button = new Button(this);
        button.setText(label);
        final LinearLayout.LayoutParams params =
            new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                                          LinearLayout.LayoutParams.WRAP_CONTENT);
        params.rightMargin = dp(8);
        button.setLayoutParams(params);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
