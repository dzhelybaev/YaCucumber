package dev.rigdisk.control;

import android.app.Activity;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Bundle;
import android.text.InputType;
import android.view.WindowManager;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.HttpsURLConnection;

public class MainActivity extends Activity {
    private static final String AMD_UPDATE_COMMAND = "amd-driver-update";
    private static final String NVIDIA_UPDATE_COMMAND = "nvidia-driver-update";
    private static final String NVIDIA_LINUX_DOWNLOADS = "https://download.nvidia.com/XFree86/Linux-x86_64/";
    private static final String[] MAINTENANCE_PROFILES = {
            "diagnostics", "wifi", "time", "ssh-start", "ssh-stop"
    };
    private static final String[] MAINTENANCE_LABELS = {
            "Диагностика рига", "Установить Wi-Fi и прошивки", "Включить синхронизацию времени",
            "Запустить SSH на риге",
            "Остановить SSH на риге"
    };

    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final HashMap<String, String> pending = new HashMap<>();
    private LinearLayout cards, rigPanel, rigTabs;
    private TextView screenTitle;
    private String expandedSystemRig;
    private Button backToRigs;
    private ScrollView rigScroll;
    private TextView message;
    private Button refresh;
    private Disk disk;
    private List<JSONObject> rigs = java.util.Collections.emptyList();
    private String selectedRig;
    private int section;
    private boolean darkTheme;
    private boolean busy;
    private SharedPreferences preferences;
    private TokenStore tokens;
    private ScrollView settingsPage;
    private Dialog loginDialog;

    @Override
    public void onCreate(Bundle state) {
        preferences = getSharedPreferences("settings", MODE_PRIVATE);
        tokens = new TokenStore(preferences);
        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        String theme = preferences.getString("theme", "system");
        darkTheme = "dark".equals(theme) || ("system".equals(theme) && night == Configuration.UI_MODE_NIGHT_YES);
        setTheme(darkTheme ? R.style.StrictThemeDark
                : R.style.StrictThemeLight);
        super.onCreate(state);
        if (state != null) {
            selectedRig = state.getString("selected-rig");
            section = Math.min(state.getInt("rig-section"), 2);
        }
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(darkTheme ? 0xFF2C2C2C : 0xFFEEF4ED);
        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setGravity(android.view.Gravity.CENTER_VERTICAL);
        toolbar.setPadding(dp(12), dp(8), dp(12), dp(8));
        layout.addView(toolbar);
        backToRigs = compactButton("Риги", false);
        backToRigs.setCompoundDrawablesRelativeWithIntrinsicBounds(
                navigationIcon(R.drawable.nav_back, backToRigs.getCurrentTextColor(), 18), null, null, null);
        backToRigs.setOnClickListener(view -> {
            closeSettings();
            selectedRig = null;
            expandedSystemRig = null;
            renderRigs();
        });
        toolbar.addView(backToRigs);
        backToRigs.setVisibility(View.GONE);
        screenTitle = label("YaCucumber", 16);
        screenTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        screenTitle.setPadding(dp(8), 0, dp(8), 0);
        toolbar.addView(screenTitle, new LinearLayout.LayoutParams(0, -2, 1));
        Button settings = toolbarIconButton(R.drawable.nav_settings);
        settings.setContentDescription("Настройки");
        settings.setOnClickListener(view -> {
            if (!busy && settingsPage == null) showSettings();
        });
        toolbar.addView(settings, new LinearLayout.LayoutParams(dp(44), dp(44)));
        refresh = toolbarIconButton(R.drawable.nav_refresh);
        refresh.setContentDescription("Обновить");
        refresh.setOnClickListener(view -> load());
        LinearLayout.LayoutParams refreshSize = new LinearLayout.LayoutParams(dp(44), dp(44));
        refreshSize.setMarginStart(dp(8));
        toolbar.addView(refresh, refreshSize);
        addDivider(layout);

        message = label("Подключите Яндекс Диск в настройках.", 15);
        layout.addView(message);
        rigPanel = new LinearLayout(this);
        rigPanel.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams panelLayout = new LinearLayout.LayoutParams(-1, 0, 1);
        panelLayout.topMargin = dp(8);
        layout.addView(rigPanel, panelLayout);
        rigScroll = new ScrollView(this);
        rigPanel.addView(rigScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.VERTICAL);
        cards.setPadding(dp(12), dp(8), dp(12), dp(16));
        rigScroll.addView(cards);
        rigTabs = new LinearLayout(this);
        rigPanel.addView(rigTabs);
        setContentView(layout);
        setBusy(true);
        network.execute(() -> {
            String saved = null;
            boolean failed = false;
            try {
                saved = tokens.load();
            } catch (Exception error) {
                failed = true;
            }
            String token = saved;
            boolean unreadable = failed;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (token != null) disk = new Disk(token);
                setBusy(false);
                if (unreadable) message.setText("Не удалось прочитать сохранённый токен. Войдите снова в настройках.");
                if (state != null && state.getBoolean("settings-open") && settingsPage == null) showSettings();
                if (disk != null) load();
            });
        });
    }

    private void showSettings() {
        LinearLayout form = editorForm();
        form.setPadding(dp(12), dp(8), dp(12), dp(16));
        TextView heading = label("Настройки", 20);
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        form.addView(heading);
        Button back = compactButton("Назад", false);
        form.addView(back, new LinearLayout.LayoutParams(-2, dp(36)));
        back.setOnClickListener(view -> closeSettings());

        LinearLayout diskCard = sectionCard(form, "Яндекс Диск");
        TextView status = label(disk == null ? "Не подключён" : "Подключён", 13);
        status.setTextIsSelectable(false);
        status.setTextColor(disk == null ? mutedColor() : accentColor());
        status.setPadding(dp(8), dp(6), dp(8), dp(6));
        var statusBorder = panelSurface(darkTheme ? 0xFF363636 : 0xFFFFFFFF, 4);
        if (disk != null) statusBorder.setStroke(dp(1), accentColor());
        status.setBackground(statusBorder);
        var statusSize = new LinearLayout.LayoutParams(-2, -2);
        statusSize.bottomMargin = dp(10);
        diskCard.addView(status, statusSize);
        EditText client = editorField(diskCard, "Client ID", 128);
        client.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        client.setText(preferences.getString("client-id", ""));
        Button login = menuRow(diskCard, "Войти через Яндекс ID", true);
        Button check = menuRow(diskCard, "Проверить доступ", true);
        Button manual = menuRow(diskCard, "Ввести токен вручную", true);
        Button disconnect = menuRow(diskCard, "Удалить токен с телефона", false);

        LinearLayout appearance = sectionCard(form, "Оформление");
        appearance.addView(label("Тема", 12));
        android.widget.Spinner themes = new android.widget.Spinner(this);
        themes.setMinimumHeight(dp(36));
        appearance.addView(themes, new LinearLayout.LayoutParams(-1, -2));
        String[] values = {"system", "light", "dark"};
        String[] names = {"Как в системе", "Светлая", "Тёмная"};
        var options = new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_item, names);
        options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        themes.setAdapter(options);
        int themeIndex = Math.max(0, java.util.Arrays.asList(values)
                .indexOf(preferences.getString("theme", "system")));
        themes.setSelection(themeIndex);
        themes.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (position == themeIndex) return;
                if (busy) {
                    themes.setSelection(themeIndex);
                    return;
                }
                preferences.edit().putString("theme", values[position]).apply();
                recreate();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
            }
        });

        login.setOnClickListener(view -> {
            if (busy) return;
            String id = client.getText().toString().trim();
            if (!id.matches("[A-Za-z0-9_-]{1,128}")) {
                client.setError("Введите Client ID приложения Яндекс OAuth");
                return;
            }
            try {
                YandexLogin flow = new YandexLogin(id);
                preferences.edit().putString("client-id", id).apply();
                loginDialog = flow.show(this, (code, error) -> {
                    if (error != null) status.setText(error);
                    else connect(status, () -> flow.exchange(code));
                });
            } catch (Exception error) {
                status.setText("Не удалось открыть вход через Яндекс ID.");
            }
        });
        manual.setOnClickListener(view -> {
            if (busy) return;
            LinearLayout tokenForm = editorForm();
            EditText input = editorField(tokenForm, "OAuth-токен", 4096);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            input.setSaveEnabled(false);
            PanelDialog tokenDialog = new PanelDialog("Токен Яндекс Диска", tokenForm, "Сохранить", null);
            tokenDialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            tokenDialog.primary.setOnClickListener(button -> {
                String token = input.getText().toString().trim();
                if (!token.matches("[A-Za-z0-9._~-]{1,4096}")) {
                    input.setError("Введите действительный OAuth-токен.");
                    return;
                }
                input.setText("");
                tokenDialog.dismiss();
                connect(status, () -> token);
            });
            tokenDialog.show();
        });
        check.setOnClickListener(view -> {
            if (busy) return;
            if (disk == null) {
                status.setText("Сначала войдите через Яндекс ID или введите токен.");
                return;
            }
            Disk connected = disk;
            settingsWork(status, "Проверка чтения и записи…", () -> {
                connected.checkAccess();
                runOnUiThread(() -> finishSettingsWork(status, "Чтение и запись на Яндекс Диске работают."));
            });
        });
        disconnect.setOnClickListener(view -> {
            if (busy) return;
            settingsWork(status, "Удаление токена…", () -> {
                tokens.clear();
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    disk = null;
                    rigs = java.util.Collections.emptyList();
                    selectedRig = null;
                    pending.clear();
                    renderRigs();
                    message.setVisibility(android.view.View.VISIBLE);
                    message.setText("Подключите Яндекс Диск в настройках.");
                    finishSettingsWork(status, "Токен удалён с телефона.");
                });
            });
        });
        String buildDate = android.text.format.DateFormat.getMediumDateFormat(this)
                .format(new java.util.Date(BuildConfig.BUILD_TIME_MS));
        String buildTime = android.text.format.DateFormat.getTimeFormat(this)
                .format(new java.util.Date(BuildConfig.BUILD_TIME_MS));
        TextView version = label("v" + BuildConfig.VERSION_NAME + "\nСборка · " + buildDate + " · " + buildTime, 12);
        version.setGravity(android.view.Gravity.CENTER);
        version.setTextColor(darkTheme ? 0xFFB0B0B0 : 0xFF486050);
        version.setPadding(0, dp(18), 0, dp(8));
        form.addView(version, new LinearLayout.LayoutParams(-1, -2));
        settingsPage = new ScrollView(this);
        settingsPage.addView(form);
        rigScroll.setVisibility(View.GONE);
        rigTabs.setVisibility(View.GONE);
        message.setVisibility(View.GONE);
        rigPanel.addView(settingsPage, new LinearLayout.LayoutParams(-1, 0, 1));
    }

    private void closeSettings() {
        if (settingsPage == null) return;
        rigPanel.removeView(settingsPage);
        settingsPage = null;
        rigScroll.setVisibility(View.VISIBLE);
        message.setVisibility(rigs.isEmpty() && message.length() > 0 ? View.VISIBLE : View.GONE);
        renderRigs();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (settingsPage != null) closeSettings();
        else super.onBackPressed();
    }

    private Button settingsButton(LinearLayout form, String title) {
        Button button = compactButton(title, false);
        form.addView(button, new LinearLayout.LayoutParams(-1, -2));
        return button;
    }

    private interface TokenInput {
        String read() throws Exception;
    }

    private interface SettingsWork {
        void run() throws Exception;
    }

    private void connect(TextView status, TokenInput source) {
        settingsWork(status, "Подключение к Яндекс Диску…", () -> {
            String token = source.read();
            Disk connected = new Disk(token);
            connected.checkAccess();
            tokens.save(token);
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                disk = connected;
                pending.clear();
                cards.removeAllViews();
                finishSettingsWork(status, "Доступ проверен. Токен сохранён на телефоне.");
                load();
            });
        });
    }

    private void settingsWork(TextView status, String progress, SettingsWork work) {
        setBusy(true);
        status.setText(progress);
        network.execute(() -> {
            try {
                work.run();
            } catch (Exception error) {
                String failure = error instanceof Disk.HttpError http
                        ? "Ошибка Яндекс Диска (HTTP " + http.status + "). Проверьте права доступа."
                        : "Операция не выполнена. Проверьте соединение и настройки входа.";
                runOnUiThread(() -> finishSettingsWork(status, failure));
            }
        });
    }

    private void finishSettingsWork(TextView status, String text) {
        if (isDestroyed()) return;
        setBusy(false);
        status.setText(text);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putString("selected-rig", selectedRig);
        state.putInt("rig-section", section);
        state.putBoolean("settings-open", settingsPage != null);
        super.onSaveInstanceState(state);
    }

    private TextView label(String text, int size) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextIsSelectable(true);
        return view;
    }

    private TextView selectableMessage(String text) {
        TextView content = label(text, 14);
        content.setPadding(dp(16), dp(16), dp(16), dp(16));
        return content;
    }

    private PanelDialog confirmation(String title, String text, String action, Runnable run) {
        PanelDialog dialog = new PanelDialog(title, selectableMessage(text), action, null);
        dialog.primary.setOnClickListener(view -> {
            dialog.dismiss();
            run.run();
        });
        dialog.show();
        return dialog;
    }

    private void copyText(String title, CharSequence value) {
        android.content.ClipboardManager clipboard = getSystemService(android.content.ClipboardManager.class);
        if (clipboard != null) clipboard.setPrimaryClip(android.content.ClipData.newPlainText(title, value));
    }

    private void setBusy(boolean value) {
        busy = value;
        refresh.setEnabled(!value && disk != null);
    }

    private void load() {
        if (busy || disk == null) return;
        setBusy(true);
        message.setVisibility(android.view.View.VISIBLE);
        message.setText("Обновление…");
        Disk client = disk;
        network.execute(() -> {
            try {
                List<JSONObject> rigs = client.rigs();
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    setBusy(false);
                    this.rigs = rigs;
                    message.setText(rigs.isEmpty() ? "Риги пока не появились." : "");
                    message.setVisibility(rigs.isEmpty() ? android.view.View.VISIBLE : android.view.View.GONE);
                    renderRigs();
                });
            } catch (Exception error) {
                showError(error);
            }
        });
    }

    private void renderRigs() {
        if (settingsPage != null) {
            message.setVisibility(View.GONE);
            return;
        }
        cards.removeAllViews();
        rigTabs.removeAllViews();
        rigScroll.scrollTo(0, 0);
        for (JSONObject rig : rigs) {
            if (rig.optString("id").equals(selectedRig)) {
                showRig(rig);
                return;
            }
        }
        selectedRig = null;
        backToRigs.setVisibility(View.GONE);
        rigTabs.setVisibility(View.GONE);
        TextView heading = label("Риги", 20);
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        heading.setPadding(0, dp(4), 0, dp(8));
        cards.addView(heading);
        if (rigs.isEmpty()) return;
        LinearLayout list = sectionCard(cards, "");
        for (JSONObject rig : rigs) {
            String id = rig.optString("id");
            if (list.getChildCount() > 0) addDivider(list);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(48));
            TextView name = label(rig.optString("name", id), 14);
            name.setTextIsSelectable(false);
            row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            row.addView(connectionBadge(rig));
            TextView arrow = label("›", 22);
            arrow.setTextIsSelectable(false);
            arrow.setPadding(dp(14), 0, 0, 0);
            row.addView(arrow);
            row.setFocusable(true);
            row.setOnClickListener(view -> {
                selectedRig = id;
                section = 0;
                renderRigs();
            });
            list.addView(row);
        }
    }

    private int mutedColor() {
        return darkTheme ? 0xFF9E9E9E : 0xFF486050;
    }

    private int accentColor() {
        return darkTheme ? 0xFF7ECF7E : 0xFF356A41;
    }

    private void addDivider(LinearLayout layout) {
        View line = new View(this);
        line.setBackgroundColor(darkTheme ? 0xFF4A4A4A : 0xFFC6D6CA);
        layout.addView(line, new LinearLayout.LayoutParams(-1, dp(1)));
    }

    private LinearLayout sectionCard(LinearLayout parent, String title) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(12), dp(8), dp(12), dp(8));
        panel.setBackground(panelSurface(darkTheme ? 0xFF363636 : 0xFFFFFFFF, 6));
        LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(-1, -2);
        spacing.bottomMargin = dp(10);
        parent.addView(panel, spacing);
        if (!title.isEmpty()) {
            TextView heading = label(title, 16);
            heading.setTypeface(null, android.graphics.Typeface.BOLD);
            heading.setPadding(0, dp(4), 0, dp(6));
            panel.addView(heading);
        }
        return panel;
    }

    private TextView connectionBadge(JSONObject rig) {
        boolean connected = online(rig);
        TextView badge = label(connected ? "• На связи" : "• Нет связи", 11);
        badge.setTextIsSelectable(false);
        badge.setTextColor(connected ? accentColor() : mutedColor());
        badge.setPadding(dp(6), dp(2), dp(6), dp(2));
        var border = panelSurface(darkTheme ? 0xFF363636 : 0xFFFFFFFF, 4);
        if (connected) border.setStroke(dp(1), accentColor());
        badge.setBackground(border);
        return badge;
    }

    private boolean online(JSONObject rig) {
        long age = System.currentTimeMillis() / 1000 - rig.optLong("seen");
        return age >= -30 && age <= 90;
    }

    private void showRig(JSONObject rig) {
        String id = rig.optString("id");
        String name = rig.optString("name", id);
        backToRigs.setVisibility(View.VISIBLE);
        rigTabs.setVisibility(View.VISIBLE);
        LinearLayout headingRow = new LinearLayout(this);
        headingRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        headingRow.setPadding(0, dp(4), 0, dp(6));
        TextView heading = label(name, 20);
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        headingRow.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        headingRow.addView(connectionBadge(rig));
        cards.addView(headingRow);
        long seen = rig.optLong("seen");
        String subtitle = online(rig)
                ? "Работает " + rig.optLong("uptime") / 3600 + " ч " + rig.optLong("uptime") / 60 % 60 + " мин"
                : seen > 0 ? "Отчёт от " + java.text.DateFormat.getDateTimeInstance().format(new java.util.Date(seen * 1000))
                : "";
        if (!subtitle.isEmpty()) {
            TextView info = label(subtitle, 12);
            info.setTextColor(mutedColor());
            info.setPadding(0, 0, 0, dp(10));
            cards.addView(info);
        }

        String[] sections = {"Карты", "Листы", "Действия"};
        int[] icons = {R.drawable.nav_cards, R.drawable.nav_sheets, R.drawable.nav_actions};
        for (int i = 0; i < sections.length; i++) {
            int index = i;
            boolean active = section == index;
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            View indicator = new View(this);
            indicator.setBackgroundColor(active ? accentColor() : (darkTheme ? 0xFF4A4A4A : 0xFFC6D6CA));
            cell.addView(indicator, new LinearLayout.LayoutParams(-1, dp(2)));
            Button tab = new Button(this, null, android.R.attr.borderlessButtonStyle);
            tab.setText(sections[i]);
            int color = active ? accentColor() : (darkTheme ? 0xFFE0E0E0 : 0xFF192C21);
            tab.setAllCaps(false);
            tab.setTextColor(color);
            tab.setTextSize(12);
            tab.setGravity(android.view.Gravity.CENTER);
            tab.setPadding(0, dp(7), 0, dp(7));
            tab.setCompoundDrawablePadding(dp(4));
            tab.setCompoundDrawables(null, navigationIcon(icons[i], color, 24), null, null);
            tab.setSelected(active);
            cell.addView(tab, new LinearLayout.LayoutParams(-1, -2));
            rigTabs.addView(cell, new LinearLayout.LayoutParams(0, -2, 1));
            tab.setOnClickListener(view -> {
                section = index;
                renderRigs();
            });
        }
        switch (section) {
            case 1 -> {
                showResult(rig, id);
                showFlightSheets(rig, id);
            }
            case 2 -> {
                showResult(rig, id);
                showActions(rig, id, name);
            }
            default -> {
                showMinerStats(rig);
                showGpuList(rig, id);
                showSystem(rig);
            }
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private android.graphics.drawable.GradientDrawable panelSurface(int color, int radius) {
        var background = new android.graphics.drawable.GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        background.setStroke(dp(1), darkTheme ? 0xFF4A4A4A : 0xFFC6D6CA);
        return background;
    }

    private android.graphics.drawable.Drawable navigationIcon(int resource, int color, int size) {
        var icon = getDrawable(resource).mutate();
        icon.setTint(color);
        icon.setBounds(0, 0, dp(size), dp(size));
        return icon;
    }

    private Button toolbarIconButton(int resource) {
        Button button = compactButton("", false);
        button.setGravity(android.view.Gravity.CENTER);
        button.setPadding(0, dp(10), 0, dp(10));
        button.setCompoundDrawables(null, navigationIcon(resource, button.getCurrentTextColor(), 24), null, null);
        return button;
    }

    private Button compactButton(String text, boolean active) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(13);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(3), dp(4), dp(3), dp(4));
        button.setTextColor(active ? 0xFF1A1A1A : (darkTheme ? 0xFFE0E0E0 : 0xFF173627));
        var surface = panelSurface(active ? 0xFF7ECF7E :
                (darkTheme ? 0xFF404040 : 0xFFF0F5F0), 4);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x263F7050), surface, null));
        return button;
    }

    private void showResult(JSONObject rig, String id) {
        JSONObject result = rig.optJSONObject("result");
        if (result != null) {
            if (result.optString("id").equals(pending.get(id))) pending.remove(id);
            String status = switch (result.optString("status")) {
                case "accepted" -> "выполнено";
                case "failed" -> "ошибка выполнения";
                default -> "результат неизвестен";
            };
            String action = switch (result.optString("action")) {
                case "flight-sheet" -> "Полётный лист";
                case "gpu-power-limit" -> "Лимит мощности";
                case "watchdog-config" -> "Настройки watchdog";
                case "autofan-config" -> "Настройки Автофана";
                case "gpu-clock" -> "Частота видеокарты";
                case "start" -> "Запуск майнера";
                case "stop" -> "Остановка майнера";
                case "restart" -> "Перезапуск майнера";
                case "reboot" -> "Перезагрузка ОС";
                default -> "Последняя команда";
            };
            if ("watchdog-config".equals(result.optString("action")) && "accepted".equals(result.optString("status"))) {
                cards.addView(label("Риг подтвердил настройки watchdog.", 14));
            } else {
                cards.addView(label(action + " · " + status, 14));
                String detail = result.optString("detail");
                if (!detail.isEmpty()) cards.addView(label(detail, 13));
            }
        }
        if (pending.containsKey(id)) cards.addView(label("Команда отправлена. Нажмите «Обновить» для проверки.", 14));
    }

    private void showActions(JSONObject rig, String id, String name) {
        LinearLayout miner = sectionCard(cards, "Майнер");
        LinearLayout first = new LinearLayout(this);
        addAction(first, name, id, "start", "Запустить", online(rig));
        addAction(first, name, id, "stop", "Остановить", online(rig));
        miner.addView(first);
        LinearLayout second = new LinearLayout(this);
        addAction(second, name, id, "restart", "Перезапустить", online(rig));
        miner.addView(second);
        LinearLayout power = sectionCard(cards, "Питание рига");
        LinearLayout powerRow = new LinearLayout(this);
        addAction(powerRow, name, id, "reboot", "Перезагрузить риг", online(rig));
        addAction(powerRow, name, id, "poweroff", "Выключить риг",
                online(rig) && rig.optBoolean("poweroff_supported"));
        power.addView(powerRow);
        JSONObject watchdog = rig.optJSONObject("watchdog");
        boolean fanSupported = rig.optJSONObject("autofan") != null;
        boolean logsSupported = rig.optBoolean("miner_log_supported");
        if (online(rig) && (watchdog == null || !fanSupported || !logsSupported)) {
            TextView help = label("Обновите агент рига до v0.6, затем обновите статус рига.", 13);
            help.setTextColor(mutedColor());
            cards.addView(help);
        }
        if (watchdog != null) {
            LinearLayout protection = sectionCard(cards, "Watchdog");
            boolean thermal = watchdog.optBoolean("temperature_enabled", !watchdog.isNull("temperature_c"));
            boolean hashrate = watchdog.optBoolean("hashrate_enabled", !watchdog.isNull("hashrate_hs"));
            JSONObject extended = watchdog.optJSONObject("extended");
            boolean extraRules = extended != null && (extended.optBoolean("gpu_error")
                    || extended.optBoolean("load_on") || extended.optBoolean("asr_on")
                    || extended.optBoolean("shares_on") || extended.optBoolean("power_on"));
            boolean active = watchdog.optBoolean("enabled", thermal || hashrate)
                    && (thermal || hashrate || extraRules);
            String state = active ? "Включён" : "Выключен";
            String caption = online(rig) ? state : state + " · риг не на связи";
            protection.addView(label(caption, 13));
            Button settings = settingsButton(protection, "Настроить пороги");
            settings.setEnabled(online(rig));
            settings.setOnClickListener(view -> showWatchdog(id, name, watchdog, rig));
        }
        LinearLayout controls = sectionCard(cards, "Управление ригом");
        if (fanSupported) {
            Button fan = menuRow(controls, "Автофан", true);
            fan.setEnabled(online(rig));
            fan.setOnClickListener(view -> showAutoFan(rig, id, name));
        }
        menuRow(controls, "Обслуживание", true).setOnClickListener(view ->
                showMaintenance(id, name, online(rig), rig.optBoolean("maintenance_supported"),
                        rig.optBoolean("ssh_service_supported"), rig.optBoolean("agent_github_update_supported"),
                        rig.optBoolean("nvidia_runfile_auto_checksum"), rig.optBoolean("amd_driver_check_supported")));
        menuRow(controls, "Команда через Яндекс Диск", true).setOnClickListener(view ->
                showDiskCommand(id, name, rig.optJSONArray("disk_commands"),
                        rig.optJSONArray("disk_command_targets")));
        menuRow(controls, "SSH · Выполнить команду", false).setOnClickListener(view ->
                startActivity(new android.content.Intent(this, SshActivity.class)
                        .putExtra("rig", id).putExtra("name", name).putExtra("dark", darkTheme)));
        LinearLayout logs = sectionCard(cards, "Журналы");
        if (logsSupported) {
            menuRow(logs, "Логи майнера", true).setOnClickListener(view -> showMinerLog(rig, id, name));
        }
        menuRow(logs, "Журнал агента", false).setOnClickListener(view -> showJournal(id, name));
    }

    private android.widget.Switch protectionSwitch(LinearLayout form, String title, boolean checked) {
        android.widget.Switch control = new android.widget.Switch(this);
        control.setText(title);
        control.setChecked(checked);
        control.setTextSize(14);
        control.setMinHeight(dp(48));
        control.setPadding(0, dp(4), dp(4), dp(4));
        form.addView(control, new LinearLayout.LayoutParams(-1, -2));
        addDivider(form);
        return control;
    }

    private void protectionNumbers(LinearLayout form, JSONObject values, java.util.Map<String, EditText> fields,
                                   String[][] specs) {
        for (String[] spec : specs) {
            EditText field = editorField(form, spec[1], 32);
            field.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
            field.setText(values.optString(spec[0], spec[2]));
            fields.put(spec[0], field);
        }
    }

    private JSONObject protectionValues(java.util.Map<String, EditText> fields) throws JSONException {
        JSONObject values = new JSONObject();
        for (var item : fields.entrySet()) {
            EditText field = item.getValue();
            double value;
            try {
                value = Double.parseDouble(field.getText().toString().trim().replace(',', '.'));
                if (!Double.isFinite(value)) throw new NumberFormatException();
            } catch (NumberFormatException error) {
                field.setError("Укажите число.");
                return null;
            }
            values.put(item.getKey(), value);
        }
        return values;
    }

    private android.widget.Spinner protectionChoice(LinearLayout form, String labelText,
                                                      String[] labels, String[] keys, String selected) {
        TextView caption = label(labelText, 12);
        caption.setTextColor(mutedColor());
        form.addView(caption);
        android.widget.Spinner spinner = new android.widget.Spinner(this);
        var adapter = new android.widget.ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setId(View.generateViewId());
        caption.setLabelFor(spinner.getId());
        spinner.setMinimumHeight(dp(36));
        spinner.setSelection(Math.max(0, java.util.Arrays.asList(keys).indexOf(selected)));
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(4);
        params.bottomMargin = dp(10);
        form.addView(spinner, params);
        return spinner;
    }

    private LinearLayout protectionSection(LinearLayout form, String title) {
        LinearLayout section = sectionCard(form, title);
        section.setBackground(panelSurface(darkTheme ? 0xFF2C2C2C : 0xFFEEF4ED, 4));
        return section;
    }

    private void showAutoFan(JSONObject rig, String id, String name) {
        JSONObject config = rig.optJSONObject("autofan");
        JSONObject actual = rig.optJSONObject("autofan_status");
        LinearLayout form = editorForm();
        if (config.optBoolean("enabled") && actual != null) {
            int count = actual.optInt("cards");
            form.addView(label(count == 0 ? "Недоступно · драйвер не открыл управление PWM."
                    : "Управление активно · карт: " + count + " · без датчика памяти: "
                    + actual.optInt("without_memory_sensor"), 14));
            if (actual.optInt("errors") > 0) form.addView(label("Ошибки управления: " + actual.optInt("errors"), 14));
        }
        var enabled = protectionSwitch(form, "Автофан", config.optBoolean("enabled"));
        LinearLayout speeds = protectionSection(form, "Обороты");
        String[] modes = {"auto", "fixed"};
        var mode = protectionChoice(speeds, "Режим", new String[]{"Автоматический", "Фиксированная скорость"},
                modes, config.optString("mode"));
        var fields = new java.util.LinkedHashMap<String, EditText>();
        protectionNumbers(speeds, config, fields, new String[][]{
                {"fixed", "Фиксированная скорость, %", "45"},
                {"minimum", "Минимальная скорость, %", "31"},
                {"maximum", "Максимальная скорость, %", "95"}
        });
        var smart = protectionSwitch(speeds, "Умный режим", config.optBoolean("smart", true));
        LinearLayout temperatures = protectionSection(form, "Температура");
        protectionNumbers(temperatures, config, fields, new String[][]{
                {"core", "Целевая температура ядра, °C", "60"},
                {"memory", "Целевая температура памяти, °C", "70"},
                {"critical", "Критическая температура, °C", "80"}
        });
        String[] actions = {"stop", "poweroff", "log"};
        var critical = protectionChoice(temperatures, "Действие при перегреве",
                new String[]{"Остановить майнер", "Выключить риг", "Записать в журнал"},
                actions, config.optString("critical_action"));
        var reboot = protectionSwitch(form, "Перезагрузить риг при ошибке управления вентиляторами",
                config.optBoolean("reboot_on_error"));
        PanelDialog dialog = editor("Автофан", form, "Сохранить");
        dialog.primary.setOnClickListener(view -> {
            try {
                JSONObject payload = protectionValues(fields);
                if (payload == null) return;
                payload.put("enabled", enabled.isChecked()).put("smart", smart.isChecked())
                        .put("reboot_on_error", reboot.isChecked()).put("mode", modes[mode.getSelectedItemPosition()])
                        .put("critical_action", actions[critical.getSelectedItemPosition()]);
                if (payload.optDouble("minimum") > payload.optDouble("maximum")
                        || payload.optDouble("critical") <= Math.max(payload.optDouble("core"), payload.optDouble("memory"))) {
                    fields.get("critical").setError("Проверьте диапазон оборотов и критическую температуру.");
                    return;
                }
                dialog.dismiss();
                send(id, "autofan-config", payload);
            } catch (JSONException error) {
                showError(error);
            }
        });
    }

    private void showWatchdog(String id, String name, JSONObject config, JSONObject rig) {
        LinearLayout form = editorForm();
        boolean hasTemperature = !config.isNull("temperature_c");
        boolean hasRate = !config.isNull("hashrate_hs");
        var master = protectionSwitch(form, "Watchdog", config.optBoolean("enabled", hasTemperature || hasRate));
        LinearLayout temperatureGroup = protectionSection(form, "Температура");
        var thermal = protectionSwitch(temperatureGroup, "Остановить майнер при перегреве",
                config.optBoolean("temperature_enabled", hasTemperature));
        EditText temperature = editorField(temperatureGroup, "Порог любой карты, °C", 3);
        temperature.setInputType(InputType.TYPE_CLASS_NUMBER);
        LinearLayout hashGroup = protectionSection(form, "Хешрейт");
        var lowRate = protectionSwitch(hashGroup, "Проверять минимальный хешрейт",
                config.optBoolean("hashrate_enabled", hasRate));
        EditText rate = editorField(hashGroup, "Минимальный хешрейт, H/s", 32);
        rate.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        if (!config.isNull("temperature_c")) temperature.setText(config.optString("temperature_c"));
        if (!config.isNull("hashrate_hs")) rate.setText(java.math.BigDecimal.valueOf(config.optDouble("hashrate_hs", 0)).stripTrailingZeros().toPlainString());
        boolean supported = rig.optBoolean("watchdog_extended");
        JSONObject saved = config.optJSONObject("extended");
        JSONObject extra = saved == null ? new JSONObject() : saved;
        var flags = new java.util.LinkedHashMap<String, android.widget.Switch>();
        var fields = new java.util.LinkedHashMap<String, EditText>();
        String[] scopes = {"rig", "miner", "algorithm"};
        String[] powerActions = {"reboot", "restart", "stop", "log"};
        android.widget.Spinner scope = null, powerAction = null;
        EditText profileName = null, profileRate = null;
        if (supported) {
            scope = protectionChoice(hashGroup, "Пороги хешрейта",
                    new String[]{"Общий для рига", "По майнеру", "По алгоритму"}, scopes, extra.optString("scope"));
            profileName = editorField(hashGroup, "Майнер или алгоритм", 100);
            profileRate = editorField(hashGroup, "Порог профиля, H/s", 32);
            profileRate.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
            JSONObject sheet = rig.optJSONObject("flight_sheet");
            JSONObject thresholds = extra.optJSONObject("thresholds");
            if (sheet != null) {
                String key = sheet.optString("algorithm".equals(extra.optString("scope")) ? "algorithm" : "miner");
                profileName.setText(key);
                if (thresholds != null) profileRate.setText(thresholds.optString(key));
            }
            protectionNumbers(hashGroup, extra, fields, new String[][]{
                    {"restart_minutes", "Перезапустить майнер при падении дольше, мин", "3"}
            });
            flags.put("reboot_on_low", protectionSwitch(hashGroup, "Перезагрузить риг, если перезапуск не помог",
                    extra.optBoolean("reboot_on_low")));
            protectionNumbers(hashGroup, extra, fields, new String[][]{
                    {"reboot_minutes", "Ждать восстановления после перезапуска, мин", "5"}
            });
            LinearLayout gpu = protectionSection(form, "GPU и сеть");
            flags.put("gpu_error", protectionSwitch(gpu, "Перезагрузить риг при ошибке GPU",
                    extra.optBoolean("gpu_error")));
            flags.put("skip_offline", protectionSwitch(gpu, "Не перезагружать риг при потере интернета",
                    extra.optBoolean("skip_offline")));
            LinearLayout shares = protectionSection(form, "Шары и нагрузка");
            flags.put("asr_on", protectionSwitch(shares, "Проверять долю принятых шар",
                    extra.optBoolean("asr_on")));
            protectionNumbers(shares, extra, fields, new String[][]{
                    {"asr_min", "Минимальная доля принятых шар (ASR), %", "95"}
            });
            flags.put("shares_on", protectionSwitch(shares, "Следить за временем без новых шар",
                    extra.optBoolean("shares_on")));
            protectionNumbers(shares, extra, fields, new String[][]{
                    {"share_minutes", "Перезапустить майнер после паузы, мин", "10"}
            });
            flags.put("load_on", protectionSwitch(shares, "Перезагрузить риг при высокой нагрузке",
                    extra.optBoolean("load_on")));
            protectionNumbers(shares, extra, fields, new String[][]{
                    {"load_max", "Порог нагрузки за 1 мин (LA)", "4"}
            });
            LinearLayout power = protectionSection(form, "Потребление");
            flags.put("power_on", protectionSwitch(power, "Контролировать суммарную мощность GPU",
                    extra.optBoolean("power_on")));
            protectionNumbers(power, extra, fields, new String[][]{
                    {"power_min", "Минимум, Вт", "180"}, {"power_max", "Максимум, Вт", "450"}
            });
            powerAction = protectionChoice(power, "Действие при выходе мощности за пределы",
                    new String[]{"Перезагрузить риг", "Перезапустить майнер", "Остановить майнер", "Записать в журнал"},
                    powerActions, extra.optString("power_action"));
        }
        final var scopeChoice = scope;
        final var powerChoice = powerAction;
        final var profileField = profileName;
        final var profileThreshold = profileRate;
        PanelDialog dialog = editor("Watchdog", form, "Применить");
        dialog.primary.setOnClickListener(view -> {
            String tempText = temperature.getText().toString().trim();
            String rateText = rate.getText().toString().trim().replace(',', '.');
            int degrees = tempText.matches("[0-9]{1,3}") ? Integer.parseInt(tempText) : 0;
            if ((thermal.isChecked() || !tempText.isEmpty()) && (degrees < 1 || degrees > 125)) {
                temperature.setError("Укажите целое число от 1 до 125.");
                return;
            }
            double hashrate = rateText.matches("[0-9]+(?:\\.[0-9]+)?") ? Double.parseDouble(rateText) : 0;
            if (((lowRate.isChecked() && (!supported || scopeChoice.getSelectedItemPosition() == 0)) || !rateText.isEmpty()) && !(hashrate > 0 && hashrate <= 1e24)) {
                rate.setError("Укажите положительный хешрейт в H/s.");
                return;
            }
            try {
                JSONObject payload = new JSONObject();
                payload.put("enabled", master.isChecked());
                payload.put("temperature_enabled", thermal.isChecked());
                payload.put("hashrate_enabled", lowRate.isChecked());
                if (!tempText.isEmpty()) payload.put("temperature_c", degrees);
                if (!rateText.isEmpty()) payload.put("hashrate_hs", hashrate);
                if (supported) {
                    JSONObject advanced = protectionValues(fields);
                    if (advanced == null) return;
                    for (var item : flags.entrySet()) advanced.put(item.getKey(), item.getValue().isChecked());
                    String selectedScope = scopes[scopeChoice.getSelectedItemPosition()];
                    advanced.put("scope", selectedScope)
                            .put("power_action", powerActions[powerChoice.getSelectedItemPosition()]);
                    String profileKey = profileField.getText().toString().trim();
                    String profileValue = profileThreshold.getText().toString().trim().replace(',', '.');
                    JSONObject allThresholds = extra.optJSONObject("thresholds");
                    JSONObject thresholds = allThresholds == null ? new JSONObject() : new JSONObject(allThresholds.toString());
                    if (!"rig".equals(selectedScope) && !profileValue.isEmpty()) {
                        double value;
                        try {
                            value = Double.parseDouble(profileValue);
                        } catch (NumberFormatException error) {
                            value = 0;
                        }
                        if (profileKey.isEmpty() || !(value > 0 && value <= 1e24)) {
                            profileThreshold.setError("Укажите профиль и положительный порог.");
                            return;
                        }
                        thresholds.put(profileKey, value);
                    }
                    if (!"rig".equals(selectedScope) && lowRate.isChecked() && thresholds.length() == 0) {
                        profileThreshold.setError("Добавьте порог для майнера или алгоритма.");
                        return;
                    }
                    advanced.put("thresholds", thresholds);
                    payload.put("extended", advanced);
                }
                dialog.dismiss();
                send(id, "watchdog-config", payload);
            } catch (JSONException error) {
                showError(error);
            }
        });
    }

    private void showMinerStats(JSONObject rig) {
        JSONObject sheet = rig.optJSONObject("flight_sheet");
        boolean running = "active".equals(rig.optString("miner"));
        LinearLayout summary = sectionCard(cards, "Майнер");
        String name = sheet == null ? "Майнер" : sheet.optString("miner", "Майнер");
        String state = running ? "Служба запущена" : "Служба не запущена";
        summary.addView(label(name + (online(rig) ? " · " : " · Последний статус: ") + state, 14));
        JSONObject stats = online(rig) ? rig.optJSONObject("miner_stats") : null;
        if (stats != null && System.currentTimeMillis() / 1000 - stats.optLong("sampled_at") <= 60) {
            String algorithm = sheet == null ? "" : sheet.optString("algorithm");
            String version = stats.optString("version", "");
            if (!version.isEmpty()) summary.addView(label("Версия майнера · " + version, 13));
            long accepted = stats.optLong("accepted", -1);
            long rejected = stats.optLong("rejected", -1);
            long stale = stats.optLong("stale", -1);
            LinearLayout metrics = new LinearLayout(this);
            addMinerMetric(metrics, "Хешрейт", formatHashrate(stats.optDouble("hashrate_hs")));
            addMinerMetric(metrics, "Принято", accepted < 0 ? "—" : Long.toString(accepted));
            addMinerMetric(metrics, "Отклонено", rejected < 0 ? "—" : Long.toString(rejected));
            summary.addView(metrics, new LinearLayout.LayoutParams(-1, -2));
            if (!algorithm.isEmpty()) summary.addView(label(algorithm, 12));
            if (stale >= 0) summary.addView(label("Просрочено " + stale, 12));
            if (accepted >= 0 && rejected >= 0 && accepted + rejected > 0) {
                summary.addView(label(String.format(java.util.Locale.getDefault(), "%.1f%% принято",
                        100.0 * accepted / (accepted + rejected)), 12));
            }
            long uptime = stats.optLong("uptime_seconds", -1);
            if (uptime >= 0) summary.addView(label("Майнер работает · "
                    + uptime / 3600 + " ч " + (uptime / 60 % 60) + " мин", 13));
        } else if (running && online(rig)) {
            summary.addView(label("Свежий хешрейт недоступен.", 13));
        }
        JSONArray history = rig.optJSONArray("hashrate_history");
        if (history != null && history.length() > 0) {
            summary.addView(label("История хешрейта", 13));
            summary.addView(hashrateChart(history), new LinearLayout.LayoutParams(-1, dp(60)));
        }
    }

    private void addMinerMetric(LinearLayout row, String title, String value) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(0, dp(8), dp(4), dp(8));
        TextView caption = label(title.toUpperCase(java.util.Locale.getDefault()), 10);
        caption.setTextColor(mutedColor());
        column.addView(caption);
        TextView number = label(value, 16);
        number.setTypeface(null, android.graphics.Typeface.BOLD);
        column.addView(number);
        row.addView(column, new LinearLayout.LayoutParams(0, -2, 1));
    }

    private String formatHashrate(double rate) {
        if (!Double.isFinite(rate)) return "— H/s";
        String[] units = {"H/s", "kH/s", "MH/s", "GH/s", "TH/s", "PH/s"};
        int unit = 0;
        while (rate >= 1000 && unit < units.length - 1) {
            rate /= 1000;
            unit++;
        }
        return String.format(java.util.Locale.getDefault(), "%.2f %s", rate, units[unit]);
    }

    private android.view.View hashrateChart(JSONArray history) {
        android.view.View graph = new android.view.View(this) {
            private final android.graphics.Paint paint =
                    new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

            @Override
            protected void onDraw(android.graphics.Canvas canvas) {
                super.onDraw(canvas);
                double peak = 1;
                long first = Long.MAX_VALUE;
                long last = 0;
                for (int i = 0; i < history.length(); i++) {
                    JSONArray point = history.optJSONArray(i);
                    if (point == null || !Double.isFinite(point.optDouble(1))) continue;
                    peak = Math.max(peak, point.optDouble(1));
                    first = Math.min(first, point.optLong(0));
                    last = Math.max(last, point.optLong(0));
                }
                if (last == 0) return;
                long range = Math.max(15, last - first + 15);
                float baseline = getHeight() - dp(1);
                float width = Math.max(1, getWidth() * 15f / range - dp(2));
                paint.setColor(darkTheme ? 0xFF4A4A4A : 0xFFC6D6CA);
                canvas.drawRect(0, baseline, getWidth(), getHeight(), paint);
                for (int i = 0; i < history.length(); i++) {
                    JSONArray point = history.optJSONArray(i);
                    if (point == null || !Double.isFinite(point.optDouble(1))) continue;
                    float x = getWidth() * (float) (point.optLong(0) - first) / range;
                    double fraction = Math.max(0, point.optDouble(1) / peak);
                    float top = baseline - (baseline - dp(2)) * (float) fraction;
                    paint.setColor(darkTheme ? 0xFF1A3A27 : 0xFFD1E8D5);
                    canvas.drawRect(x, top, x + width, baseline, paint);
                    paint.setColor(accentColor());
                    canvas.drawRect(x, top, x + width, Math.min(baseline, top + dp(2)), paint);
                }
            }
        };
        graph.setContentDescription("График истории хешрейта");
        return graph;
    }

    private String gpuHashrate(JSONObject rig, String gpuId) {
        JSONObject stats = online(rig) ? rig.optJSONObject("miner_stats") : null;
        JSONObject cards = stats == null ? null : stats.optJSONObject("gpu_hashrate_hs");
        return cards == null || cards.isNull(gpuId) ? "" : formatHashrate(cards.optDouble(gpuId));
    }

    private void showGpuList(JSONObject rig, String id) {
        JSONArray gpu = rig.optJSONArray("gpu");
        JSONArray ids = rig.optJSONArray("gpu_ids");
        LinearLayout list = sectionCard(cards, "Видеокарты");
        if (gpu == null || gpu.length() == 0) {
            list.addView(label("Данные видеокарт недоступны.", 13));
            return;
        }
        double combinedPower = 0;
        int measured = 0;
        for (int i = 0; i < gpu.length(); i++) {
            if (i > 0) addDivider(list);
            String[] fields = gpu.optString(i, "").split(",\\s*", 3);
            String model = fields[0].trim().isEmpty() ? "Видеокарта" : fields[0].trim();
            String gpuId = ids == null || ids.isNull(i) ? "" : ids.optString(i);
            double temp = gpuNumber(fields, 1), watts = gpuNumber(fields, 2);
            if (Double.isFinite(watts) && watts >= 0) {
                combinedPower += watts;
                measured++;
            }
            String temperature = Double.isFinite(temp) ? String.format(java.util.Locale.getDefault(), "%.0f °C", temp) : "— °C";
            String power = Double.isFinite(watts) && watts >= 0
                    ? String.format(java.util.Locale.getDefault(), "%.0f Вт", watts) : "— Вт";
            LinearLayout row = new LinearLayout(this);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(52));
            TextView title = label(model, 13);
            title.setTextColor(accentColor());
            title.setTextIsSelectable(false);
            title.setPadding(0, dp(8), dp(12), dp(8));
            row.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
            String rate = gpuHashrate(rig, gpuId);
            TextView telemetry = label((rate.isEmpty() ? "" : rate + "\n") + temperature + " · " + power, 12);
            telemetry.setGravity(android.view.Gravity.END);
            telemetry.setTextIsSelectable(false);
            telemetry.setTextColor(mutedColor());
            row.addView(telemetry);
            row.setFocusable(true);
            row.setOnClickListener(view -> showTuning(rig, id, gpuId, model));
            list.addView(row);
        }
        if (measured > 0) {
            String coverage = measured == gpu.length() ? "" : " · " + measured + " из " + gpu.length();
            addDivider(list);
            systemLine(list, "Потребление", String.format(java.util.Locale.getDefault(), "%.0f Вт", combinedPower) + coverage);
        }
    }

    private void showSystem(JSONObject rig) {
        JSONObject system = rig.optJSONObject("system");
        if (system == null) return;
        LinearLayout panel = sectionCard(cards, "");
        String id = rig.optString("id");
        boolean expanded = id.equals(expandedSystemRig);
        Button heading = new Button(this, null, android.R.attr.borderlessButtonStyle);
        heading.setAllCaps(false);
        heading.setGravity(android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
        heading.setPadding(0, 0, 0, 0);
        heading.setText((expanded ? "▾ " : "▸ ") + "Система");
        int normalColor = heading.getCurrentTextColor();
        if (expanded) heading.setTextColor(accentColor());
        panel.addView(heading, new LinearLayout.LayoutParams(-1, dp(44)));
        LinearLayout details = new LinearLayout(this);
        details.setOrientation(LinearLayout.VERTICAL);
        details.setVisibility(expanded ? View.VISIBLE : View.GONE);
        panel.addView(details);
        heading.setOnClickListener(view -> {
            boolean open = details.getVisibility() != View.VISIBLE;
            expandedSystemRig = open ? id : null;
            details.setVisibility(open ? View.VISIBLE : View.GONE);
            heading.setText((open ? "▾ " : "▸ ") + "Система");
            heading.setTextColor(open ? accentColor() : normalColor);
        });

        LinearLayout hardware = systemGroup(details, "Оборудование");
        String cpu = system.optString("cpu", "");
        int threads = system.optInt("cpu_threads");
        if (threads > 0) cpu += (cpu.isEmpty() ? "" : " · ") + threads + " лог. CPU";
        systemLine(hardware, "Процессор", cpu);
        systemLine(hardware, "Плата",
                (system.optString("board_vendor") + " " + system.optString("board_model")).trim());
        systemLine(hardware, "BIOS",
                (system.optString("bios_version") + " " + system.optString("bios_date")).trim());
        JSONObject storage = system.optJSONObject("storage");
        if (storage != null) {
            systemLine(hardware, "Системный раздел", storage.optString("source", ""));
            JSONArray drives = storage.optJSONArray("disks");
            if (drives != null) {
                for (int i = 0; i < drives.length(); i++) {
                    JSONObject drive = drives.optJSONObject(i);
                    if (drive == null) continue;
                    String description = drive.optString("model", "").trim();
                    if (description.isEmpty()) description = drive.optString("device", "");
                    long size = drive.optLong("size", -1);
                    if (size >= 0) description += " · " + gibibytes(size);
                    String transport = drive.optString("transport", "");
                    if (!transport.isEmpty() && !drive.isNull("transport")) description += " · " + transport;
                    systemLine(hardware, "Накопитель", description);
                }
            }
        }
        LinearLayout software = systemGroup(details, "ПО");
        systemLine(software, "ОС", (system.optString("os") + " " + system.optString("arch")).trim());
        String kernel = system.optString("kernel", "");
        systemLine(software, "Ядро", kernel);
        JSONObject drivers = system.optJSONObject("gpu_drivers");
        if (drivers != null) {
            for (var names = drivers.keys(); names.hasNext();) {
                String driver = names.next();
                String version = drivers.isNull(driver) ? "" : drivers.optString(driver);
                String title = switch (driver) {
                    case "nvidia", "nouveau" -> "Драйвер NVIDIA";
                    case "amdgpu", "radeon" -> "Драйвер AMD";
                    default -> "Драйвер GPU";
                };
                systemLine(software, title, "nvidia".equals(driver) && !version.isEmpty() ? version
                        : version.isEmpty() ? driver : driver + " · " + version);
            }
        }
        JSONObject graphics = system.optJSONObject("graphics_packages");
        if (graphics != null) {
            for (var names = graphics.keys(); names.hasNext();) {
                String packageName = names.next();
                systemLine(software, packageName, graphics.optString(packageName));
            }
        }
        LinearLayout resources = systemGroup(details, "Ресурсы");
        JSONArray averages = system.optJSONArray("load");
        if (averages != null && averages.length() >= 3) {
            systemLine(resources, "Нагрузка за 1 / 5 / 15 мин",
                    String.format(java.util.Locale.getDefault(), "%.2f / %.2f / %.2f",
                            averages.optDouble(0), averages.optDouble(1), averages.optDouble(2)));
        }
        double temperature = system.optDouble("cpu_temp_c");
        if (Double.isFinite(temperature)) {
            systemLine(resources, "Температура CPU", String.format(java.util.Locale.getDefault(),
                    "%.0f °C", temperature));
        }
        systemLine(resources, "Доступно ОЗУ", storageValue(system, "memory_available", "memory_total"));
        if (storage != null) systemLine(resources, "Свободно на диске", storageValue(storage, "free", "total"));
        LinearLayout networkGroup = systemGroup(details, "Сеть");
        String externalIp = system.isNull("public_ipv4") ? "" : system.optString("public_ipv4");
        LinearLayout publicAddress = new LinearLayout(this);
        publicAddress.setGravity(android.view.Gravity.CENTER_VERTICAL);
        publicAddress.addView(label(externalIp.isEmpty() ? "недоступен" : externalIp, 13),
                new LinearLayout.LayoutParams(0, -2, 1));
        if (!externalIp.isEmpty()) {
            Button copyIp = compactButton("Копировать", false);
            copyIp.setMinimumHeight(dp(36));
            copyIp.setPadding(dp(8), 0, dp(8), 0);
            copyIp.setContentDescription("Скопировать внешний IPv4");
            copyIp.setOnClickListener(view -> copyText("Внешний IPv4", externalIp));
            publicAddress.addView(copyIp, new LinearLayout.LayoutParams(-2, -2));
        }
        systemRow(networkGroup, "Внешний IPv4", publicAddress);

        JSONArray network = system.optJSONArray("network");
        boolean hasAddresses = false;
        for (int i = 0; network != null && i < network.length(); i++) {
            JSONObject iface = network.optJSONObject(i);
            if (iface == null) continue;
            JSONArray ips = iface.optJSONArray("ips");
            java.util.ArrayList<String> addresses = new java.util.ArrayList<>();
            for (int j = 0; ips != null && j < ips.length(); j++) {
                if (!ips.isNull(j) && !ips.optString(j).trim().isEmpty()) addresses.add(ips.optString(j));
            }
            if (addresses.isEmpty()) continue;
            hasAddresses = true;
            systemLine(networkGroup, "Локальный IP", String.join("\n", addresses));
            systemLine(networkGroup, "Интерфейс", iface.optString("name", "—"));
            systemLine(networkGroup, "MAC", iface.optString("mac", "—"));
        }
        if (!hasAddresses) {
            systemLine(networkGroup, "Локальный IP", "Агент не передал данные");
            systemLine(networkGroup, "Интерфейс", "—");
            systemLine(networkGroup, "MAC", "—");
        }
    }

    private LinearLayout systemGroup(LinearLayout panel, String title) {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        TextView heading = label(title.toUpperCase(java.util.Locale.getDefault()), 12);
        heading.setTextColor(mutedColor());
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        heading.setPadding(0, dp(12), 0, dp(4));
        group.addView(heading);
        panel.addView(group);
        return group;
    }

    private void systemLine(LinearLayout panel, String name, String value) {
        if (value.trim().isEmpty()) return;
        systemRow(panel, name, label(value, 13));
    }

    private void systemRow(LinearLayout panel, String name, View value) {
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, dp(6), 0, dp(6));
        TextView key = label(name, 13);
        key.setTextColor(mutedColor());
        key.setPadding(0, 0, dp(8), 0);
        row.addView(key, new LinearLayout.LayoutParams(0, -2, 2));
        row.addView(value, new LinearLayout.LayoutParams(0, -2, 3));
        panel.addView(row);
        addDivider(panel);
    }

    private String storageValue(JSONObject data, String freeKey, String totalKey) {
        long free = data.optLong(freeKey, -1), total = data.optLong(totalKey, -1);
        if (free < 0) return "";
        return total < 0 ? gibibytes(free) : gibibytes(free) + " из " + gibibytes(total);
    }

    private String gibibytes(long bytes) {
        return String.format(java.util.Locale.getDefault(), "%.1f ГиБ", bytes / 1073741824.0);
    }

    private double gpuNumber(String[] fields, int index) {
        if (index >= fields.length) return Double.NaN;
        try {
            return Double.parseDouble(fields[index].trim());
        } catch (NumberFormatException error) {
            return Double.NaN;
        }
    }

    private void showFlightSheets(JSONObject rig, String id) {
        JSONObject current = rig.optJSONObject("flight_sheet");
        LinearLayout active = sectionCard(cards, "Активный полётный лист");
        if (current == null) {
            active.addView(label("Риг ещё не получил полётный лист.", 14));
        } else {
            systemLine(active, "Название", current.optString("name"));
            systemLine(active, "Майнер", current.optString("miner"));
            systemLine(active, "Алгоритм", current.optString("algorithm"));
        }
        LinearLayout actions = sectionCard(cards, "Управление");
        boolean hasDraft = preferences.contains("sheet-" + id);
        if (hasDraft) actions.addView(label("Черновик сохранён на телефоне.", 13));
        Button create = menuRow(actions, hasDraft ? "Открыть черновик" : "Создать полётный лист", true);
        create.setOnClickListener(view -> editFlightSheet(rig, id));
        if (!online(rig)) {
            actions.addView(label("Когда риг выйдет на связь, обновите статус и отправьте черновик.", 13));
        } else if (!rig.optBoolean("flight_sheet_supported")) {
            actions.addView(label("Для отправки полётного листа обновите агент рига.", 13));
        }
        menuRow(actions, "Кошельки", false).setOnClickListener(view -> editWallet(id, null));
    }

    private String walletKey(String id) {
        return "wallets-" + id;
    }

    private JSONArray wallets(String id) {
        try {
            return new JSONArray(preferences.getString(walletKey(id), "[]"));
        } catch (JSONException error) {
            return new JSONArray();
        }
    }

    private void editWallet(String id, EditText target) {
        JSONArray saved = wallets(id);
        JSONArray common = wallets("global");
        String[] names = new String[saved.length() + common.length() + 1];
        for (int i = 0; i < names.length - 1; i++) {
            JSONObject wallet = i < saved.length() ? saved.optJSONObject(i) : common.optJSONObject(i - saved.length());
            names[i] = wallet.optString("name") + " · " + wallet.optString("coin");
        }
        names[names.length - 1] = "+ Новый кошелёк";
        LinearLayout form = editorForm();
        PanelDialog dialog = new PanelDialog("Кошельки", form, null, null);
        for (int i = 0; i < names.length; i++) {
            int index = i;
            menuRow(form, names[i], i < names.length - 1).setOnClickListener(view -> {
                dialog.dismiss();
                if (index == names.length - 1) {
                    createWallet(id, target);
                    return;
                }
                JSONObject wallet = index < saved.length() ? saved.optJSONObject(index)
                        : common.optJSONObject(index - saved.length());
                if (target != null) target.setText(wallet.optString("address"));
                else new PanelDialog(names[index], selectableMessage(
                        wallet.optString("address") + "\n" + wallet.optString("source")), null, null).show();
            });
        }
        dialog.show();
    }

    private void createWallet(String id, EditText target) {
        LinearLayout form = editorForm();
        EditText coin = editorField(form, "Тикер монеты", 16);
        EditText address = editorField(form, "Публичный адрес / логин пула", 256);
        EditText name = editorField(form, "Имя кошелька", 80);
        EditText source = editorField(form, "Источник (необязательно)", 80);
        android.widget.CheckBox global = new android.widget.CheckBox(this);
        global.setText("Для всех ригов");
        form.addView(global);
        PanelDialog dialog = editor("Новый кошелёк", form, "Сохранить");
        dialog.primary.setOnClickListener(view -> {
            for (EditText field : new EditText[]{coin, address, name}) {
                if (field.getText().toString().trim().isEmpty()) {
                    field.setError("Заполните поле");
                    return;
                }
            }
            JSONObject wallet = new JSONObject();
            try {
                wallet.put("coin", coin.getText().toString().trim())
                        .put("address", address.getText().toString().trim())
                        .put("name", name.getText().toString().trim())
                        .put("source", source.getText().toString().trim());
            } catch (JSONException error) {
                throw new IllegalStateException(error);
            }
            String owner = global.isChecked() ? "global" : id;
            preferences.edit().putString(walletKey(owner), wallets(owner).put(wallet).toString()).apply();
            if (target != null) target.setText(wallet.optString("address"));
            dialog.dismiss();
        });
    }

    private void editFlightSheet(JSONObject rig, String id) {
        LinearLayout form = editorForm();
        boolean advanced = rig.optBoolean("extended_flight_sheet_supported");
        boolean canSend = online(rig) && disk != null && rig.optBoolean("flight_sheet_supported");
        String[] keys = {"name", "miner", "algorithm", "wallet", "worker", "pool",
                "install_url", "wallet_template", "password", "extra"};
        String[] labels = {"Название полётного листа", "Имя майнера", "Хеш-алгоритм",
                "Публичный адрес / логин пула", "Имя воркера", "Адреса пулов",
                "Установочный URL", "Шаблон кошелька и воркера", "Пароль пула",
                "Дополнительные параметры"};
        int[] limits = {80, 40, 48, 256, 80, 1024, 1024, 256, 256, 256};
        int[] order = {0, 1, 6, 2, 3, 4, 7, 5, 8, 9};

        JSONObject draft;
        try {
            draft = new JSONObject(preferences.getString("sheet-" + id, "{}"));
        } catch (JSONException error) {
            draft = new JSONObject();
        }
        EditText[] fields = new EditText[keys.length];
        for (int i : order) {
            form.addView(label(labels[i], 14));
            fields[i] = editorField(form, labels[i], limits[i]);
            if (i == 5) {
                fields[i].setSingleLine(false);
                fields[i].setMinLines(2);
                fields[i].setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            } else if (i == 6) {
                fields[i].setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            } else if (i == 8) {
                fields[i].setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            }
            fields[i].setText(i == 8 ? "" : draft.optString(keys[i]));
            if (i == 3) settingsButton(form, "Выбрать кошелёк")
                    .setOnClickListener(view -> editWallet(id, fields[3]));
        }
        form.addView(label("Пароль пула вводится при отправке и не сохраняется в черновике.", 14));
        PanelDialog editorDialog = new PanelDialog("Полётный лист", form,
                canSend ? "Отправить на риг" : "Сохранить черновик",
                canSend ? "Сохранить черновик" : null);
        editorDialog.show();
        android.view.View.OnClickListener save = view -> {
            boolean sending = canSend && view == editorDialog.primary;
            if (sending && (busy || !online(rig))) {
                fields[0].setError("Обновите статус рига перед отправкой.");
                return;
            }
            JSONObject sheet = new JSONObject();
            try {
                for (int i : order) {
                    String value = fields[i].getText().toString().trim();
                    if (sending && value.isEmpty() && i < 6 && i != 4) {
                        fields[i].setError("Заполните поле");
                        return;
                    }
                    sheet.put(keys[i], value);
                }
                if (sending && !sheet.optString("miner").matches("[A-Za-z0-9_.-]+")) {
                    fields[1].setError("Допустимы латиница, цифры, точка, дефис и подчёркивание");
                    return;
                }
                if (sending && !sheet.optString("algorithm").matches("[A-Za-z0-9_./-]+")) {
                    fields[2].setError("Проверьте имя алгоритма");
                    return;
                }
                JSONObject saved = new JSONObject(sheet.toString());
                saved.remove("password");
                preferences.edit().putString("sheet-" + id, saved.toString()).apply();
                if (sending && !advanced) {
                    for (int i = 6; i < keys.length; i++) {
                        if (!sheet.optString(keys[i]).isEmpty()) {
                            fields[i].setError("Обновите агент для отправки дополнительных полей.");
                            return;
                        }
                        sheet.remove(keys[i]);
                    }
                    String pools = sheet.optString("pool");
                    if (pools.length() > 256 || pools.contains("\n") || pools.contains("\r")) {
                        fields[5].setError("Обновите агент для отправки нескольких пулов.");
                        return;
                    }
                }
                editorDialog.dismiss();
                if (sending) send(id, "flight-sheet", sheet);
                else renderRigs();
            } catch (JSONException error) {
                showError(error);
            }
        };
        editorDialog.primary.setOnClickListener(save);
        if (canSend) editorDialog.secondary.setOnClickListener(save);
    }

    private JSONObject tuningEntry(JSONObject rig, String field, String gpuId) {
        JSONArray entries = rig.optJSONArray(field);
        if (gpuId.isEmpty() || entries == null) return null;
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry != null && gpuId.equals(entry.optString("id"))) return entry;
        }
        return null;
    }

    private void showTuning(JSONObject rig, String id, String gpuId, String model) {
        if (busy) return;
        JSONObject limits = tuningEntry(rig, "gpu_power_limits", gpuId);
        JSONObject clocks = tuningEntry(rig, "gpu_clocks", gpuId);
        LinearLayout form = editorForm();
        form.addView(label(model, 16));
        String rate = gpuHashrate(rig, gpuId);
        if (!rate.isEmpty()) systemLine(form, "Хешрейт карты", rate);
        boolean connected = online(rig);
        if (!connected) form.addView(label("Риг не на связи.", 14));
        if (limits == null && clocks == null) {
            form.addView(label(rig.has("gpu_ids")
                    ? "Тюнинг этой карты недоступен."
                    : "Для тюнинга из карточки обновите агент рига.", 14));
        }
        if (limits != null) {
            form.addView(label("Лимит: " + limits.optString("current", "—") + " Вт · "
                    + limits.optInt("min") + "–" + limits.optInt("max") + " Вт", 14));
            Button edit = settingsButton(form, "Изменить лимит мощности");
            edit.setEnabled(connected);
            edit.setOnClickListener(view -> editPowerLimit(id, limits));
        }
        if (clocks != null) {
            form.addView(label("Сейчас · ядро " + clocks.optString("core", "—") + " МГц · Память "
                    + clocks.optString("memory", "—") + " МГц", 14));
            addClockOffset(form, clocks, id, "core_offset", "Смещение частоты ядра", connected);
            Button core = settingsButton(form, "Фиксированная частота ядра");
            addClockOffset(form, clocks, id, "memory_offset", "Смещение частоты памяти", connected);
            Button memory = settingsButton(form, "Lock Memory Clock");
            core.setEnabled(connected && clocks.optInt("core_max") > 0);
            memory.setEnabled(connected && clocks.optInt("memory_max") > 0);
            core.setOnClickListener(view -> editClock(id, clocks, "core", "Ядро"));
            memory.setOnClickListener(view -> editClock(id, clocks, "memory", "Lock Memory Clock"));
        }
        new PanelDialog("Тюнинг видеокарты", form, null, null).show();
    }

    private void addClockOffset(LinearLayout form, JSONObject gpu, String id, String kind,
                                String title, boolean connected) {
        boolean supported = !gpu.isNull(kind);
        Button button = settingsButton(form, title + (supported ? " · " + gpu.optInt(kind) + " МГц"
                : " · недоступно"));
        button.setEnabled(supported && connected);
        button.setOnClickListener(view -> {
            LinearLayout editor = editorForm();
            EditText input = editorField(editor, "Смещение, МГц", 11);
            input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
            input.setText(gpu.optString(kind));
            PanelDialog dialog = editor(title, editor, "Применить");
            dialog.primary.setOnClickListener(action -> {
                int offset;
                try {
                    offset = Integer.parseInt(input.getText().toString().trim());
                } catch (NumberFormatException error) {
                    input.setError("Введите целое число со знаком. 0 сбрасывает смещение.");
                    return;
                }
                if (busy) return;
                dialog.dismiss();
                sendClock(id, gpu, kind, offset);
            });
        });
    }

    private void editClock(String id, JSONObject gpu, String kind, String title) {
        LinearLayout form = editorForm();
        EditText field = editorField(form, "Фиксированная частота, МГц", 6);
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        int maximum = gpu.optInt(kind + "_max");
        form.addView(label("Максимум по данным драйвера: " + maximum + " МГц.", 14));
        PanelDialog dialog = new PanelDialog(gpu.optString("name") + " · " + title,
                form, "Применить", "Сбросить");
        dialog.show();
        dialog.secondary.setOnClickListener(view -> {
            dialog.dismiss();
            sendClock(id, gpu, kind, 0);
        });
        dialog.primary.setOnClickListener(view -> {
            if (busy) return;
            int mhz;
            try {
                mhz = Integer.parseInt(field.getText().toString());
            } catch (NumberFormatException error) {
                field.setError("Введите число в МГц");
                return;
            }
            if (mhz < 1 || mhz > maximum) {
                field.setError("Частота должна быть положительной и не выше " + maximum + " МГц");
                return;
            }
            dialog.dismiss();
            sendClock(id, gpu, kind, mhz);
        });
    }

    private void sendClock(String id, JSONObject gpu, String kind, int mhz) {
        try {
            JSONObject payload = new JSONObject().put("gpu", gpu.optString("id"))
                    .put("kind", kind).put("mhz", mhz);
            send(id, "gpu-clock", payload);
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
    }

    private void editPowerLimit(String id, JSONObject gpu) {
        LinearLayout form = editorForm();
        EditText watts = editorField(form, "Лимит мощности, Вт", 5);
        watts.setInputType(InputType.TYPE_CLASS_NUMBER);
        int min = gpu.optInt("min");
        int max = gpu.optInt("max");
        form.addView(label("Допустимый диапазон " + min + "–" + max + " Вт", 14));
        PanelDialog dialog = editor(gpu.optString("name"), form, "Применить");
        dialog.primary.setOnClickListener(view -> {
            if (busy) return;
            int value;
            try {
                value = Integer.parseInt(watts.getText().toString());
            } catch (NumberFormatException error) {
                watts.setError("Введите число");
                return;
            }
            if (value < min || value > max) {
                watts.setError("Значение вне диапазона видеокарты");
                return;
            }
            JSONObject data = new JSONObject();
            try {
                data.put("gpu", gpu.optString("id")).put("watts", value);
            } catch (JSONException error) {
                throw new IllegalStateException(error);
            }
            dialog.dismiss();
            send(id, "gpu-power-limit", data);
        });
    }

    private LinearLayout editorForm() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(16);
        form.setPadding(padding, padding, padding, padding);
        return form;
    }

    private EditText editorField(LinearLayout form, String title, int limit) {
        TextView caption = label(title, 12);
        caption.setTextColor(mutedColor());
        form.addView(caption);
        EditText input = new EditText(this);
        input.setId(View.generateViewId());
        caption.setLabelFor(input.getId());
        input.setSingleLine(true);
        input.setTextSize(14);
        input.setMinHeight(dp(36));
        input.setPadding(dp(10), dp(6), dp(10), dp(6));
        input.setBackground(panelSurface(darkTheme ? 0xFF2C2C2C : 0xFFEEF4ED, 4));
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(limit)});
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(4);
        params.bottomMargin = dp(10);
        form.addView(input, params);
        return input;
    }

    private final class PanelDialog extends Dialog {
        private final Button primary;
        private final Button secondary;

        PanelDialog(String title, View content, String action, String extraAction) {
            super(MainActivity.this, darkTheme ? R.style.PanelDialogDark : R.style.PanelDialogLight);
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

            int surface = darkTheme ? 0xFF363636 : 0xFFFFFFFF;
            int chrome = darkTheme ? 0xFF222222 : 0xFFE9F1E9;
            LinearLayout panel = new LinearLayout(MainActivity.this) {
                @Override
                protected void onMeasure(int widthSpec, int heightSpec) {
                    int maxHeight = Math.min(View.MeasureSpec.getSize(heightSpec),
                            Math.round(getResources().getDisplayMetrics().heightPixels * 0.89f));
                    super.onMeasure(widthSpec, View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST));
                }
            };
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setBackground(panelSurface(surface, 8));
            panel.setClipToOutline(true);
            panel.setPadding(dp(1), dp(1), dp(1), dp(1));

            LinearLayout header = new LinearLayout(MainActivity.this);
            header.setGravity(android.view.Gravity.CENTER_VERTICAL);
            header.setPadding(dp(16), dp(12), dp(16), dp(12));
            header.setBackgroundColor(chrome);
            TextView heading = label(title, 16);
            heading.setTypeface(null, android.graphics.Typeface.BOLD);
            if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
            header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
            Button cross = compactButton("×", false);
            cross.setContentDescription("Закрыть");
            cross.setMinimumHeight(dp(36));
            var crossParams = new LinearLayout.LayoutParams(dp(36), -2);
            crossParams.setMarginStart(dp(8));
            header.addView(cross, crossParams);
            cross.setOnClickListener(view -> dismiss());
            panel.addView(header, new LinearLayout.LayoutParams(-1, -2));
            addDivider(panel);

            ScrollView body = new ScrollView(MainActivity.this);
            body.addView(content, new ScrollView.LayoutParams(-1, -2));
            panel.addView(body, new LinearLayout.LayoutParams(-1, -2, 1));
            addDivider(panel);

            LinearLayout footer = new LinearLayout(MainActivity.this);
            footer.setOrientation(LinearLayout.VERTICAL);
            footer.setPadding(dp(16), dp(12), dp(16), dp(12));
            footer.setBackgroundColor(chrome);
            LinearLayout actions = new LinearLayout(MainActivity.this);
            Button close = compactButton("Закрыть", false);
            close.setMinimumHeight(dp(44));
            close.setOnClickListener(view -> dismiss());
            var closeParams = new LinearLayout.LayoutParams(0, -1, 1);
            if (action != null) closeParams.setMarginEnd(dp(8));
            actions.addView(close, closeParams);
            primary = action == null ? null : compactButton(action, true);
            if (primary != null) {
                primary.setMinimumHeight(dp(44));
                actions.addView(primary, new LinearLayout.LayoutParams(0, -1, 1));
            } else {
                actions.addView(new View(MainActivity.this), new LinearLayout.LayoutParams(0, 0, 1));
            }
            footer.addView(actions, new LinearLayout.LayoutParams(-1, -2));
            secondary = extraAction == null ? null : compactButton(extraAction, false);
            if (secondary != null) {
                secondary.setMinimumHeight(dp(44));
                var extraParams = new LinearLayout.LayoutParams(-1, -2);
                extraParams.topMargin = dp(8);
                footer.addView(secondary, extraParams);
            }
            panel.addView(footer, new LinearLayout.LayoutParams(-1, -2));

            setTitle(title);
            setContentView(panel);
            var window = getWindow();
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.8f);
            window.setLayout(Math.min(dp(540), getResources().getDisplayMetrics().widthPixels - dp(24)), -2);
        }
    }

    private PanelDialog editor(String title, LinearLayout form, String action) {
        PanelDialog dialog = new PanelDialog(title, form, action, null);
        dialog.show();
        return dialog;
    }

    private void showDiskCommand(String id, String name, JSONArray available, JSONArray targets) {
        if (busy || disk == null) return;
        LinearLayout form = editorForm();
        String last = preferences.getString("disk-command-" + id, "");
        PanelDialog dialog = editor("Команда через Диск · " + name, form, "Отправить");
        if (!last.isEmpty()) {
            settingsButton(form, "Проверить последний ответ").setOnClickListener(view -> {
                dialog.dismiss();
                readMaintenance(id, name, last);
            });
        }
        if (targets != null && targets.length() > 0) {
            settingsButton(form, "Добавить команду").setOnClickListener(view -> {
                dialog.dismiss();
                showAddDiskCommand(id, name, targets);
            });
        }
        EditText input = editorField(form, "Команда", 120);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setSaveEnabled(false);
        form.addView(label("Доступные команды", 14));
        java.util.Set<String> allowed = new java.util.HashSet<>();
        for (int i = 0; available != null && i < available.length(); i++) {
            String value = available.optString(i);
            if (value.isEmpty() || !allowed.add(value)) continue;
            settingsButton(form, value).setOnClickListener(view -> input.setText(value));
        }
        dialog.primary.setOnClickListener(view -> {
            String value = input.getText().toString().trim();
            if (!allowed.contains(value)) {
                input.setError("Выберите команду, разрешённую на этом риге.");
                return;
            }
            dialog.dismiss();
            confirmation("Выполнить команду?", name + "\n" + value, "Выполнить",
                    () -> sendMaintenance(id, name, "disk:" + value));
        });
    }

    private void showAddDiskCommand(String id, String name, JSONArray targets) {
        LinearLayout form = editorForm();
        EditText title = editorField(form, "Название команды", 120);
        android.widget.Spinner actions = new android.widget.Spinner(this);
        java.util.ArrayList<String> values = new java.util.ArrayList<>();
        java.util.ArrayList<String> labels = new java.util.ArrayList<>();
        for (int i = 0; i < targets.length(); i++) {
            String action = targets.optString(i);
            if (action.isEmpty()) continue;
            values.add(action);
            labels.add("poweroff".equals(action) ? "Выключить риг" : action);
        }
        if (values.isEmpty()) return;
        var adapter = new android.widget.ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        actions.setAdapter(adapter);
        form.addView(actions);
        PanelDialog dialog = editor("Добавить команду · " + name, form, "Добавить");
        dialog.primary.setOnClickListener(view -> {
            String label = title.getText().toString().trim();
            if (!label.matches("[\\p{L}\\p{N}_][\\p{L}\\p{N}_ ./=\\-]{0,119}")) {
                title.setError("Введите название буквами и цифрами.");
                return;
            }
            JSONObject payload = new JSONObject();
            try {
                payload.put("name", label).put("target", values.get(actions.getSelectedItemPosition()));
            } catch (JSONException error) {
                showError(error);
                return;
            }
            dialog.dismiss();
            sendMaintenance(id, name, "add-command", payload);
        });
    }

    private void showAgentUpdate(String id, String name) {
        LinearLayout form = editorForm();
        EditText version = editorField(form, "Версия агента, например v0.6", 14);
        version.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        version.setText("v" + BuildConfig.VERSION_NAME);
        version.setSelectAllOnFocus(true);
        form.addView(label("Риг скачает агент из ветки выбранной версии на GitHub.", 14));
        PanelDialog dialog = editor("Обновить агент · " + name, form, "Обновить");
        dialog.primary.setOnClickListener(view -> {
            String value = version.getText().toString().trim();
            if (!value.matches("v[0-9]{1,6}\\.[0-9]{1,6}")) {
                version.setError("Введите версию в формате v0.6.");
                return;
            }
            dialog.dismiss();
            sendMaintenance(id, name, "agent-update-github:" + value);
        });
    }

    private Button menuRow(LinearLayout form, String title, boolean divider) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setText(title);
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setGravity(android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
        button.setMinimumWidth(0);
        button.setPadding(0, dp(8), dp(8), dp(8));
        button.setMinimumHeight(dp(48));
        row.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
        TextView arrow = label("›", 18);
        arrow.setTextColor(mutedColor());
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        arrow.setOnClickListener(view -> {
            if (button.isEnabled()) button.performClick();
        });
        arrow.setFocusable(false);
        row.addView(arrow);
        form.addView(row, new LinearLayout.LayoutParams(-1, -2));
        if (divider) addDivider(form);
        return button;
    }

    private void showMaintenance(String id, String name, boolean online, boolean supported,
                                 boolean sshServiceSupported, boolean agentUpdateSupported,
                                 boolean runfileAutoChecksum, boolean amdDriverCheckSupported) {
        if (busy || disk == null) return;
        String key = "maintenance-" + id;
        String last = preferences.getString(key, "");
        LinearLayout form = editorForm();
        boolean driverSupported = runfileAutoChecksum || amdDriverCheckSupported;
        if (!online) {
            form.addView(label("Дождитесь, пока риг появится в сети.", 14));
        } else if (!supported || !driverSupported || !agentUpdateSupported || !sshServiceSupported) {
            form.addView(label(agentUpdateSupported
                    ? "Обновите агент рига, чтобы появились дополнительные действия."
                    : "Обновите агент рига вручную, затем обновите статус рига.", 14));
        }

        PanelDialog dialog = new PanelDialog("Обслуживание", form, null, null);
        if (!last.isEmpty()) {
            menuRow(form, "Проверить ответ последней команды", driverSupported || agentUpdateSupported || supported)
                    .setOnClickListener(view -> {
                        dialog.dismiss();
                        readMaintenance(id, name, last);
                    });
        }
        if (driverSupported) {
            Button driver = menuRow(form, "Обновить драйвер по ссылке", agentUpdateSupported || supported);
            driver.setEnabled(online);
            driver.setOnClickListener(view -> {
                dialog.dismiss();
                showDriverUpdate(id, name, runfileAutoChecksum, amdDriverCheckSupported);
            });
        }
        if (agentUpdateSupported) {
            Button update = menuRow(form, "Обновить агент", supported);
            update.setEnabled(online);
            update.setOnClickListener(view -> {
                dialog.dismiss();
                showAgentUpdate(id, name);
            });
        }
        for (int i = 0; supported && i < MAINTENANCE_PROFILES.length; i++) {
            String profile = MAINTENANCE_PROFILES[i];
            if (profile.startsWith("ssh-") && !sshServiceSupported) continue;
            String title = MAINTENANCE_LABELS[i];
            boolean hasNext = i + 1 < MAINTENANCE_PROFILES.length
                    && (sshServiceSupported || !MAINTENANCE_PROFILES[i + 1].startsWith("ssh-"));
            Button button = menuRow(form, title, hasNext);
            button.setEnabled(online);
            button.setOnClickListener(view -> {
                dialog.dismiss();
                String details = "Риг " + name + " · " + id.substring(0, 8);
                LinearLayout confirmationForm = editorForm();
                confirmationForm.addView(label(details, 14));
                PanelDialog confirmation = editor(title, confirmationForm, "Отправить");
                confirmation.primary.setOnClickListener(buttonView -> {
                    confirmation.dismiss();
                    sendMaintenance(id, name, profile);
                });
            });
        }
        dialog.show();
    }

    private void showDriverUpdate(String id, String name, boolean canInstallNvidia, boolean canCheckAmd) {
        LinearLayout form = editorForm();
        form.addView(label("NVIDIA · официальный .run для Linux x86-64 или nvidia-driver-update", 14));
        form.addView(label("AMD · каталог Radeon, страница пакета Debian 13 или amd-driver-update. Версии для установки проверяются через APT на риге.", 14));
        EditText url = editorField(form, "Ссылка или команда", 512);
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        form.addView(label("Перед запуском остановите майнер. После установки перезагрузите риг вручную.", 14));
        PanelDialog dialog = editor("Обновить драйвер · " + name, form, "Продолжить");
        dialog.primary.setOnClickListener(view -> {
            String value = url.getText().toString().trim();
            String amdLink = value.replaceFirst("^amd-driver-update\\s+", "").trim();
            if (AMD_UPDATE_COMMAND.equals(value)
                    || amdLink.matches("https://repo\\.radeon\\.com/amdgpu/?")
                    || amdLink.matches("https://packages\\.debian\\.org/trixie/"
                            + "(?:firmware-amd-graphics|mesa-vulkan-drivers|mesa-opencl-icd)/?")) {
                if (!canCheckAmd) {
                    url.setError("Для проверки пакетов AMD обновите агент.");
                    return;
                }
                dialog.dismiss();
                sendMaintenance(id, name, "amd-driver-check");
                return;
            }
            if (NVIDIA_UPDATE_COMMAND.equals(value)) {
                findLatestNvidia(dialog, url, id, name, canInstallNvidia);
                return;
            }
            String link = value.replaceFirst("^nvidia-driver-update\\s+", "").trim();
            if (!link.matches("https://(?:download|[a-z]{2}\\.download)\\.nvidia\\.com/"
                    + "XFree86/Linux-x86_64/([0-9]{3}\\.[0-9]{2}\\.[0-9]{2})/"
                    + "NVIDIA-Linux-x86_64-\\1\\.run")) {
                url.setError("Укажите ссылку на NVIDIA .run, каталог AMD или страницу поддерживаемого пакета Debian 13.");
                return;
            }
            if (!canInstallNvidia) {
                url.setError("Для установки NVIDIA по ссылке обновите агент.");
                return;
            }
            dialog.dismiss();
            sendNvidiaInstaller(id, name, link);
        });
    }

    private void findLatestNvidia(PanelDialog editor, EditText input, String id, String name,
                                  boolean canInstall) {
        Button search = editor.primary;
        CharSequence action = search.getText();
        search.setEnabled(false);
        search.setText("Поиск драйвера…");
        network.execute(() -> {
            String installer;
            try {
                installer = latestNvidiaInstaller();
            } catch (IOException error) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed() || !editor.isShowing()) return;
                    search.setText(action);
                    search.setEnabled(true);
                    input.setError("Не удалось найти версию драйвера на сайте NVIDIA. Попробуйте ещё раз.");
                });
                return;
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !editor.isShowing()) return;
                editor.dismiss();
                String version = installer.substring(NVIDIA_LINUX_DOWNLOADS.length(), installer.lastIndexOf('/'));
                String details = name + "\nNVIDIA " + version + " · Linux x86-64"
                        + "\n\nПроверьте совместимость с видеокартами рига и остановите майнер перед установкой.";
                if (!canInstall) {
                    details += "\n\nДля установки нужен риг на связи с обновлённым агентом.";
                }
                PanelDialog found = confirmation("Найден драйвер NVIDIA", details, "Установить",
                        () -> sendNvidiaInstaller(id, name, installer));
                found.primary.setEnabled(canInstall);
            });
        });
    }

    private static String latestNvidiaInstaller() throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) URI.create(NVIDIA_LINUX_DOWNLOADS + "latest.txt")
                .toURL().openConnection();
        byte[] body;
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(10000);
            if (connection.getResponseCode() != 200) {
                throw new IOException();
            }
            try (var input = connection.getInputStream()) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[256];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (output.size() + count > 512) throw new IOException();
                    output.write(buffer, 0, count);
                }
                body = output.toByteArray();
            }
        } catch (IOException error) {
            throw new IOException("Не удалось получить последнюю версию с сайта NVIDIA.", error);
        } finally {
            connection.disconnect();
        }
        var release = java.util.regex.Pattern.compile(
                "([0-9]{3}\\.[0-9]{2}\\.[0-9]{2})\\s+\\1/NVIDIA-Linux-x86_64-\\1\\.run")
                .matcher(new String(body, StandardCharsets.US_ASCII).trim());
        if (!release.matches()) {
            throw new IOException("Не удалось прочитать версию драйвера в ответе NVIDIA.");
        }
        String version = release.group(1);
        return NVIDIA_LINUX_DOWNLOADS + version + "/NVIDIA-Linux-x86_64-" + version + ".run";
    }

    private void sendNvidiaInstaller(String id, String name, String link) {
        try {
            sendMaintenance(id, name, "nvidia-runfile", new JSONObject().put("url", link));
        } catch (JSONException error) {
            showError(error);
        }
    }

    private void sendMaintenance(String id, String name, String profile) {
        sendMaintenance(id, name, profile, new JSONObject());
    }

    private void sendMaintenance(String id, String name, String profile, JSONObject payload) {
        if (busy || disk == null) return;
        setBusy(true);
        Disk client = disk;
        String commandId = UUID.randomUUID().toString().replace("-", "");
        network.execute(() -> {
            try {
                client.send(id, "maintenance", commandId, payload.put("profile", profile));
                String key = (profile.startsWith("disk:") || "add-command".equals(profile)) ? "disk-command-" : "maintenance-";
                SharedPreferences.Editor saved = preferences.edit().putString(key + id, commandId);
                if ("miner-log".equals(profile)) saved.putString("miner-log-result-" + id, commandId);
                saved.apply();
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    setBusy(false);
                    showMaintenanceResult(id, name, commandId,
                            "Команда отправлена. Риг заберёт её при следующем обмене.", false);
                });
            } catch (Exception error) {
                showError(error);
            }
        });
    }

    private void readMaintenance(String id, String name, String commandId) {
        if (busy || disk == null || !commandId.matches("[0-9a-f]{32}")) return;
        setBusy(true);
        Disk client = disk;
        network.execute(() -> {
            try {
                String content;
                boolean amdVersionsReady = false;
                try {
                    JSONObject result = client.read(Disk.RIGS + "/" + id
                            + "/maintenance-results/" + commandId + ".json");
                    if (!commandId.equals(result.getString("id"))) {
                        throw new JSONException("Ответ для другой команды");
                    }
                    amdVersionsReady = "amd-driver-check".equals(result.optString("profile"))
                            && "done".equals(result.optString("status"));
                    String status = switch (result.optString("status")) {
                        case "accepted" -> "Команда принята";
                        case "queued" -> "Риг получил команду";
                        case "running" -> "Команда выполняется";
                        case "reboot-required" -> "Установка завершена · требуется перезагрузка";
                        case "done" -> "Команда завершилась";
                        case "failed" -> "Ошибка выполнения";
                        default -> "Результат неизвестен";
                    };
                    if (result.has("exit_code") && !result.isNull("exit_code")) {
                        status += " · код выхода " + result.getInt("exit_code");
                    }
                    content = status + "\n\n" + result.optString("output", "");
                } catch (Disk.HttpError error) {
                    if (error.status != 404) throw error;
                    content = "Ответа пока нет. Риг мог ещё не получить команду. "
                            + "Ответ хранится сутки после завершения.";
                }
                String answer = content;
                boolean offerInstall = amdVersionsReady;
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    setBusy(false);
                    showMaintenanceResult(id, name, commandId, answer, offerInstall);
                });
            } catch (Exception error) {
                showError(error);
            }
        });
    }

    private void showMaintenanceResult(String id, String name, String commandId, String content,
                                       boolean offerAmdInstall) {
        LinearLayout form = editorForm();
        TextView output = label(content, 14);
        output.setTypeface(android.graphics.Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
        form.addView(output);
        PanelDialog dialog = new PanelDialog("Ответ · " + name + " · " + commandId.substring(0, 8),
                form, offerAmdInstall ? "Установить пакеты AMD" : "Проверить ответ", "Копировать");
        dialog.show();
        dialog.primary.setOnClickListener(view -> {
            dialog.dismiss();
            if (offerAmdInstall) sendMaintenance(id, name, "amd");
            else readMaintenance(id, name, commandId);
        });
        dialog.secondary.setOnClickListener(view -> copyText("Ответ рига", content));
    }

    private void showMinerLog(JSONObject rig, String id, String name) {
        if (busy || disk == null) return;
        LinearLayout form = editorForm();
        String last = preferences.getString("miner-log-result-" + id, "");
        EditText path = editorField(form, "/var/log/miner/pminer/pminer.log", 240);
        path.setText(preferences.getString("miner-log-path-" + id, ""));
        EditText filters = editorField(form, "Фильтр · тест:|выбрано|диагностика", 128);
        EditText lines = editorField(form, "Последние строки (1–50)", 2);
        lines.setInputType(InputType.TYPE_CLASS_NUMBER);
        lines.setText("4");
        PanelDialog dialog = editor("Логи майнера · " + name, form, "Запросить лог");
        if (!last.isEmpty()) {
            settingsButton(form, "Последний ответ").setOnClickListener(view -> {
                dialog.dismiss();
                readMaintenance(id, name, last);
            });
        }
        dialog.primary.setEnabled(online(rig));
        dialog.primary.setOnClickListener(view -> {
            String filename = path.getText().toString().trim();
            if (!filename.startsWith("/var/log/miner/")) {
                path.setError("Укажите путь внутри /var/log/miner.");
                return;
            }
            int count;
            try {
                count = Integer.parseInt(lines.getText().toString());
            } catch (NumberFormatException error) {
                count = 0;
            }
            if (count < 1 || count > 50) {
                lines.setError("Укажите число от 1 до 50.");
                return;
            }
            try {
                JSONObject payload = new JSONObject().put("path", filename)
                        .put("filter", filters.getText().toString().trim()).put("lines", count);
                preferences.edit().putString("miner-log-path-" + id, filename).apply();
                dialog.dismiss();
                sendMaintenance(id, name, "miner-log", payload);
            } catch (JSONException error) {
                showError(error);
            }
        });
    }

    private void showJournal(String id, String name) {
        if (busy || disk == null) return;
        setBusy(true);
        Disk client = disk;
        network.execute(() -> {
            try {
                JSONObject snapshot = client.read(Disk.RIGS + "/" + id + "/status.json");
                String entries = snapshot.optString("journal", "");
                long seen = snapshot.optLong("seen");
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    setBusy(false);
                    String content = !snapshot.has("journal")
                            ? "Обновите агент на риге, чтобы получить журнал."
                            : snapshot.isNull("journal") ? "Риг не смог прочитать журнал службы."
                            : entries.trim().isEmpty() ? "В журнале пока нет записей." : entries;
                    if (seen > 0) {
                        String updated = java.text.DateFormat.getDateTimeInstance()
                                .format(new java.util.Date(seen * 1000));
                        content = "Получено с рига " + updated + "\n\n" + content;
                    }
                    TextView log = selectableMessage(content);
                    log.setTypeface(android.graphics.Typeface.MONOSPACE);
                    PanelDialog dialog = new PanelDialog("Журнал · " + name + " · " + id.substring(0, 8),
                            log, "Копировать", null);
                    dialog.primary.setOnClickListener(view -> copyText("Журнал рига", log.getText()));
                    dialog.show();
                });
            } catch (Exception error) {
                showError(error);
            }
        });
    }

    private void addAction(LinearLayout row, String name, String id, String action,
                           String title, boolean online) {
        Button button = compactButton(title, "start".equals(action));
        if ("poweroff".equals(action)) button.setTextColor(darkTheme ? 0xFFFFB8A5 : 0xFF912D24);
        button.setEnabled(online);
        button.setMinimumHeight(dp(44));
        button.setPadding(dp(10), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -1, 1);
        if (row.getChildCount() > 0) size.setMarginStart(dp(8));
        size.bottomMargin = dp(6);
        row.addView(button, size);
        button.setOnClickListener(view -> {
            if (busy) return;
            confirmation(title, "Риг " + name + " · " + id.substring(0, 8), "Отправить", () -> {
                if ("poweroff".equals(action)) sendMaintenance(id, name, "poweroff");
                else send(id, action, null);
            });
        });
    }

    private void send(String id, String action, JSONObject payload) {
        if (busy || disk == null) return;
        setBusy(true);
        String commandId = UUID.randomUUID().toString().replace("-", "");
        Disk client = disk;
        network.execute(() -> {
            try {
                client.send(id, action, commandId, payload);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    pending.put(id, commandId);
                    setBusy(false);
                    load();
                });
            } catch (Exception error) {
                showError(error);
            }
        });
    }

    private void showError(Exception error) {
        runOnUiThread(() -> {
            if (isDestroyed()) return;
            setBusy(false);
            String detail = error instanceof Disk.HttpError http ? " (HTTP " + http.status + ")" : "";
            message.setVisibility(android.view.View.VISIBLE);
            message.setText("Ошибка обмена с Яндекс Диском" + detail);
        });
    }

    @Override
    protected void onDestroy() {
        if (loginDialog != null) loginDialog.dismiss();
        network.shutdownNow();
        super.onDestroy();
    }
}
