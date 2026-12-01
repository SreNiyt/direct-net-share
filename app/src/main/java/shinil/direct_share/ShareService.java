package shinil.direct_share;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.provider.Settings;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

public class ShareService extends Service {

    public static final String ACTION_START = "shinil.direct_share.START";
    public static final String ACTION_STOP = "shinil.direct_share.STOP";
    public static final String ACTION_STATUS = "shinil.direct_share.STATUS";
    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_RUNNING = "running";

    static volatile boolean sRunning = false;
    static volatile String sStatus = "Off";

    private static final int NOTIFICATION_ID = 1;
    private static final int MAX_GROUP_POLLS = 40;
    private static final long POLL_DELAY_MS = 500;
    private int prevSleepPolicy = -1;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WifiManager wifiManager;
    private WifiP2pManager p2pManager;
    private WifiP2pManager.Channel channel;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private volatile String subnet;
    private volatile String prevForward;
    private int polls;
    private boolean stopping;
    private boolean waitingForWifi;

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

    @Override
    public void onCreate() {
        super.onCreate();
        wifiManager = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        p2pManager = (WifiP2pManager) getSystemService(WIFI_P2P_SERVICE);
        channel = p2pManager.initialize(this, getMainLooper(), new WifiP2pManager.ChannelListener() {
            @Override
            public void onChannelDisconnected() {
                setStatus("Wi-Fi Direct channel lost. Stop and start again.");
            }
        });
        registerReceiver(wifiStateReceiver, new IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopShare(null);
        } else if (!sRunning) {
            startShare();
        }
        return START_NOT_STICKY;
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
        startForeground(NOTIFICATION_ID, buildNotification("Starting..."));
        acquireLocks();

        if (!wifiManager.isWifiEnabled()) {
            waitingForWifi = true;
            setStatus("Enabling Wi-Fi...");
            wifiManager.setWifiEnabled(true);
        } else {
            createGroup();
        }
    }

    private void setSleepPolicyNever() {
        try {
            prevSleepPolicy = Settings.System.getInt(getContentResolver(),
                    Settings.System.WIFI_SLEEP_POLICY, Settings.System.WIFI_SLEEP_POLICY_DEFAULT);
            Settings.System.putInt(getContentResolver(),
                    Settings.System.WIFI_SLEEP_POLICY, Settings.System.WIFI_SLEEP_POLICY_NEVER);
        } catch (Exception ignored) {
            // not granted or unsupported; sharing still works, just may drop with screen off
        }
    }


    private void createGroup() {
        // Remove any stale group first, so createGroup doesn't fail with BUSY.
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
        setStatus("Creating Wi-Fi Direct group...");
        p2pManager.createGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                polls = 0;
                pollGroupInfo();
            }

            @Override
            public void onFailure(int code) {
                stopShare("Group creation failed (code " + code + "). Check that Wi-Fi is on.");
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
                        onGroupReady(group.getNetworkName(), group.getPassphrase(), ip);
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

    private void onGroupReady(final String ssid, final String pass, final String ip) {
        final String sub = ip.substring(0, ip.lastIndexOf('.')) + ".0/24";
        subnet = sub;
        setStatus("Enabling routing...");

        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                String prev = null;
                try {
                    prev = RootNat.readForward();
                    ok = RootNat.enable(sub);
                } catch (Exception ignored) {
                    // ok stays false
                }
                prevForward = prev;
                final boolean success = ok;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (stopping) return;
                        if (success) {
                            setStatus("Sharing\nSSID: " + ssid + "\nPassword: " + pass);
                        } else {
                            stopShare("Routing setup failed. Check that the device is rooted and su is allowed.");
                        }
                    }
                });
            }
        }).start();
    }

    private void stopShare(final String reason) {
        if (stopping) return;
        stopping = true;
        waitingForWifi = false;
        mainHandler.removeCallbacksAndMessages(null);
        setStatus("Stopping...");

        p2pManager.removeGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
            }

            @Override
            public void onFailure(int code) {
            }
        });

        final String sub = subnet;
        final String prev = prevForward;
        new Thread(new Runnable() {
            @Override
            public void run() {
                if (sub != null) {
                    try {
                        RootNat.disable(sub, prev);
                    } catch (Exception ignored) {
                        // nothing more we can do here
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

    private void restoreSleepPolicy() {
        if (prevSleepPolicy == -1) return;
        try {
            Settings.System.putInt(getContentResolver(),
                    Settings.System.WIFI_SLEEP_POLICY, prevSleepPolicy);
        } catch (Exception ignored) {
        }
        prevSleepPolicy = -1;
    }

    private void finish(String reason) {
        releaseLocks();
        sRunning = false;
        subnet = null;
        prevForward = null;
        setStatus(reason == null ? "Off" : reason);
        stopForeground(true);
        stopSelf();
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

    /** Finds the IPv4 address of the p2p group interface (the phone's gateway for clients). */
    private static String findGroupOwnerAddress() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.getName().startsWith("p2p")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) {
            // treated as "not ready yet"
        }
        return null;
    }

    private void setStatus(String text) {
        sStatus = text;
        Intent i = new Intent(ACTION_STATUS);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_STATUS, text);
        i.putExtra(EXTRA_RUNNING, sRunning);
        sendBroadcast(i);

        if (sRunning) {
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                    .notify(NOTIFICATION_ID, buildNotification(text));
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
