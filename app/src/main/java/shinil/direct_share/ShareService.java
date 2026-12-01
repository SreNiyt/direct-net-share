package shinil.direct_share;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

public class ShareService extends Service {

    public static final String ACTION_START = "shinil.direct_share.START";
    public static final String ACTION_STOP = "shinil.direct_share.STOP";
    public static final String ACTION_STATUS = "shinil.direct_share.STATUS";

    // Read by MainActivity. Written on the main thread.
    static volatile boolean sRunning = false;
    static volatile String sState = "Off";
    static volatile String sSsid = "";
    static volatile String sPass = "";
    static volatile int sClients = 0;

    private static final String PREFS = "share_state";
    private static final String KEY_FWD = "prev_forward";
    private static final String KEY_SLEEP = "prev_sleep";

    // Serializes root commands so Stop can't race with a Start still setting up.
    private static final Object ROOT_LOCK = new Object();

    private static final int NOTIFICATION_ID = 1;
    private static final int MAX_GROUP_POLLS = 40;
    private static final long POLL_DELAY_MS = 500;
    private static final long CLIENT_REFRESH_MS = 5000;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WifiManager wifiManager;
    private WifiP2pManager p2pManager;
    private WifiP2pManager.Channel channel;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private String subnet;
    private volatile boolean stopping;
    private boolean waitingForWifi;
    private int polls;

    private final BroadcastReceiver wifiStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN);
            if (state == WifiManager.WIFI_STATE_ENABLED && waitingForWifi) {
                waitingForWifi = false;
                createGroup();
            }
        }
    };

    private final Runnable clientRefresh = new Runnable() {
        @Override
        public void run() {
            if (stopping || !sRunning) return;
            p2pManager.requestGroupInfo(channel, new WifiP2pManager.GroupInfoListener() {
                @Override
                public void onGroupInfoAvailable(WifiP2pGroup group) {
                    if (group != null && group.isGroupOwner()) {
                        int n = group.getClientList().size();
                        if (n != sClients) {
                            sClients = n;
                            notifyUi();
                        }
                    }
                }
            });
            mainHandler.postDelayed(this, CLIENT_REFRESH_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        wifiManager = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        p2pManager = (WifiP2pManager) getSystemService(WIFI_P2P_SERVICE);
        channel = p2pManager.initialize(this, getMainLooper(), new WifiP2pManager.ChannelListener() {
            @Override
            public void onChannelDisconnected() {
                if (sRunning) stopShare("Wi-Fi Direct channel lost. Start again.");
            }
        });
        registerReceiver(wifiStateReceiver, new IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopShare(null);
        } else if (!sRunning) {
            startShare();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        unregisterReceiver(wifiStateReceiver);
        releaseLocks();
        super.onDestroy();
    }

    private void startShare() {
        sRunning = true;
        stopping = false;
        waitingForWifi = false;
        sSsid = "";
        sPass = "";
        sClients = 0;

        startForeground(NOTIFICATION_ID, buildNotification("Starting..."));
        acquireLocks();
        setSleepPolicyNever();

        if (!wifiManager.isWifiEnabled()) {
            waitingForWifi = true;
            setState("Enabling Wi-Fi...");
            wifiManager.setWifiEnabled(true);
        } else {
            createGroup();
        }
    }

    private void createGroup() {
        // Remove any stale group first so createGroup doesn't fail with BUSY.
        p2pManager.removeGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                doCreateGroup();
            }

            @Override
            public void onFailure(int code) {
                doCreateGroup();
            }
        });
    }

    private void doCreateGroup() {
        if (stopping) return;
        setState("Creating Wi-Fi Direct group...");
        p2pManager.createGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                polls = 0;
                pollGroupInfo();
            }

            @Override
            public void onFailure(int code) {
                stopShare("Group creation failed (code " + code + "). Is Wi-Fi on?");
            }
        });
    }

    private void pollGroupInfo() {
        p2pManager.requestGroupInfo(channel, new WifiP2pManager.GroupInfoListener() {
            @Override
            public void onGroupInfoAvailable(WifiP2pGroup group) {
                if (stopping) return;
                if (group != null && group.isGroupOwner()) {
                    String ip = findGroupOwnerAddress();
                    if (ip != null) {
                        onGroupReady(group.getNetworkName(), group.getPassphrase(),
                                ip, group.getClientList().size());
                        return;
                    }
                }
                retryPoll();
            }
        });
    }

    private void retryPoll() {
        if (++polls > MAX_GROUP_POLLS) {
            stopShare("Timed out waiting for the Wi-Fi Direct group.");
            return;
        }
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!stopping) pollGroupInfo();
            }
        }, POLL_DELAY_MS);
    }

    private void onGroupReady(final String ssid, final String pass, String ip, int clients) {
        sSsid = ssid;
        sPass = pass;
        sClients = clients;
        subnet = ip.substring(0, ip.lastIndexOf('.')) + ".0/24";
        final String sub = subnet;
        setState("Enabling routing...");

        new Thread(new Runnable() {
            @Override
            public void run() {
                final boolean ok = enableRouting(sub);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (stopping) return;
                        if (ok) {
                            setState("Sharing");
                            mainHandler.postDelayed(clientRefresh, CLIENT_REFRESH_MS);
                        } else {
                            stopShare("Routing setup failed. Check root and su permission.");
                        }
                    }
                });
            }
        }).start();
    }

    private boolean enableRouting(String sub) {
        synchronized (ROOT_LOCK) {
            if (stopping) return false;
            try {
                SharedPreferences p = prefs();
                // Save the original value only once, so a restart after a kill
                // doesn't overwrite it with our own "1".
                if (!p.contains(KEY_FWD)) {
                    String cur = RootNat.readForward();
                    p.edit().putString(KEY_FWD, cur == null ? "" : cur).apply();
                }
                return RootNat.enable(sub);
            } catch (Exception e) {
                return false;
            }
        }
    }

    private void stopShare(final String reason) {
        if (stopping) return;
        stopping = true;
        waitingForWifi = false;
        mainHandler.removeCallbacksAndMessages(null);
        setState("Stopping...");

        p2pManager.removeGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
            }

            @Override
            public void onFailure(int code) {
            }
        });

        final String sub = subnet;
        new Thread(new Runnable() {
            @Override
            public void run() {
                synchronized (ROOT_LOCK) {
                    if (sub != null) {
                        try {
                            RootNat.disable(sub, savedForward());
                        } catch (Exception ignored) {
                            // nothing more we can do here
                        }
                    }
                }
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        finish(reason);
                    }
                });
            }
        }).start();
    }

    private void finish(String reason) {
        restoreSleepPolicy();
        prefs().edit().clear().apply();
        releaseLocks();
        sRunning = false;
        subnet = null;
        sSsid = "";
        sPass = "";
        sClients = 0;
        setState(reason == null ? "Off" : reason);
        stopForeground(true);
        stopSelf();
    }

    private String savedForward() {
        String v = prefs().getString(KEY_FWD, "");
        return v.length() == 0 ? null : v;
    }

    private void setSleepPolicyNever() {
        SharedPreferences p = prefs();
        try {
            int cur = Settings.System.getInt(getContentResolver(),
                    Settings.System.WIFI_SLEEP_POLICY, Settings.System.WIFI_SLEEP_POLICY_DEFAULT);
            if (!p.contains(KEY_SLEEP)) {
                p.edit().putInt(KEY_SLEEP, cur).apply();
            }
            Settings.System.putInt(getContentResolver(),
                    Settings.System.WIFI_SLEEP_POLICY, Settings.System.WIFI_SLEEP_POLICY_NEVER);
        } catch (Exception ignored) {
            // not granted; sharing still works, but may drop with the screen off
        }
    }

    private void restoreSleepPolicy() {
        SharedPreferences p = prefs();
        if (!p.contains(KEY_SLEEP)) return;
        try {
            Settings.System.putInt(getContentResolver(), Settings.System.WIFI_SLEEP_POLICY,
                    p.getInt(KEY_SLEEP, Settings.System.WIFI_SLEEP_POLICY_DEFAULT));
        } catch (Exception ignored) {
        }
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void acquireLocks() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DirectNetShare:cpu");
        }
        if (!wakeLock.isHeld()) wakeLock.acquire();

        if (wifiLock == null) {
            wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "DirectNetShare:wifi");
            wifiLock.setReferenceCounted(false);
        }
        if (!wifiLock.isHeld()) wifiLock.acquire();
    }

    private void releaseLocks() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    }

    /** IPv4 address of the p2p group interface (the phone's gateway for clients). */
    private static String findGroupOwnerAddress() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.getName().startsWith("p2p")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void setState(String text) {
        sState = text;
        notifyUi();
    }

    private String summary() {
        return sSsid.length() == 0 ? sState : "Connected clients: " + sClients;
    }

    private void notifyUi() {
        Intent i = new Intent(ACTION_STATUS);
        i.setPackage(getPackageName());
        sendBroadcast(i);

        if (sRunning) {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                    .notify(NOTIFICATION_ID, buildNotification(summary()));
        }
    }

    private Notification buildNotification(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), 0);
        return new Notification.Builder(this)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Direct Net Share")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }
}
