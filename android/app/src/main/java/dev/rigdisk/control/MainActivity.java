package dev.rigdisk.control;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Bundle;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final HashMap<String, String> pending = new HashMap<>();
    private LinearLayout cards;
    private TextView message;
    private Button refresh;
    private Disk disk;
    private boolean busy;
    private SharedPreferences preferences;
    private TokenStore tokens;
    private AlertDialog settingsDialog;
    private Dialog loginDialog;

    @Override
    public void onCreate(Bundle state) {
        preferences = getSharedPreferences("settings", MODE_PRIVATE);
        tokens = new TokenStore(preferences);
        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        String theme = preferences.getString("theme", "system");
        boolean dark = "dark".equals(theme) || ("system".equals(theme) && night == Configuration.UI_MODE_NIGHT_YES);
        setTheme(dark ? android.R.style.Theme_Material_NoActionBar
                : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding * 2, padding, padding);
        TextView title = label("Риги", 28);
        layout.addView(title);
        Button settings = new Button(this);
        settings.setText("Настройки");
        settings.setOnClickListener(view -> {
            if (!busy) showSettings();
        });
        layout.addView(settings);
        refresh = new Button(this);
        refresh.setText("Обновить");
        refresh.setOnClickListener(view -> load());
        layout.addView(refresh);
        message = label("Подключите Яндекс Диск в настройках.", 15);
        layout.addView(message);
        ScrollView scroll = new ScrollView(this);
        cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(cards);
        layout.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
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
                if (state != null && state.getBoolean("settings-open")) showSettings();
                if (disk != null) load();
            });
        });
    }

    private void showSettings() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        form.setPadding(padding, padding, padding, padding);
        EditText client = new EditText(this);
        client.setHint("Client ID");
        client.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        client.setSingleLine(true);
        client.setText(preferences.getString("client-id", ""));
        form.addView(client);
        TextView status = label(disk == null ? "Яндекс Диск не подключён." : "Токен сохранён на телефоне.", 15);
        Button login = settingsButton(form, "Войти через Яндекс ID");
        Button check = settingsButton(form, "Проверить доступ к Яндекс Диску");
        Button disconnect = settingsButton(form, "Удалить токен с телефона");
        Button manual = settingsButton(form, "Ввести токен вручную");
        form.addView(status);
        form.addView(label("Тема", 17));
        RadioGroup themes = new RadioGroup(this);
        form.addView(themes);
        String[] values = {"system", "light", "dark"};
        String[] names = {"Как в системе", "Светлая", "Тёмная"};
        int themeId = java.util.Arrays.asList(values).indexOf(preferences.getString("theme", "system")) + 1;
        for (int index = 0; index < values.length; index++) {
            RadioButton option = new RadioButton(this);
            option.setId(index + 1);
            option.setText(names[index]);
            themes.addView(option);
        }
        themes.check(themeId);
        themes.setOnCheckedChangeListener((group, checked) -> {
            if (checked < 1 || checked > values.length || checked == themeId) return;
            if (busy) {
                group.check(themeId);
                return;
            }
            preferences.edit().putString("theme", values[checked - 1]).apply();
            recreate();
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
            EditText input = new EditText(this);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            input.setSingleLine(true);
            input.setSaveEnabled(false);
            new AlertDialog.Builder(this).setTitle("Токен Яндекс Диска")
                    .setView(input)
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Сохранить", (dialog, which) -> {
                        String token = input.getText().toString().trim();
                        input.setText("");
                        if (!token.matches("[A-Za-z0-9._~-]{1,4096}")) {
                            status.setText("Введите действительный OAuth-токен.");
                            return;
                        }
                        connect(status, () -> token);
                    }).show();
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
                    pending.clear();
                    cards.removeAllViews();
                    message.setText("Подключите Яндекс Диск в настройках.");
                    finishSettingsWork(status, "Токен удалён с телефона.");
                });
            });
        });
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        settingsDialog = new AlertDialog.Builder(this).setTitle("Настройки").setView(scroll)
                .setPositiveButton("Закрыть", null).create();
        settingsDialog.show();
    }

    private Button settingsButton(LinearLayout form, String title) {
        Button button = new Button(this);
        button.setText(title);
        form.addView(button);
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
        state.putBoolean("settings-open", settingsDialog != null && settingsDialog.isShowing());
        super.onSaveInstanceState(state);
    }

    private TextView label(String text, int size) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        return view;
    }

    private void setBusy(boolean value) {
        busy = value;
        refresh.setEnabled(!value && disk != null);
    }

    private void load() {
        if (busy || disk == null) return;
        setBusy(true);
        message.setText("Обновление…");
        Disk client = disk;
        network.execute(() -> {
            try {
                List<JSONObject> rigs = client.rigs();
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    setBusy(false);
                    cards.removeAllViews();
                    message.setText(rigs.isEmpty() ? "Риги пока не появились." : "");
                    for (JSONObject rig : rigs) addRig(rig);
                });
            } catch (Exception error) {
                showError(error);
            }
        });
    }

    private void addRig(JSONObject rig) {
        String id = rig.optString("id");
        long age = System.currentTimeMillis() / 1000 - rig.optLong("seen");
        boolean online = age >= -30 && age <= 90;
        String name = rig.optString("name", id);
        cards.addView(label(name + " · " + id.substring(0, 8), 21));
        cards.addView(label((online ? "На связи" : "Нет свежих данных")
                + " · Майнер: " + rig.optString("miner"), 15));
        var gpu = rig.optJSONArray("gpu");
        if (gpu != null && gpu.length() > 0) {
            cards.addView(label("GPU (модель, °C, Вт)", 15));
            for (int i = 0; i < gpu.length(); i++) cards.addView(label(gpu.optString(i), 14));
        }
        JSONObject result = rig.optJSONObject("result");
        if (result != null) {
            String resultId = result.optString("id");
            if (resultId.equals(pending.get(id))) pending.remove(id);
            String status = switch (result.optString("status")) {
                case "accepted" -> "системная команда принята";
                case "failed" -> "ошибка выполнения";
                default -> "результат неизвестен";
            };
            cards.addView(label("Последняя команда " + result.optString("action") + " · " + status, 14));
        }
        if (pending.containsKey(id)) cards.addView(label("Команда записана на Диск. Обновите статус для проверки.", 14));
        LinearLayout first = new LinearLayout(this);
        addAction(first, name, id, "start", "Старт", online);
        addAction(first, name, id, "stop", "Стоп", online);
        cards.addView(first);
        LinearLayout second = new LinearLayout(this);
        addAction(second, name, id, "restart", "Перезапуск майнера", online);
        addAction(second, name, id, "reboot", "Перезагрузка ОС", online);
        cards.addView(second);
        Button journal = new Button(this);
        journal.setText("Журнал");
        journal.setOnClickListener(view -> showJournal(id, name));
        cards.addView(journal);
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
                    ScrollView scroll = new ScrollView(this);
                    TextView log = label(content, 14);
                    log.setTextIsSelectable(true);
                    int padding = Math.round(20 * getResources().getDisplayMetrics().density);
                    log.setPadding(padding, padding, padding, padding);
                    scroll.addView(log);
                    new AlertDialog.Builder(this)
                            .setTitle("Журнал · " + name + " · " + id.substring(0, 8))
                            .setView(scroll)
                            .setPositiveButton("Закрыть", null)
                            .show();
                });
            } catch (Exception error) {
                showError(error);
            }
        });
    }

    private void addAction(LinearLayout row, String name, String id, String action,
                           String title, boolean online) {
        Button button = new Button(this);
        button.setText(title);
        button.setEnabled(online);
        row.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
        button.setOnClickListener(view -> {
            if (busy) return;
            new AlertDialog.Builder(this).setTitle(title)
                    .setMessage("Риг " + name + " · " + id.substring(0, 8))
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Отправить", (dialog, which) -> send(id, action))
                    .show();
        });
    }

    private void send(String id, String action) {
        if (busy) return;
        setBusy(true);
        String commandId = UUID.randomUUID().toString().replace("-", "");
        Disk client = disk;
        network.execute(() -> {
            try {
                client.send(id, action, commandId);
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
            message.setText("Ошибка обмена с Яндекс Диском" + detail);
        });
    }

    @Override
    protected void onDestroy() {
        if (loginDialog != null) loginDialog.dismiss();
        if (settingsDialog != null) settingsDialog.dismiss();
        network.shutdownNow();
        super.onDestroy();
    }
}
