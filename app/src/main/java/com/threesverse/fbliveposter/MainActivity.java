package com.threesverse.fbliveposter;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final Pattern FACEBOOK_URL = Pattern.compile("https?://(?:www\\.|m\\.)?facebook\\.com/\\S+", Pattern.CASE_INSENSITIVE);
    private static final String KEY_DARK_THEME = "ui_dark_theme";
    /** Facebook apps that are not for posting — excluded from the chooser. */
    private static final List<String> EXCLUDED_PACKAGES = java.util.Arrays.asList(
            "com.facebook.orca", "com.facebook.mlite", "com.facebook.services",
            "com.facebook.appmanager", "com.facebook.system", "com.facebook.katana.proxy"
    );

    /** v0.5.0: keeps the status line live (service state + last click diagnostics). */
    private final android.os.Handler statusRefresher = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable statusTick = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            statusRefresher.postDelayed(this, 2000);
        }
    };

    private EditText linkInput;
    private EditText messageInput;
    private EditText delayInput;
    private CheckBox autoPostInput;
    private CheckBox selectAllBox;
    private TextView status;
    private TextView facebookAppStatus;
    private TextView selectionCount;
    private TextView mediaStatus;
    private LinearLayout groupListBox;
    private Button startButton;
    private boolean darkTheme;
    private boolean syncingUi;

    /** v0.8.0: SAF result for the attach-photos/videos flow. */
    private static final int REQ_PICK_MEDIA = 4201;

    // v0.6.0 guided setup card + tap-engine probe. The #1 cause of "nothing
    // clicks at all" turned out to be the accessibility service never actually
    // turning ON: on Android 13+ a side-loaded app's switch shows "Restricted
    // setting" and nothing in the old UI explained the workaround.
    private LinearLayout setupCard;
    private TextView cardTitle;
    private TextView cardBody;
    private Button openA11yButton;
    private Button openAppInfoButton;
    private Button batteryButton;
    private TextView probeRow;
    private TextView heartbeat;
    private boolean probeArmed = false;
    /** v0.6.1: grace window before declaring the service "sleeping" — the
     * system can take a few seconds to rebind it after the app reopens. */
    private long appOpenAt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        appOpenAt = System.currentTimeMillis();
        darkTheme = resolveDarkTheme();
        setTheme(darkTheme ? R.style.AppThemeDark : R.style.AppThemeLight);
        super.onCreate(savedInstanceState);
        buildUi();
        loadSavedValues();
        acceptSharedLink(getIntent());
        requestNotificationsIfNeeded();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        acceptSharedLink(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        mergeImportResult();
        rebuildGroupList();
        refreshStatus();
        statusRefresher.removeCallbacks(statusTick);
        statusRefresher.postDelayed(statusTick, 2000);
    }

    @Override
    protected void onPause() {
        super.onPause();
        statusRefresher.removeCallbacks(statusTick);
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(bg());
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(8), dp(16), dp(40));
        scroll.addView(root);

        // Large title + theme switch, top-right like a navigation bar item.
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.BOTTOM);
        head.setPadding(dp(4), dp(16), dp(4), 0);
        TextView title = text("Group Poster", 34, true);
        title.setLetterSpacing(-0.01f);
        head.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView themeToggle = text(darkTheme ? "Light" : "Dark", 17, false);
        themeToggle.setTextColor(accent());
        themeToggle.setPadding(dp(12), dp(10), 0, dp(10));
        themeToggle.setContentDescription(darkTheme ? "Switch to light theme" : "Switch to dark theme");
        pressFeedback(themeToggle);
        themeToggle.setOnClickListener(v -> {
            CampaignStore.prefs(this).edit().putBoolean(KEY_DARK_THEME, !darkTheme).apply();
            recreate();
        });
        head.addView(themeToggle);
        root.addView(head);
        TextView subtitle = text("Post your live link to many Facebook groups. Your password is never asked for.", 15, false);
        subtitle.setTextColor(secondaryText());
        subtitle.setPadding(dp(4), dp(4), dp(4), dp(8));
        root.addView(subtitle);

        buildSetupCard(root);

        LinearLayout post = section(root, "Post");
        linkInput = input("Live link", false);
        post.addView(linkInput);
        divider(post);
        messageInput = input("Message and hashtags", true);
        messageInput.setMinLines(3);
        post.addView(messageInput);
        footer(root, "Both are saved. Add at least a link, a message or media.");

        LinearLayout media = section(root, "Media");
        rowAction(media, "Attach photos or videos", accent(), v -> pickMedia());
        rowAction(media, "Clear attached media", destructive(), v -> {
            CampaignStore.saveMediaUris(this, new ArrayList<>());
            refreshMediaStatus();
            Toast.makeText(this, "Attached media cleared", Toast.LENGTH_SHORT).show();
        });
        mediaStatus = footer(root, "");
        refreshMediaStatus();

        LinearLayout source = section(root, "Groups");
        rowAction(source, "Import from Facebook app", accent(), v -> startImport());
        // v0.7.1 ALTERNATIVE ENGINE: DOM automation on m.facebook.com — no
        // accessibility-tree guessing, real hyperlinks, DOM-snapshot diagnostics
        // on failure. Runs fully independent of the a11y service.
        rowAction(source, "Web poster (m.facebook.com)", accent(),
                v -> startActivity(new Intent(this, WebPosterActivity.class)));
        rowAction(source, "Add group URLs manually", accent(), v -> showManualUrlDialog());
        rowAction(source, "Save selection", accent(), v -> saveSelection());
        rowAction(source, "Clear list", destructive(), v -> confirmClearList());
        facebookAppStatus = footer(root, "Facebook app: chosen when you press Start");

        LinearLayout listCard = section(root, "Select groups");
        LinearLayout selectionRow = new LinearLayout(this);
        selectionRow.setOrientation(LinearLayout.HORIZONTAL);
        selectionRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        selectionRow.setPadding(dp(12), 0, dp(16), 0);
        selectAllBox = new CheckBox(this);
        selectAllBox.setText("Select all");
        tip(selectAllBox, "Tick or untick every group in the list at once.");
        selectAllBox.setTextSize(17);
        selectAllBox.setMinHeight(dp(48));
        selectAllBox.setTextColor(primaryText());
        selectAllBox.setButtonTintList(ColorStateList.valueOf(accent()));
        selectAllBox.setOnCheckedChangeListener(this::onSelectAllChanged);
        selectionRow.addView(selectAllBox, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        selectionCount = text("", 15, false);
        selectionCount.setTextColor(secondaryText());
        selectionRow.addView(selectionCount);
        listCard.addView(selectionRow);
        divider(listCard);
        // NO inner ScrollView here: a scrollable box nested inside the page's
        // own ScrollView never scrolls on real devices (the outer view eats the
        // drag — with 136 imported groups the user could only ever see the
        // first ~10). Rows render straight into the page scroll instead, so the
        // whole list is reachable by scrolling the screen itself.
        groupListBox = new LinearLayout(this);
        groupListBox.setOrientation(LinearLayout.VERTICAL);
        groupListBox.setPadding(dp(12), dp(2), dp(16), dp(2));
        listCard.addView(groupListBox);

        LinearLayout options = section(root, "Options");
        LinearLayout delayRow = new LinearLayout(this);
        delayRow.setOrientation(LinearLayout.HORIZONTAL);
        delayRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        delayRow.setPadding(dp(16), 0, dp(4), 0);
        delayRow.setMinimumHeight(dp(48));
        delayRow.addView(text("Delay between groups (sec)", 17, false),
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        delayInput = input("15", false);
        delayInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        delayInput.setGravity(android.view.Gravity.END | android.view.Gravity.CENTER_VERTICAL);
        delayInput.setTextColor(secondaryText());
        delayRow.addView(delayInput, new LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.WRAP_CONTENT));
        options.addView(delayRow);
        divider(options);
        autoPostInput = new CheckBox(this);
        autoPostInput.setText("Press Post automatically");
        tip(autoPostInput, "When on, the app taps Facebook's Post button for you. When off, you tap it yourself.");
        autoPostInput.setTextSize(17);
        autoPostInput.setTextColor(primaryText());
        autoPostInput.setButtonTintList(ColorStateList.valueOf(accent()));
        autoPostInput.setMinHeight(dp(48));
        autoPostInput.setPadding(dp(4), 0, dp(16), 0);
        LinearLayout.LayoutParams autoLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        autoLp.leftMargin = dp(12);
        options.addView(autoPostInput, autoLp);
        rowAction(options, "Accessibility settings", accent(),
                v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        footer(root, "Experimental: auto-press Post. Keep the delay at 15 s or more.");

        startButton = button("Post to 0 groups");
        tip(startButton, "Open Facebook and post your campaign text into every ticked group, one after another.");
        ((LinearLayout.LayoutParams) startButton.getLayoutParams()).topMargin = dp(28);
        startButton.setOnClickListener(v -> validateAndConfirm());
        root.addView(startButton);

        TextView stop = text("Stop campaign", 17, false);
        stop.setTextColor(destructive());
        stop.setGravity(android.view.Gravity.CENTER);
        stop.setMinHeight(dp(48));
        stop.setPadding(0, dp(12), 0, dp(12));
        pressFeedback(stop);
        stop.setOnClickListener(v -> {
            CampaignStore.stop(this);
            WebPosterActivity.stopAll(); // v0.7.1: also kill the web engine loop
            refreshStatus();
            Toast.makeText(this, "Campaign stopped", Toast.LENGTH_SHORT).show();
        });
        root.addView(stop);

        LinearLayout statusCard = section(root, "Status");
        status = text("", 15, false);
        status.setPadding(dp(16), dp(12), dp(16), dp(12));
        status.setLineSpacing(0, 1.15f);
        statusCard.addView(status);

        footer(root, "The import shows the groups visible to your account — uncheck any group you are not a member of. "
                + "Post only where promotion and live links are allowed. Running Facebook Live on the same phone can stop the stream; a second phone is more reliable.");

        getWindow().setStatusBarColor(bg());
        getWindow().setNavigationBarColor(bg());
        if (!darkTheme) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        setContentView(scroll);
    }

    private void loadSavedValues() {
        SharedPreferences p = CampaignStore.prefs(this);
        linkInput.setText(p.getString(CampaignStore.KEY_LINK, ""));
        // v0.8.0: the post text (message + hashtags) is SAVED — owner: "jo text
        // hashtags ka text ho". Retyping it every launch was wasted work.
        messageInput.setText(p.getString(CampaignStore.KEY_MESSAGE, ""));
        // v0.7.5: delay default 90 → 15 (owner: "30 sec wait ko reduce kar 10-15
        // sec kar de") + one-time 30 → 15 migration of the saved value.
        int savedDelay = p.getInt(CampaignStore.KEY_DELAY, 15);
        if (savedDelay == 30) {
            savedDelay = 15;
            p.edit().putInt(CampaignStore.KEY_DELAY, 15).apply();
            Toast.makeText(this, "Delay 30s se 15s kar diya — ab groups 15 sec me post honge", Toast.LENGTH_LONG).show();
        }
        delayInput.setText(String.valueOf(savedDelay));
        autoPostInput.setChecked(p.getBoolean(CampaignStore.KEY_AUTO_POST, false));
        String savedPackage = p.getString(CampaignStore.KEY_FACEBOOK_PACKAGE, "");
        if (!savedPackage.isEmpty()) {
            facebookAppStatus.setText("Saved Facebook app: " + facebookLabel(savedPackage)
                    + " — confirm or change it when you start");
        }
        // v0.7.5: visible proof that the saved selection was restored (selection
        // itself is written through on every toggle — nothing to re-save).
        int restored = CampaignStore.selectedTargets(this).size();
        if (restored > 0) {
            Toast.makeText(this, restored + " groups ki pichli selection restore ho gayi — dobara select karne ki zaroorat nahi", Toast.LENGTH_LONG).show();
        }
    }

    // ================= SETUP CARD (v0.6.0) =================

    /** Built once; only text/colors/visibility are updated in refreshStatus,
     * so nothing is rebuilt under the user's finger while they tap. */
    private void buildSetupCard(LinearLayout root) {
        setupCard = new LinearLayout(this);
        setupCard.setOrientation(LinearLayout.VERTICAL);
        setupCard.setPadding(dp(16), dp(14), dp(16), dp(16));

        cardTitle = new TextView(this);
        cardTitle.setTextSize(17);
        cardTitle.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        cardTitle.setTextColor(primaryText());
        setupCard.addView(cardTitle);

        cardBody = new TextView(this);
        cardBody.setTextSize(15);
        cardBody.setTextColor(secondaryText());
        cardBody.setLineSpacing(0, 1.15f);
        cardBody.setPadding(0, dp(6), 0, 0);
        setupCard.addView(cardBody);

        openA11yButton = button("Open Accessibility Settings");
        tip(openA11yButton, "Open Android settings where you switch on this app's accessibility service. It is needed to tap Post for you.");
        openA11yButton.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        setupCard.addView(openA11yButton);

        openAppInfoButton = button("Open App Info (Allow restricted settings)");
        tip(openAppInfoButton, "Open this app's info page. Use its menu to allow restricted settings if the accessibility switch is greyed out.");
        openAppInfoButton.setOnClickListener(v -> startActivity(new Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName()))));
        setupCard.addView(openAppInfoButton);

        batteryButton = button("Don't optimize battery (stop the killing)");
        tip(batteryButton, "Stop Android from closing the app in the background while it is posting.");
        batteryButton.setOnClickListener(v -> requestBatteryExemption());
        setupCard.addView(batteryButton);

        probeRow = new TextView(this);
        probeRow.setText("Run tap-engine self-test");
        probeRow.setTextSize(17);
        probeRow.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        probeRow.setTextColor(Color.WHITE);
        probeRow.setGravity(android.view.Gravity.CENTER);
        probeRow.setPadding(dp(12), dp(14), dp(12), dp(14));
        probeRow.setBackground(rounded(accent(), 12));
        LinearLayout.LayoutParams probeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        probeLp.topMargin = dp(12);
        probeRow.setLayoutParams(probeLp);
        probeRow.setOnClickListener(v -> onProbeClick());
        setupCard.addView(probeRow);

        heartbeat = new TextView(this);
        heartbeat.setTextSize(13);
        heartbeat.setTextColor(secondaryText());
        heartbeat.setPadding(0, dp(8), 0, 0);
        setupCard.addView(heartbeat);

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(8);
        root.addView(setupCard, cardLp);
    }

    private void renderSetupCard(boolean settingsOn, boolean live) {
        if (live) {
            setupCard.setBackground(rounded(tint(Color.rgb(52, 199, 89)), 12));
            cardTitle.setText("Accessibility is ON — automation ready");
            cardBody.setText("Press the self-test once to confirm that real taps work on this device. Then: paste the link, import/select groups, and press Auto post.");
            openA11yButton.setVisibility(View.GONE);
            openAppInfoButton.setVisibility(View.GONE);
            batteryButton.setVisibility(View.GONE);
            probeRow.setVisibility(View.VISIBLE);
            long last = PosterAccessibilityService.lastEventMillis();
            String hb;
            if (last == 0L) {
                hb = "Service connected — waiting for the first screen signal (open Facebook)";
            } else {
                long age = (System.currentTimeMillis() - last) / 1000L;
                hb = age < 20
                        ? "Connected — receiving screen signals (last " + age + "s ago)"
                        : "Connected, but no screen signal for " + age + "s — open Facebook";
            }
            heartbeat.setText(hb + "\nTap engine: " + PosterAccessibilityService.lastGesture());
            heartbeat.setVisibility(View.VISIBLE);
        } else if (settingsOn && System.currentTimeMillis() - appOpenAt <= 6000L) {
            // The toggle is ON and the system may still be rebinding the
            // service — give it a few seconds before alarming the user.
            setupCard.setBackground(rounded(tint(Color.rgb(52, 199, 89)), 12));
            cardTitle.setText("Accessibility is ON — connecting to the service…");
            cardBody.setText("One moment — the service is waking up.");
            openA11yButton.setVisibility(View.GONE);
            openAppInfoButton.setVisibility(View.GONE);
            batteryButton.setVisibility(View.GONE);
            probeRow.setVisibility(View.GONE);
            heartbeat.setVisibility(View.GONE);
        } else if (settingsOn) {
            // v0.6.1: toggle ON but no live service = the battery saver killed
            // the process after the app was closed (owner had to OFF/ON every
            // time). The service now runs as a FOREGROUND service to prevent
            // this; this card is the recovery path if a ROM kills it anyway.
            setupCard.setBackground(rounded(tint(Color.rgb(255, 59, 48)), 12));
            cardTitle.setText("Accessibility is ON but the service is SLEEPING");
            cardBody.setText("Your phone's battery saver killed it — that is why OFF/ON was needed after every app close.\n"
                    + "- Quick fix: tap 'Open Accessibility Settings', switch FB Live Group Poster OFF and back ON\n"
                    + "- Permanent fix: tap 'Don't optimize battery' below, choose Allow, then toggle the service OFF/ON once");
            openA11yButton.setVisibility(View.VISIBLE);
            openAppInfoButton.setVisibility(View.GONE);
            batteryButton.setVisibility(View.VISIBLE);
            probeRow.setVisibility(View.GONE);
            heartbeat.setVisibility(View.GONE);
        } else {
            setupCard.setBackground(rounded(tint(Color.rgb(255, 204, 0)), 12));
            cardTitle.setText("Automation is OFF — the accessibility service is not enabled");
            cardBody.setText("Nothing can be clicked until it is ON.\n"
                    + "1. Tap 'Open Accessibility Settings' below\n"
                    + "2. Find 'FB Live Group Poster' in the list and switch it ON\n"
                    + "3. If the switch shows 'Restricted setting' (Android 13+):\n"
                    + "     - Tap 'Open App Info' below\n"
                    + "     - Menu (3 dots, top-right) - 'Allow restricted settings'\n"
                    + "     - Go back and repeat step 2");
            openA11yButton.setVisibility(View.VISIBLE);
            openAppInfoButton.setVisibility(View.VISIBLE);
            batteryButton.setVisibility(View.GONE);
            probeRow.setVisibility(View.GONE);
            heartbeat.setVisibility(View.GONE);
        }
    }

    private void requestBatteryExemption() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception blocked) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception alsoBlocked) {
                Toast.makeText(this, "Open Settings - Battery and set this app to Unrestricted", Toast.LENGTH_LONG).show();
            }
        }
    }

    /** One tap proves the whole chain: service connected, gesture engine
     * accepted, and the synthetic tap really landed as a click on this row. */
    private void onProbeClick() {
        if (probeArmed) {
            probeArmed = false;
            PosterAccessibilityService.noteSelfTestHit();
            probeRow.setText("Self-test PASSED — real-finger taps work on this device");
            return;
        }
        if (!PosterAccessibilityService.isLive()) {
            Toast.makeText(this, "Service not connected yet — enable the accessibility service, then reopen this app", Toast.LENGTH_LONG).show();
            return;
        }
        int[] loc = new int[2];
        probeRow.getLocationOnScreen(loc);
        int x = loc[0] + probeRow.getWidth() / 2;
        int y = loc[1] + probeRow.getHeight() / 2;
        probeArmed = true;
        probeRow.setText("Dispatching test tap...");
        boolean dispatched = PosterAccessibilityService.requestSelfTest(x, y);
        if (!dispatched) {
            probeArmed = false;
            probeRow.setText("Self-test FAILED — system rejected the tap (fallback clicks will be used)");
        }
    }

    // ================= GROUP LIST UI =================

    private void rebuildGroupList() {
        if (groupListBox == null) return;
        syncingUi = true;
        JSONArray targets = CampaignStore.loadTargets(this);
        groupListBox.removeAllViews();

        if (targets.length() == 0) {
            TextView empty = text("No groups yet. Import them from Facebook or add URLs manually.", 15, false);
            empty.setTextColor(secondaryText());
            empty.setPadding(dp(4), dp(12), 0, dp(12));
            groupListBox.addView(empty);
            selectAllBox.setEnabled(false);
            selectAllBox.setChecked(false);
            updateSelectionUi();
            syncingUi = false;
            return;
        }

        int checkedCount = 0;
        for (int i = 0; i < targets.length(); i++) {
            JSONObject t = targets.optJSONObject(i);
            if (t == null) continue;
            boolean selected = t.optBoolean("s", false);
            if (selected) checkedCount++;
            CheckBox row = new CheckBox(this);
            boolean isUrl = CampaignStore.TYPE_URL.equals(t.optString("t", CampaignStore.TYPE_NAME));
            String value = t.optString("v", "");
            row.setText(isUrl ? compactUrl(value) : value);
            row.setTextSize(17);
            row.setTextColor(primaryText());
            row.setButtonTintList(ColorStateList.valueOf(accent()));
            // 48dp touch target; long group names wrap to 2 lines then ellipsize
            row.setMinHeight(dp(48));
            row.setMaxLines(2);
            row.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.setChecked(selected);
            final JSONObject target = t;
            row.setOnCheckedChangeListener((buttonView, isChecked) -> {
                JSONArray all = CampaignStore.loadTargets(this);
                for (int j = 0; j < all.length(); j++) {
                    JSONObject item = all.optJSONObject(j);
                    if (item != null && item.optString("t", "").equals(target.optString("t", ""))
                            && item.optString("v", "").equalsIgnoreCase(target.optString("v", ""))) {
                        try {
                            item.put("s", isChecked);
                        } catch (Exception ignored) {
                        }
                    }
                }
                CampaignStore.saveTargets(this, all);
                updateSelectionUi();
            });
            groupListBox.addView(row);
        }

        selectAllBox.setEnabled(true);
        selectAllBox.setChecked(checkedCount == targets.length() && targets.length() > 0);
        updateSelectionUi();
        syncingUi = false;
    }

    private void onSelectAllChanged(CompoundButton buttonView, boolean isChecked) {
        if (syncingUi) return;
        JSONArray all = CampaignStore.loadTargets(this);
        for (int i = 0; i < all.length(); i++) {
            JSONObject t = all.optJSONObject(i);
            if (t != null) {
                try {
                    t.put("s", isChecked);
                } catch (Exception ignored) {
                }
            }
        }
        CampaignStore.saveTargets(this, all);
        rebuildGroupList();
    }

    private void updateSelectionUi() {
        JSONArray all = CampaignStore.loadTargets(this);
        int total = all.length();
        int selected = 0;
        for (int i = 0; i < total; i++) {
            JSONObject t = all.optJSONObject(i);
            if (t != null && t.optBoolean("s", false)) selected++;
        }
        selectionCount.setText(selected + " of " + total + " selected");
        startButton.setText(selected == 1 ? "Post to 1 group" : "Post to " + selected + " groups");
    }

    private void mergeImportResult() {
        List<String> names = CampaignStore.takeImportResult(this);
        if (names.isEmpty()) return;
        List<String[]> pairs = new ArrayList<>();
        for (String name : names) pairs.add(new String[]{CampaignStore.TYPE_NAME, name});
        int added = CampaignStore.mergeTargets(this, pairs);
        Toast.makeText(this, added + " new groups imported — now select them", Toast.LENGTH_LONG).show();
    }

    /** Explicit save point (owner request: "selection ka save button ho — next
        time select na karna pare"). Every checkbox toggle already writes
        through to storage, so the selection DOES survive app restarts; this
        button re-writes it and confirms the exact count in words, so dealers
        can trust it without guessing. */
    private void saveSelection() {
        JSONArray all = CampaignStore.loadTargets(this);
        CampaignStore.saveTargets(this, all);
        int selected = 0;
        for (int i = 0; i < all.length(); i++) {
            JSONObject t = all.optJSONObject(i);
            if (t != null && t.optBoolean("s", false)) selected++;
        }
        Toast.makeText(this, selected == 0
                ? "No groups selected — check some groups first, then tap Save"
                : "Selection saved for " + selected + " groups — the app will remember it, no need to select again",
                Toast.LENGTH_LONG).show();
    }

    private void showManualUrlDialog() {
        final EditText input = new EditText(this);
        input.setHint("https://www.facebook.com/groups/...\n(one URL per line)");
        input.setTextSize(14);
        input.setInputType(InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(4);

        new AlertDialog.Builder(this)
                .setTitle("Manual group URLs")
                .setMessage("Groups with Facebook URLs will also be added to the list (alongside the imported groups).")
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Add", (dialog, which) -> {
                    List<String[]> pairs = new ArrayList<>();
                    for (String url : CampaignStore.parseGroups(input.getText().toString())) {
                        pairs.add(new String[]{CampaignStore.TYPE_URL, url});
                    }
                    int added = CampaignStore.mergeTargets(this, pairs);
                    Toast.makeText(this, added + " URLs added", Toast.LENGTH_SHORT).show();
                    rebuildGroupList();
                })
                .show();
    }

    private void confirmClearList() {
        new AlertDialog.Builder(this)
                .setTitle("Clear group list?")
                .setMessage("Both the imported and the manual lists will be removed.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear", (dialog, which) -> {
                    CampaignStore.saveTargets(this, new JSONArray());
                    rebuildGroupList();
                })
                .show();
    }

    // ================= FACEBOOK APP CHOOSER =================

    private void startImport() {
        if (!PosterAccessibilityService.isEnabled(this)) {
            Toast.makeText(this, "Enable the Accessibility service first", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        chooseFacebookApp(true, 0);
    }

    private void chooseFacebookApp(final boolean forImport, final int delay) {
        List<String> packages = installedFacebookPackages();
        if (packages.isEmpty()) {
            Toast.makeText(this, "Install and log in to a Facebook app — Facebook, Facebook Lite or a clone all work", Toast.LENGTH_LONG).show();
            return;
        }

        // Framework setSingleChoiceItems() collapses/hides the list when setMessage()
        // is also set on several OEM skins — so the app rows are built by hand and
        // passed as a custom view. Renders identically on every device.
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        panel.setPadding(pad, dp(4), pad, dp(4));

        String savedPackage = CampaignStore.prefs(this)
                .getString(CampaignStore.KEY_FACEBOOK_PACKAGE, "");
        TextView hint = text("Your saved Facebook app is preselected. Confirm it or choose another app; the app never silently switches apps.", 14, false);
        hint.setPadding(0, 0, 0, dp(8));
        panel.addView(hint);

        java.util.Map<Integer, Integer> idToIndex = new java.util.HashMap<>();
        RadioGroup group = new RadioGroup(this);
        group.setOrientation(LinearLayout.VERTICAL);
        int savedRowId = View.NO_ID;
        for (int i = 0; i < packages.size(); i++) {
            RadioButton row = new RadioButton(this);
            int rowId = View.generateViewId();
            row.setId(rowId);
            idToIndex.put(rowId, i);
            row.setText(facebookLabel(packages.get(i)));
            row.setTextSize(16);
            row.setTextColor(primaryText());
            row.setPadding(dp(6), dp(10), dp(6), dp(10));
            group.addView(row);
            if (packages.get(i).equals(savedPackage)) savedRowId = rowId;
        }
        if (savedRowId != View.NO_ID) group.check(savedRowId);
        panel.addView(group);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Which Facebook app do you want to use?")
                .setView(panel)
                .setNegativeButton("Cancel", null)
                .setPositiveButton(forImport ? "Import in selected" : "Use selected", null)
                .create();
        dialog.setOnShowListener(ignored -> {
            final Button confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            confirm.setEnabled(group.getCheckedRadioButtonId() != View.NO_ID);
            confirm.setOnClickListener(v -> {
                Integer chosen = idToIndex.get(group.getCheckedRadioButtonId());
                if (chosen == null) return;
                dialog.dismiss();
                if (forImport) {
                    beginImport(packages.get(chosen));
                } else {
                    startCampaign(delay, packages.get(chosen));
                }
            });
        });
        dialog.show();
        group.setOnCheckedChangeListener((g, checkedId) ->
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true));
    }

    /** Finds every installed Facebook-family app: official, Lite and clones/mods. */
    private List<String> installedFacebookPackages() {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> launchables = getPackageManager().queryIntentActivities(main, 0);
        for (ResolveInfo info : launchables) {
            if (info == null || info.activityInfo == null) continue;
            String pkg = info.activityInfo.packageName;
            if (pkg == null || pkg.equals(getPackageName())) continue;
            if (EXCLUDED_PACKAGES.contains(pkg)) continue;
            String label;
            try {
                label = String.valueOf(info.loadLabel(getPackageManager()));
            } catch (Exception broken) {
                label = "";
            }
            String pkgLow = pkg.toLowerCase();
            String labelLow = label.toLowerCase();
            boolean isFacebookFamily = pkgLow.contains("facebook")
                    || pkgLow.startsWith("com.fb")
                    || labelLow.contains("facebook");
            if (isFacebookFamily) found.add(pkg);
        }
        // Make sure the official apps are always considered, in a stable order.
        List<String> result = new ArrayList<>();
        for (String known : new String[]{"com.facebook.katana", "com.facebook.lite"}) {
            try {
                getPackageManager().getApplicationInfo(known, 0);
                result.add(known);
            } catch (PackageManager.NameNotFoundException ignored) {
                // Not installed.
            }
        }
        for (String pkg : found) {
            if (!result.contains(pkg)) result.add(pkg);
        }
        return result;
    }

    private String facebookLabel(String packageName) {
        if ("com.facebook.katana".equals(packageName)) return "Facebook";
        if ("com.facebook.lite".equals(packageName)) return "Facebook Lite";
        try {
            CharSequence label = getPackageManager().getApplicationLabel(
                    getPackageManager().getApplicationInfo(packageName, 0));
            if (label != null && label.length() > 0) return label.toString();
        } catch (PackageManager.NameNotFoundException ignored) {
            // Fall through to raw package name.
        }
        return packageName;
    }

    // ================= CAMPAIGN =================

    private void validateAndConfirm() {
        String link = linkInput.getText().toString().trim();
        String message = messageInput.getText().toString().trim();
        List<JSONObject> selected = CampaignStore.selectedTargets(this);
        boolean hasMedia = CampaignStore.hasMedia(this);
        int delay;
        try {
            delay = Integer.parseInt(delayInput.getText().toString().trim());
        } catch (NumberFormatException ignored) {
            delay = 15;
        }

        // v0.8.0: the link is optional — a post needs at least ONE of
        // link / message+hashtags / attached media (owner posts text +
        // hashtags + video/image; the live link is not always wanted).
        if (!link.isEmpty() && !FACEBOOK_URL.matcher(link).find()) {
            linkInput.setError("Paste a valid Facebook link (or leave it empty)");
            return;
        }
        if (link.isEmpty() && message.isEmpty() && !hasMedia) {
            Toast.makeText(this, "Enter the link or the post text, or attach photos/videos first", Toast.LENGTH_LONG).show();
            return;
        }
        if (selected.isEmpty()) {
            Toast.makeText(this, "Import groups first and select at least one", Toast.LENGTH_LONG).show();
            return;
        }
        if (delay < 10) {
            delayInput.setError("Use at least 10 seconds");
            return;
        }

        final int safeDelay = delay;
        final boolean mediaRun = hasMedia;
        String mode;
        if (mediaRun) {
            mode = "Attached photos/videos will be posted together with your text in every selected group via the Web poster engine (m.facebook.com).";
        } else if (autoPostInput.isChecked()) {
            mode = "The app will fill the composer and also press Post.";
        } else {
            mode = "The app will fill the composer; you press Post yourself.";
        }
        new AlertDialog.Builder(this)
                .setTitle("Start for " + selected.size() + " groups?")
                .setMessage(mode + "\n\nYou are responsible for group rules and Facebook restrictions.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Continue", (dialog, which) -> {
                    persistCampaignInputs(safeDelay);
                    if (mediaRun) {
                        // Media attach automation lives in the web engine — route there.
                        Intent web = new Intent(this, WebPosterActivity.class);
                        web.putExtra(WebPosterActivity.EXTRA_AUTO_START, true);
                        startActivity(web);
                    } else {
                        chooseFacebookApp(false, safeDelay);
                    }
                })
                .show();
    }

    /** v0.8.0: persist exactly what the user typed BEFORE handing the run to
     * either engine, so the web poster sees the same link/message/delay. */
    private void persistCampaignInputs(int delay) {
        CampaignStore.prefs(this).edit()
                .putString(CampaignStore.KEY_LINK, linkInput.getText().toString().trim())
                .putString(CampaignStore.KEY_MESSAGE, messageInput.getText().toString().trim())
                .putInt(CampaignStore.KEY_DELAY, delay)
                .putBoolean(CampaignStore.KEY_AUTO_POST, autoPostInput.isChecked())
                .apply();
    }

    // ================= MEDIA ATTACH (v0.8.0) =================

    /** SAF document picker with multiple selection + persistable grants, so
     * the chosen photos/videos survive reboots and are re-usable by the web
     * poster for every group without asking again. */
    private void pickMedia() {
        try {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("*/*");
            pick.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"});
            pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(pick, REQ_PICK_MEDIA);
        } catch (Exception broken) {
            Toast.makeText(this, "File picker not available: " + broken.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void refreshMediaStatus() {
        if (mediaStatus == null) return;
        int n = CampaignStore.loadMediaUris(this).size();
        mediaStatus.setText(n == 0
                ? "No media attached — the post will be text/link only"
                : n + " photo/video file(s) attached — they will be added to every selected group's post");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_MEDIA) return;
        List<Uri> uris = new ArrayList<>();
        try {
            if (resultCode == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null) {
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        Uri u = clip.getItemAt(i).getUri();
                        if (u != null) uris.add(u);
                    }
                } else if (data.getData() != null) {
                    uris.add(data.getData());
                }
            }
        } catch (Exception ignored) {
        }
        for (Uri u : uris) {
            try {
                getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
            }
        }
        CampaignStore.saveMediaUris(this, uris);
        refreshMediaStatus();
        if (!uris.isEmpty()) {
            Toast.makeText(this, uris.size() + " file(s) attached — ye har selected group ke post me lagein gi", Toast.LENGTH_LONG).show();
        }
    }

    private void beginImport(String packageName) {
        SharedPreferences p = CampaignStore.prefs(this);
        p.edit()
                .putBoolean(CampaignStore.KEY_IMPORT_MODE, true)
                .putBoolean(CampaignStore.KEY_RUNNING, false)
                .putString(CampaignStore.KEY_FACEBOOK_PACKAGE, packageName)
                .putString(CampaignStore.KEY_STAGE, CampaignStore.STAGE_NAV_GROUPS)
                .putLong(CampaignStore.KEY_STAGE_SINCE, System.currentTimeMillis())
                .putLong(CampaignStore.KEY_LAST_ACTION, System.currentTimeMillis())
                .putInt(CampaignStore.KEY_SCAN_COUNT, 0)
                .putInt(CampaignStore.KEY_NO_NEW_SCANS, 0)
                .putInt(CampaignStore.KEY_SCROLL_INDEX, 0)
                .putBoolean(CampaignStore.KEY_NAV_FEEDS_DONE, false)
                .putLong(CampaignStore.KEY_GROUPS_CLICKED_AT, 0L)
                .putInt(CampaignStore.KEY_SEEMORE_CLICKS, 0)
                .putInt(CampaignStore.KEY_COORD_NAV_STEP, 0)
                .putLong(CampaignStore.KEY_COORD_TAP_AT, 0L)
                .putInt(CampaignStore.KEY_DRAWER_TAP_ATTEMPTS, 0)
                .putInt(CampaignStore.KEY_FEEDTAB_TAP_ATTEMPTS, 0)
                .apply();

        facebookAppStatus.setText("Import app: " + facebookLabel(packageName));

        // v0.7.1 DIRECT JUMP: land straight on the Groups screen via applink —
        // the drawer/coordinate walk inside the service is now only a fallback.
        boolean jumped = PosterAccessibilityService.openGroupsScreen(this, packageName);
        if (jumped) {
            Toast.makeText(this, "Facebook opens straight on the Groups screen — the app taps 'Your groups' and scans by itself. Keep Facebook open.", Toast.LENGTH_LONG).show();
            return;
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(packageName);
        if (launch == null) {
            CampaignStore.stop(this);
            Toast.makeText(this, "Could not launch the selected Facebook app", Toast.LENGTH_LONG).show();
            return;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(launch);
            Toast.makeText(this, "When Facebook opens, the app navigates by itself: Feeds → Menu drawer → Groups → Your groups. Keep Facebook open — when the list is built, you will return to this app.", Toast.LENGTH_LONG).show();
        } catch (Exception failed) {
            CampaignStore.stop(this);
            Toast.makeText(this, "Facebook app launch failed — try again", Toast.LENGTH_LONG).show();
        }
    }

    private void startCampaign(int delay, String facebookPackage) {
        long now = System.currentTimeMillis();
        CampaignStore.prefs(this).edit()
                .putString(CampaignStore.KEY_LINK, linkInput.getText().toString().trim())
                .putString(CampaignStore.KEY_MESSAGE, messageInput.getText().toString().trim())
                .putString(CampaignStore.KEY_GROUPS, "") // legacy field no longer used
                .putInt(CampaignStore.KEY_DELAY, delay)
                .putBoolean(CampaignStore.KEY_AUTO_POST, autoPostInput.isChecked())
                .putBoolean(CampaignStore.KEY_IMPORT_MODE, false)
                .putString(CampaignStore.KEY_FACEBOOK_PACKAGE, facebookPackage)
                .putBoolean(CampaignStore.KEY_RUNNING, true)
                .putInt(CampaignStore.KEY_INDEX, 0)
                .putString(CampaignStore.KEY_STAGE, CampaignStore.STAGE_OPEN_GROUP)
                .putLong(CampaignStore.KEY_LAST_ACTION, now)
                .putLong(CampaignStore.KEY_STAGE_SINCE, now)
                .putInt(CampaignStore.KEY_SCAN_COUNT, 0)
                .putInt(CampaignStore.KEY_NO_NEW_SCANS, 0)
                .putInt(CampaignStore.KEY_SCROLL_INDEX, 0)
                .putBoolean(CampaignStore.KEY_NAV_FEEDS_DONE, false)
                .putLong(CampaignStore.KEY_GROUPS_CLICKED_AT, 0L)
                .putInt(CampaignStore.KEY_SEEMORE_CLICKS, 0)
                .putInt(CampaignStore.KEY_COORD_NAV_STEP, 0)
                .putLong(CampaignStore.KEY_COORD_TAP_AT, 0L)
                .putInt(CampaignStore.KEY_DRAWER_TAP_ATTEMPTS, 0)
                .putInt(CampaignStore.KEY_FEEDTAB_TAP_ATTEMPTS, 0)
                .apply();

        facebookAppStatus.setText("Facebook app: " + facebookLabel(facebookPackage));

        if (!PosterAccessibilityService.isEnabled(this)) {
            CampaignStore.stop(this);
            Toast.makeText(this, "Enable the Accessibility service first", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        PosterAccessibilityService.openCurrentGroup(this);
        refreshStatus();
    }

    private void acceptSharedLink(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        String shared = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (shared == null) return;
        Matcher matcher = FACEBOOK_URL.matcher(shared);
        if (matcher.find()) {
            linkInput.setText(matcher.group());
            Toast.makeText(this, "Facebook link received", Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshStatus() {
        if (status == null) return;
        SharedPreferences p = CampaignStore.prefs(this);
        // v0.5.0 diagnostics: service state + the mechanism of the last click
        // attempt (touch-tap / a11y-click / long-tap + OK/FAILED + target), so
        // a stalled run is visible on screen instead of "nothing happens".
        // v0.6.0: also treat a LIVE-bound service as ON (settings string can
        // lag on some ROMs), and drive the guided setup card from it.
        // v0.6.1: three states — OFF / ON-but-SLEEPING (battery killer) / ON.
        boolean settingsOn = PosterAccessibilityService.isEnabled(this);
        boolean live = PosterAccessibilityService.isLive();
        renderSetupCard(settingsOn, live);
        String last = p.getString(CampaignStore.KEY_LAST_CLICK, "");
        String diag = last.length() > 0 ? "\nLast click: " + last : "";
        // v0.6.3: live navigation trace — kis step pe navigator hai (menu=/grp=/sMore=/act=).
        // "drawer khulta hai par Groups nahi milta" jaisi reports ab 1 screenshot me diagnose.
        String nav = PosterAccessibilityService.navTrace();
        String tap = PosterAccessibilityService.lastTap();
        if (nav.length() > 0) diag += "\nNav: " + nav + (tap.length() > 0 ? " " + tap : "");
        else if (tap.length() > 0) diag += "\nLast tap: " + tap;
        boolean running = p.getBoolean(CampaignStore.KEY_RUNNING, false);
        boolean importing = p.getBoolean(CampaignStore.KEY_IMPORT_MODE, false);
        String base;
        if (importing) {
            base = "Status: scanning groups from Facebook…";
        } else {
            int index = p.getInt(CampaignStore.KEY_INDEX, 0);
            int total = CampaignStore.selectedTargets(this).size();
            base = running
                    ? "Running: group " + Math.min(index + 1, total) + " of " + total
                    : "Status: stopped / ready";
        }
        status.setText(((settingsOn || live)
                ? "Accessibility: ON"
                : "Accessibility: OFF — tap 'Enable Accessibility service' below first")
                + "\n" + base + diag);
    }

    private String compactUrl(String url) {
        return url.replaceFirst("^https?://(www\\.|m\\.)?", "");
    }

    private void requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 10);
        }
    }

    private boolean resolveDarkTheme() {
        SharedPreferences p = CampaignStore.prefs(this);
        if (p.contains(KEY_DARK_THEME)) return p.getBoolean(KEY_DARK_THEME, false);
        int nightMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return nightMode == Configuration.UI_MODE_NIGHT_YES;
    }

    // ---------- Apple-style system palette (iOS grouped table look) ----------
    private int bg() { return darkTheme ? Color.BLACK : Color.rgb(242, 242, 247); }
    private int surface() { return darkTheme ? Color.rgb(28, 28, 30) : Color.WHITE; }
    private int primaryText() { return darkTheme ? Color.WHITE : Color.BLACK; }
    private int secondaryText() { return darkTheme ? Color.rgb(142, 142, 147) : Color.rgb(108, 108, 112); }
    private int separator() { return darkTheme ? Color.rgb(56, 56, 58) : Color.rgb(198, 198, 200); }
    private int accent() { return darkTheme ? Color.rgb(10, 132, 255) : Color.rgb(0, 122, 255); }
    private int destructive() { return darkTheme ? Color.rgb(255, 69, 58) : Color.rgb(255, 59, 48); }

    /** Colour washed over the card surface — a status tint, never a loud fill. */
    private int tint(int color) {
        float a = darkTheme ? 0.22f : 0.14f;
        int base = surface();
        return Color.rgb(
                Math.round(Color.red(base) * (1 - a) + Color.red(color) * a),
                Math.round(Color.green(base) * (1 - a) + Color.green(color) * a),
                Math.round(Color.blue(base) * (1 - a) + Color.blue(color) * a));
    }

    private android.graphics.drawable.GradientDrawable rounded(int color, int radiusDp) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    /** Section header + inset rounded card; returns the card to fill. */
    private LinearLayout section(LinearLayout root, String header) {
        TextView h = text(header.toUpperCase(java.util.Locale.ROOT), 13, false);
        h.setTextColor(secondaryText());
        h.setLetterSpacing(0.02f);
        h.setPadding(dp(16), dp(24), dp(16), dp(6));
        root.addView(h);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(surface(), 12));
        card.setClipToOutline(true);
        root.addView(card, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return card;
    }

    private TextView footer(LinearLayout root, String value) {
        TextView f = text(value, 13, false);
        f.setTextColor(secondaryText());
        f.setPadding(dp(16), dp(6), dp(16), 0);
        f.setLineSpacing(0, 1.1f);
        root.addView(f);
        return f;
    }

    /** Hairline separator inset from the leading edge, like a grouped list. */
    private void divider(LinearLayout card) {
        View line = new View(this);
        line.setBackgroundColor(separator());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
        lp.leftMargin = dp(16);
        card.addView(line, lp);
    }

    private TextView rowAction(LinearLayout card, String value, int color, View.OnClickListener onClick) {
        if (card.getChildCount() > 0) divider(card);
        TextView row = text(value, 17, false);
        row.setTextColor(color);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinHeight(dp(48));
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        row.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(separator()), null, new android.graphics.drawable.ColorDrawable(Color.WHITE)));
        row.setOnClickListener(onClick);
        card.addView(row);
        return row;
    }

    /** Feedback on touch-DOWN (not release): dim + slight scale, springs back on up/cancel. */
    private void pressFeedback(View v) {
        v.setOnTouchListener((view, e) -> {
            switch (e.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    view.animate().scaleX(0.97f).scaleY(0.97f).alpha(0.7f).setDuration(90).start();
                    break;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    view.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(160).start();
                    break;
                default:
                    break;
            }
            return false; // never swallow — the click still fires normally
        });
    }

    private TextView text(String value, int size, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(primaryText());
        if (bold) view.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD));
        return view;
    }

    private EditText input(String hint, boolean multiline) {
        EditText view = new EditText(this);
        view.setHint(hint);
        view.setTextSize(17);
        view.setTextColor(primaryText());
        view.setHintTextColor(secondaryText());
        view.setBackground(null);
        view.setPadding(dp(16), dp(12), dp(16), dp(12));
        view.setMinHeight(dp(48));
        view.setSingleLine(!multiline);
        if (multiline) view.setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
        return view;
    }

    /** Plain-language tip: long-press/hover tooltip, accessibility description, and a short toast when a keyboard or switch user focuses it. */
    private void tip(View v, String text) {
        if (v == null || text == null) return;
        v.setTooltipText(text);
        CharSequence label = v instanceof android.widget.TextView ? ((android.widget.TextView) v).getText() : "";
        v.setContentDescription(label.length() > 0 ? label + ". " + text : text);
        v.setOnFocusChangeListener((x, has) -> {
            if (has) android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show();
        });
    }

    /** Filled primary button: rounded, sentence case, instant press feedback. */
    private Button button(String value) {
        Button button = new Button(this);
        button.setText(value);
        button.setTooltipText(value);   // hover/long-press tooltip
        button.setAllCaps(false);
        button.setTextSize(17);
        button.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        button.setTextColor(Color.WHITE);
        button.setStateListAnimator(null);
        button.setBackground(rounded(accent(), 12));
        button.setMinHeight(dp(50));
        pressFeedback(button);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(12);
        button.setLayoutParams(params);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
