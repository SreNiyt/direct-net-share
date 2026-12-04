package shinil.direct_share;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private TextView statusView;
    private EditText dnsView;
    private Button toggleButton;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            render(intent.getStringExtra(ShareService.EXTRA_STATUS),
                    intent.getBooleanExtra(ShareService.EXTRA_RUNNING, false));
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        statusView = new TextView(this);
        statusView.setGravity(Gravity.CENTER);
        statusView.setTextSize(18);
        root.addView(statusView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dnsView = new EditText(this);
        dnsView.setHint("DNS server (IP or hostname)");
        dnsView.setSingleLine(true);
        dnsView.setText(getSharedPreferences(ShareService.DNS_PREFS, MODE_PRIVATE)
                .getString(ShareService.KEY_DNS, ShareService.DEFAULT_DNS));
        root.addView(dnsView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button saveButton = new Button(this);
        saveButton.setText("Save DNS");
        saveButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveDns();
            }
        });
        root.addView(saveButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        toggleButton = new Button(this);
        toggleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(MainActivity.this, ShareService.class);
                i.setAction(ShareService.sRunning ? ShareService.ACTION_STOP : ShareService.ACTION_START);
                startService(i);
            }
        });
        root.addView(toggleButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        render(ShareService.sStatus, ShareService.sRunning);
    }

    @Override
    protected void onStart() {
        super.onStart();
        registerReceiver(statusReceiver, new IntentFilter(ShareService.ACTION_STATUS));
        render(ShareService.sStatus, ShareService.sRunning);
    }

    @Override
    protected void onStop() {
        unregisterReceiver(statusReceiver);
        super.onStop();
    }

    private void saveDns() {
        String value = dnsView.getText().toString().trim();
        if (value.length() == 0) {
            value = ShareService.DEFAULT_DNS;
        }
        if (!value.matches("[A-Za-z0-9.-]+(:\\d{1,5})?")) {
            Toast.makeText(this, "Enter an IP or hostname, optionally with :port",
                    Toast.LENGTH_LONG).show();
            return;
        }
        getSharedPreferences(ShareService.DNS_PREFS, MODE_PRIVATE).edit()
                .putString(ShareService.KEY_DNS, value).apply();
        dnsView.setText(value);
        Toast.makeText(this, "Saved. Stop and start sharing to apply.", Toast.LENGTH_SHORT).show();
    }

    private void render(String text, boolean running) {
        statusView.setText(text == null ? "" : text);
        toggleButton.setText(running ? "Stop sharing" : "Start sharing");
    }
}
