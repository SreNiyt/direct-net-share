package shinil.direct_share;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private TextView statusView;
    private TextView ssidView;
    private TextView passView;
    private TextView clientsView;
    private Button copyButton;
    private Button toggleButton;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            render();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(24);
        root.setPadding(pad, pad, pad, pad);

        addText(root, 22, true, 0).setText("Direct Net Share");
        statusView = addText(root, 14, false, 16);
        ssidView = addText(root, 18, true, 32);
        passView = addText(root, 18, false, 8);
        passView.setTypeface(Typeface.MONOSPACE);
        clientsView = addText(root, 14, false, 16);

        copyButton = new Button(this);
        copyButton.setText("Copy password");
        copyButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setText(ShareService.sPass);
                Toast.makeText(MainActivity.this, "Password copied", Toast.LENGTH_SHORT).show();
            }
        });
        root.addView(copyButton, buttonParams(dp(16)));

        toggleButton = new Button(this);
        toggleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(MainActivity.this, ShareService.class);
                i.setAction(ShareService.sRunning ? ShareService.ACTION_STOP : ShareService.ACTION_START);
                startService(i);
            }
        });
        root.addView(toggleButton, buttonParams(dp(24)));

        setContentView(root);
    }

    @Override
    protected void onStart() {
        super.onStart();
        registerReceiver(statusReceiver, new IntentFilter(ShareService.ACTION_STATUS));
        render();
    }

    @Override
    protected void onStop() {
        unregisterReceiver(statusReceiver);
        super.onStop();
    }

    private void render() {
        boolean running = ShareService.sRunning;
        boolean ready = running && ShareService.sSsid.length() > 0;

        statusView.setText(ShareService.sState);
        ssidView.setText(ready ? "SSID: " + ShareService.sSsid : "");
        passView.setText(ready ? "Password: " + ShareService.sPass : "");
        clientsView.setText(ready ? "Connected clients: " + ShareService.sClients : "");
        copyButton.setVisibility(ready ? View.VISIBLE : View.GONE);
        toggleButton.setText(running ? "Stop sharing" : "Start sharing");
    }

    private TextView addText(LinearLayout parent, int sp, boolean bold, int topDp) {
        TextView tv = new TextView(this);
        tv.setTextSize(sp);
        tv.setGravity(Gravity.CENTER);
        if (bold) tv.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topDp);
        parent.addView(tv, lp);
        return tv;
    }

    private LinearLayout.LayoutParams buttonParams(int topPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topPx;
        return lp;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
