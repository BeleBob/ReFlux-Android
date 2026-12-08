package io.openflux.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.security.cert.Certificate;
import java.util.List;

/**
 * The filtered network screen: the proxy and the certificate roots such a
 * network needs, applied when a connection starts (see SchoolNetwork).
 */
public final class SchoolActivity extends Activity {
    private static final int CERT_REQUEST = 4101;

    private FlowStyle ui;
    private TextView networkNow, rememberedText, statusText, importedText;
    private EditText proxyInput;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        ui = new FlowStyle(this);
        ui.applyWindow();
        buildPage();
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
    }

    private void buildPage() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(ui.background);
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setPadding(dp(20), dp(16), dp(20), dp(20));
        root.addView(shell, new FrameLayout.LayoutParams(-1, -1));
        shell.addView(buildHeader(), new LinearLayout.LayoutParams(-1, dp(54)));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(-1, 0, 1f);
        scrollParams.topMargin = dp(16);
        shell.addView(scroll, scrollParams);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(page);

        page.addView(paragraph(getString(R.string.school_intro)));

        Switch enable = switchRow(page, getString(R.string.school_enable));
        enable.setChecked(SchoolNetwork.enabled(this));
        enable.setOnCheckedChangeListener((button, checked) -> {
            SchoolNetwork.setEnabled(this, checked);
            applyNow(false);
            refresh();
        });

        Switch onlyListed = switchRow(page, getString(R.string.school_only_listed));
        onlyListed.setChecked(SchoolNetwork.onlyListed(this));
        onlyListed.setOnCheckedChangeListener((button, checked) -> {
            SchoolNetwork.setOnlyListed(this, checked);
            applyNow(false);
            refresh();
        });

        networkNow = paragraph("");
        page.addView(networkNow);
        page.addView(secondaryButton(getString(R.string.school_remember), view -> {
            if (SchoolNetwork.currentNetworkKey(this).isEmpty()) {
                Toast.makeText(this, getString(R.string.school_network_none), Toast.LENGTH_SHORT).show();
                return;
            }
            SchoolNetwork.rememberCurrentNetwork(this);
            applyNow(false);
            refresh();
        }), buttonParams());
        rememberedText = paragraph("");
        page.addView(rememberedText);
        page.addView(secondaryButton(getString(R.string.school_forget), view -> {
            SchoolNetwork.forgetNetworks(this);
            applyNow(false);
            refresh();
        }), buttonParams());

        Switch systemProxy = switchRow(page, getString(R.string.school_proxy_system));
        systemProxy.setChecked(SchoolNetwork.systemProxy(this));
        proxyInput = input(getString(R.string.school_proxy_hint), SchoolNetwork.manualProxy(this));
        proxyInput.setOnFocusChangeListener((view, focused) -> {
            if (!focused) {
                SchoolNetwork.setManualProxy(this, proxyInput.getText().toString());
                applyNow(false);
                refresh();
            }
        });
        page.addView(proxyInput, fieldParams());
        systemProxy.setOnCheckedChangeListener((button, checked) -> {
            SchoolNetwork.setSystemProxy(this, checked);
            proxyInput.setVisibility(checked ? View.GONE : View.VISIBLE);
            applyNow(false);
            refresh();
        });
        proxyInput.setVisibility(systemProxy.isChecked() ? View.GONE : View.VISIBLE);

        sectionLabel(page, getString(R.string.school_certificates));
        importedText = paragraph("");
        page.addView(importedText);
        page.addView(secondaryButton(getString(R.string.school_cert_add), view -> pickCertificate()), buttonParams());
        page.addView(secondaryButton(getString(R.string.school_cert_remove), view -> {
            SchoolNetwork.setImportedCA(this, "");
            applyNow(false);
            refresh();
        }), buttonParams());

        statusText = paragraph("");
        page.addView(statusText);
        page.addView(secondaryButton(getString(R.string.school_check), view -> applyNow(true)), buttonParams());

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            shell.setPadding(dp(20), dp(16) + top, dp(20), dp(20) + bottom);
            return insets;
        });
        setContentView(root);
        refresh();
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_arrow_back);
        back.setBackgroundColor(Color.TRANSPARENT);
        back.setContentDescription(getString(R.string.school_back));
        back.setOnClickListener(view -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));
        TextView title = new TextView(this);
        title.setText(R.string.settings_school);
        title.setTextSize(21);
        ui.heading(title);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, -2, 1f);
        titleParams.leftMargin = dp(8);
        header.addView(title, titleParams);
        return header;
    }

    private TextView paragraph(String value) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(14);
        ui.body(text);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(10);
        text.setLayoutParams(params);
        return text;
    }

    private EditText input(String hint, String value) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setText(value == null ? "" : value);
        input.setTextColor(ui.text);
        input.setHintTextColor(ui.hint);
        input.setTextSize(14);
        input.setSingleLine(true);
        input.setBackground(ui.rounded(ui.surface, ui.border, 9));
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        return input;
    }

    private Switch switchRow(LinearLayout parent, String title) {
        Switch row = new Switch(this);
        row.setText(title);
        row.setTextSize(14);
        row.setTextColor(ui.text);
        row.setPadding(dp(10), dp(12), dp(10), dp(12));
        row.setBackground(ui.rounded(ui.surface, ui.border, 9));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(10);
        parent.addView(row, params);
        return row;
    }

    private Button secondaryButton(String title, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        ui.secondary(button);
        button.setOnClickListener(listener);
        return button;
    }

    private void sectionLabel(LinearLayout parent, String title) {
        TextView label = new TextView(this);
        label.setText(title.toUpperCase());
        label.setTextSize(11);
        label.setTextColor(ui.hint);
        label.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(18);
        parent.addView(label, params);
    }

    private LinearLayout.LayoutParams fieldParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8);
        return params;
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(46));
        params.topMargin = dp(8);
        return params;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void refresh() {
        String key = SchoolNetwork.currentNetworkKey(this);
        networkNow.setText(key.isEmpty()
                ? getString(R.string.school_network_none)
                : getString(R.string.school_network_now, key));

        int remembered = SchoolNetwork.rememberedList(this).size();
        List<String> keys = SchoolNetwork.rememberedList(this);
        rememberedText.setText(getString(R.string.school_networks, remembered)
                + (keys.isEmpty() ? "" : "\n" + String.join("\n", keys)));

        String imported = SchoolNetwork.importedCA(this);
        int importedCount = SchoolNetwork.parsePEM(
                imported.getBytes(java.nio.charset.StandardCharsets.UTF_8)).size();
        int presetCount = countPEM(SchoolNetwork.presetCA(this));
        importedText.setText(getString(R.string.school_cert_state, presetCount, importedCount));

        statusText.setText(getString(R.string.school_status, SchoolNetwork.summary(this)));
    }

    private int countPEM(String pem) {
        int count = 0;
        int at = 0;
        while ((at = pem.indexOf("BEGIN CERTIFICATE", at)) >= 0) {
            count++;
            at += 17;
        }
        return count;
    }

    private void applyNow(boolean report) {
        String refused = SchoolNetwork.apply(this);
        refresh();
        if (!refused.isEmpty()) {
            Toast.makeText(this, getString(R.string.school_refused, refused), Toast.LENGTH_LONG).show();
        } else if (report) {
            Toast.makeText(this, getString(R.string.school_applied), Toast.LENGTH_SHORT).show();
        }
    }

    private void pickCertificate() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, CERT_REQUEST);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != CERT_REQUEST || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                if (out.size() > 256 * 1024) break;
            }
            byte[] bytes = out.toByteArray();
            List<Certificate> certificates = SchoolNetwork.parsePEM(bytes);
            if (certificates.isEmpty()) {
                Toast.makeText(this, getString(R.string.school_cert_bad), Toast.LENGTH_LONG).show();
                return;
            }
            SchoolNetwork.setImportedCA(this, new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            applyNow(false);
            refresh();
        } catch (Exception error) {
            Toast.makeText(this, getString(R.string.school_cert_bad), Toast.LENGTH_LONG).show();
        }
    }
}
