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

import org.json.JSONArray;
import org.json.JSONException;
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
    private List<JSONObject> rigs = java.util.Collections.emptyList();
    private String selectedRig;
    private int section;
    private boolean darkTheme;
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
        darkTheme = "dark".equals(theme) || ("system".equals(theme) && night == Configuration.UI_MODE_NIGHT_YES);
        setTheme(darkTheme ? android.R.style.Theme_Material_NoActionBar
                : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(state);
        if (state != null) {
            selectedRig = state.getString("selected-rig");
            section = state.getInt("rig-section");
        }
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
            AlertDialog tokenDialog = new AlertDialog.Builder(this).setTitle("Токен Яндекс Диска")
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
                    }).create();
            tokenDialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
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
        state.putString("selected-rig", selectedRig);
        state.putInt("rig-section", section);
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
                    this.rigs = rigs;
                    message.setText(rigs.isEmpty() ? "Риги пока не появились." : "");
                    renderRigs();
                });
            } catch (Exception error) {
                showError(error);
            }
        });
    }

    private void renderRigs() {
        cards.removeAllViews();
        for (JSONObject rig : rigs) {
            if (rig.optString("id").equals(selectedRig)) {
                showRig(rig);
                return;
            }
        }
        selectedRig = null;
        for (JSONObject rig : rigs) {
            String id = rig.optString("id");
            Button button = settingsButton(cards, rig.optString("name", id)
                    + (online(rig) ? "  ·  На связи" : "  ·  Нет связи"));
            button.setAllCaps(false);
            button.setOnClickListener(view -> {
                selectedRig = id;
                section = 0;
                renderRigs();
            });
        }
    }

    private boolean online(JSONObject rig) {
        long age = System.currentTimeMillis() / 1000 - rig.optLong("seen");
        return age >= -30 && age <= 90;
    }

    private void showRig(JSONObject rig) {
        String id = rig.optString("id");
        String name = rig.optString("name", id);
        Button back = settingsButton(cards, "← Все риги");
        back.setOnClickListener(view -> {
            selectedRig = null;
            renderRigs();
        });
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        int inset = Math.round(16 * getResources().getDisplayMetrics().density);
        header.setPadding(inset, inset, inset, inset);
        android.graphics.drawable.GradientDrawable surface = new android.graphics.drawable.GradientDrawable();
        surface.setColor(darkTheme ? 0xFF173C2E : 0xFFDEEFE4);
        surface.setCornerRadius(inset);
        header.setBackground(surface);
        TextView heading = label(name, 27);
        heading.setTextColor(darkTheme ? 0xFFF2FFF4 : 0xFF102D22);
        header.addView(heading);
        TextView connection = label((online(rig) ? "На связи" : "Нет свежих данных")
                + " · " + id.substring(0, 8), 14);
        connection.setTextColor(darkTheme ? 0xFFABD9BC : 0xFF285845);
        header.addView(connection);
        cards.addView(header);

        LinearLayout tabs = new LinearLayout(this);
        String[] sections = {"Обзор", "Полётные листы", "Тюнинг"};
        for (int i = 0; i < sections.length; i++) {
            int index = i;
            Button tab = new Button(this);
            tab.setAllCaps(false);
            tab.setText(sections[i]);
            tab.setEnabled(section != index);
            tabs.addView(tab, new LinearLayout.LayoutParams(0, -2, 1));
            tab.setOnClickListener(view -> {
                section = index;
                renderRigs();
            });
        }
        cards.addView(tabs);
        showResult(rig, id);
        switch (section) {
            case 1 -> showFlightSheets(rig, id);
            case 2 -> showTuning(rig, id);
            default -> showOverview(rig, id, name);
        }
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
                case "gpu-clock" -> "Частота видеокарты";
                case "start" -> "Запуск майнера";
                case "stop" -> "Остановка майнера";
                case "restart" -> "Перезапуск майнера";
                case "reboot" -> "Перезагрузка ОС";
                default -> "Последняя команда";
            };
            cards.addView(label(action + " · " + status, 14));
        }
        if (pending.containsKey(id)) cards.addView(label("Команда отправлена. Нажмите «Обновить» для проверки.", 14));
    }

    private void showOverview(JSONObject rig, String id, String name) {
        cards.addView(label("Состояние майнера · " + rig.optString("miner", "—"), 17));
        cards.addView(label("Время работы · " + rig.optLong("uptime") / 3600 + " ч "
                + rig.optLong("uptime") / 60 % 60 + " мин", 14));
        JSONObject sheet = rig.optJSONObject("flight_sheet");
        if (sheet != null) cards.addView(label("Полётный лист · " + sheet.optString("name")
                + " · " + sheet.optString("algorithm"), 14));
        cards.addView(label("Видеокарты", 19));
        JSONArray gpu = rig.optJSONArray("gpu");
        if (gpu == null || gpu.length() == 0) {
            cards.addView(label("Данные видеокарт недоступны.", 14));
        } else {
            for (int i = 0; i < gpu.length(); i++) {
                String[] fields = gpu.optString(i).split(",\\s*", 3);
                cards.addView(label("GPU " + i + " · " + fields[0], 16));
                if (fields.length == 3) cards.addView(label(
                        "Температура " + fields[1] + " °C · Потребление " + fields[2] + " Вт", 14));
            }
        }
        LinearLayout first = new LinearLayout(this);
        addAction(first, name, id, "start", "Старт", online(rig));
        addAction(first, name, id, "stop", "Стоп", online(rig));
        cards.addView(first);
        LinearLayout second = new LinearLayout(this);
        addAction(second, name, id, "restart", "Перезапуск майнера", online(rig));
        addAction(second, name, id, "reboot", "Перезагрузка ОС", online(rig));
        cards.addView(second);
        settingsButton(cards, "Журнал").setOnClickListener(view -> showJournal(id, name));
    }

    private void showFlightSheets(JSONObject rig, String id) {
        JSONObject current = rig.optJSONObject("flight_sheet");
        cards.addView(label(current == null ? "Риг ещё не получил полётный лист."
                : "Сохранён на риге · " + current.optString("name"), 16));
        Button create = settingsButton(cards, "Создать полётный лист");
        create.setEnabled(online(rig) && rig.optBoolean("flight_sheet_supported"));
        create.setOnClickListener(view -> editFlightSheet(id));
        if (!rig.optBoolean("flight_sheet_supported")) {
            cards.addView(label("Для применения полётного листа обновите агент рига.", 14));
        }
        settingsButton(cards, "Кошельки").setOnClickListener(view -> editWallet(id, null));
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
        new AlertDialog.Builder(this).setTitle("Кошельки")
                .setItems(names, (dialog, index) -> {
                    if (index == names.length - 1) {
                        createWallet(id, target);
                        return;
                    }
                    JSONObject wallet = index < saved.length() ? saved.optJSONObject(index)
                            : common.optJSONObject(index - saved.length());
                    if (target != null) target.setText(wallet.optString("address"));
                    else new AlertDialog.Builder(this).setTitle(names[index])
                            .setMessage(wallet.optString("address") + "\n" + wallet.optString("source"))
                            .setPositiveButton("Закрыть", null).show();
                }).setNegativeButton("Закрыть", null).show();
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
        AlertDialog dialog = editor("Новый кошелёк", form, "Сохранить");
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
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

    private void editFlightSheet(String id) {
        LinearLayout form = editorForm();
        String[] keys = {"name", "miner", "algorithm", "wallet", "worker", "pool"};
        String[] labels = {"Название полётного листа", "Майнер", "Хеш-алгоритм",
                "Публичный адрес / логин пула", "Имя воркера (необязательно)", "Адрес пула"};
        int[] limits = {80, 40, 48, 256, 80, 256};
        EditText[] fields = new EditText[keys.length];
        JSONObject draft;
        try {
            draft = new JSONObject(preferences.getString("sheet-" + id, "{}"));
        } catch (JSONException error) {
            draft = new JSONObject();
        }
        for (int i = 0; i < keys.length; i++) {
            fields[i] = editorField(form, labels[i], limits[i]);
            fields[i].setText(draft.optString(keys[i]));
            if (i == 3) settingsButton(form, "Выбрать кошелёк")
                    .setOnClickListener(view -> editWallet(id, fields[3]));
        }
        form.addView(label("Риг сохранит настройки для совместимой службы майнера.", 14));
        AlertDialog dialog = editor("Полётный лист", form, "Отправить на риг");
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (busy) return;
            JSONObject sheet = new JSONObject();
            try {
                for (int i = 0; i < keys.length; i++) {
                    String value = fields[i].getText().toString().trim();
                    if (value.isEmpty() && i != 4) {
                        fields[i].setError("Заполните поле");
                        return;
                    }
                    sheet.put(keys[i], value);
                }
            } catch (JSONException error) {
                throw new IllegalStateException(error);
            }
            if (!sheet.optString("miner").matches("[A-Za-z0-9_.-]+")) {
                fields[1].setError("Допустимы латиница, цифры, точка, дефис и подчёркивание");
                return;
            }
            if (!sheet.optString("algorithm").matches("[A-Za-z0-9_./-]+")) {
                fields[2].setError("Проверьте имя алгоритма");
                return;
            }
            preferences.edit().putString("sheet-" + id, sheet.toString()).apply();
            dialog.dismiss();
            send(id, "flight-sheet", sheet);
        });
    }

    private void showTuning(JSONObject rig, String id) {
        cards.addView(label("Лимит мощности", 19));
        JSONArray limits = rig.optJSONArray("gpu_power_limits");
        if (limits == null || limits.length() == 0) {
            cards.addView(label("Драйвер не сообщил диапазоны мощности видеокарт.", 14));
        } else {
            for (int i = 0; i < limits.length(); i++) {
                JSONObject gpu = limits.optJSONObject(i);
                if (gpu == null) continue;
                cards.addView(label(gpu.optString("name"), 17));
                cards.addView(label("Лимит: " + gpu.optString("current", "—") + " Вт. Диапазон: "
                        + gpu.optInt("min") + "–" + gpu.optInt("max") + " Вт", 14));
                Button edit = settingsButton(cards, "Изменить лимит мощности");
                edit.setEnabled(online(rig));
                edit.setOnClickListener(view -> editPowerLimit(id, gpu));
            }
        }
        cards.addView(label("Частоты NVIDIA", 19));
        JSONArray clocks = rig.optJSONArray("gpu_clocks");
        if (clocks == null || clocks.length() == 0) {
            cards.addView(label("Драйвер или версия агента не предоставили данные о частотах.", 14));
            return;
        }
        for (int i = 0; i < clocks.length(); i++) {
            JSONObject gpu = clocks.optJSONObject(i);
            if (gpu == null) continue;
            cards.addView(label(gpu.optString("name"), 17));
            cards.addView(label("Ядро " + gpu.optString("core", "—") + " МГц · Память "
                    + gpu.optString("memory", "—") + " МГц", 14));
            Button core = settingsButton(cards, "Частота ядра");
            Button memory = settingsButton(cards, "Частота памяти");
            core.setEnabled(online(rig) && gpu.optInt("core_max") > 0);
            memory.setEnabled(online(rig) && gpu.optInt("memory_max") > 0);
            core.setOnClickListener(view -> editClock(id, gpu, "core", "Ядро"));
            memory.setOnClickListener(view -> editClock(id, gpu, "memory", "Память"));
        }
    }

    private void editClock(String id, JSONObject gpu, String kind, String title) {
        LinearLayout form = editorForm();
        EditText field = editorField(form, "Фиксированная частота, МГц", 6);
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        int maximum = gpu.optInt(kind + "_max");
        form.addView(label("Максимум по данным драйвера: " + maximum + " МГц.", 14));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(gpu.optString("name") + " · " + title).setView(scroll)
                .setNegativeButton("Отмена", null)
                .setNeutralButton("Сбросить", (window, which) -> sendClock(id, gpu, kind, 0))
                .setPositiveButton("Применить", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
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
        AlertDialog dialog = editor(gpu.optString("name"), form, "Применить");
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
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
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        form.setPadding(padding, padding, padding, padding);
        return form;
    }

    private EditText editorField(LinearLayout form, String hint, int limit) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(hint);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(limit)});
        form.addView(input);
        return input;
    }

    private AlertDialog editor(String title, LinearLayout form, String action) {
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        return new AlertDialog.Builder(this).setTitle(title).setView(scroll)
                .setNegativeButton("Отмена", null).setPositiveButton(action, null).show();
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
                    .setPositiveButton("Отправить", (dialog, which) -> send(id, action, null))
                    .show();
        });
    }

    private void send(String id, String action, JSONObject payload) {
        if (busy) return;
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
