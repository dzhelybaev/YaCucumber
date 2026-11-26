package dev.rigdisk.control;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding * 2, padding, padding);
        TextView title = label("Риги", 28);
        layout.addView(title);
        EditText token = new EditText(this);
        token.setHint("OAuth-токен Яндекс Диска");
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setSingleLine(true);
        token.setSaveEnabled(false);
        layout.addView(token);
        refresh = new Button(this);
        refresh.setText("Подключить / обновить");
        refresh.setOnClickListener(view -> {
            String value = token.getText().toString().trim();
            if (!value.isEmpty()) {
                disk = new Disk(value);
                token.setText("");
                pending.clear();
                cards.removeAllViews();
            }
            load();
        });
        layout.addView(refresh);
        message = label("Введите токен приложения Яндекс Диска.", 15);
        layout.addView(message);
        ScrollView scroll = new ScrollView(this);
        cards = new LinearLayout(this);
        cards.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(cards);
        layout.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(layout);
    }

    private TextView label(String text, int size) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        return view;
    }

    private void setBusy(boolean value) {
        busy = value;
        refresh.setEnabled(!value);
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
        network.shutdownNow();
        super.onDestroy();
    }
}
