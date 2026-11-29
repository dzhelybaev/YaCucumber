package dev.rigdisk.control;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.jcraft.jsch.ChannelShell;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

public final class SshActivity extends Activity {
    private final ExecutorService connection = Executors.newSingleThreadExecutor();
    private final ExecutorService writes = Executors.newSingleThreadExecutor();
    private EditText host, port, user, hostKey, password, command;
    private TextView status, output;
    private ScrollView transcript, settings;
    private LinearLayout terminal;
    private Button connect, disconnect, send, interrupt, secret;
    private volatile Session session;
    private volatile boolean requested;
    private volatile boolean closed;
    private volatile OutputStream remote;
    private boolean secretInput;
    private boolean darkTheme;

    @Override
    protected void onCreate(Bundle state) {
        darkTheme = getIntent().getBooleanExtra("dark", false);
        setTheme(darkTheme ? R.style.StrictThemeDark : R.style.StrictThemeLight);
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        if (Build.VERSION.SDK_INT >= 35) {
            content.setOnApplyWindowInsetsListener((view, insets) -> {
                var safe = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(padding + safe.left, padding + safe.top,
                        padding + safe.right, padding + safe.bottom);
                return insets;
            });
        }
        setContentView(content);

        TextView title = new TextView(this);
        title.setText("SSH · " + getIntent().getStringExtra("name"));
        title.setTextSize(20);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setTextIsSelectable(true);
        content.addView(title);
        status = new TextView(this);
        status.setTextIsSelectable(true);
        content.addView(status);

        settings = new ScrollView(this);
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        settings.addView(fields);
        content.addView(settings, new LinearLayout.LayoutParams(-1, 0, 1));
        host = input(fields, "IP или имя рига", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        port = input(fields, "Порт", InputType.TYPE_CLASS_NUMBER);
        user = input(fields, "Пользователь Debian", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hostKey = input(fields, "Публичный ключ рига (ecdsa-sha2-nistp256 …)",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        password = input(fields, "Пароль SSH", passwordType());
        connect = button(fields, "Подключить SSH", this::connect);
        String key = "ssh-" + getIntent().getStringExtra("rig") + "-";
        var settingsStore = getSharedPreferences("ssh", MODE_PRIVATE);
        host.setText(settingsStore.getString(key + "host", ""));
        port.setText(settingsStore.getString(key + "port", "22"));
        user.setText(settingsStore.getString(key + "user", ""));
        hostKey.setText(settingsStore.getString(key + "host-key", ""));

        terminal = new LinearLayout(this);
        terminal.setOrientation(LinearLayout.VERTICAL);
        content.addView(terminal, new LinearLayout.LayoutParams(-1, 0, 1));
        transcript = new ScrollView(this);
        terminal.addView(transcript, new LinearLayout.LayoutParams(-1, 0, 1));
        output = new TextView(this);
        output.setTypeface(android.graphics.Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
        output.setFreezesText(false);
        output.setSaveEnabled(false);
        output.setPadding(dp(10), dp(10), dp(10), dp(10));
        output.setBackground(surface(darkTheme ? 0xFF222222 : 0xFFFFFFFF));
        transcript.addView(output, new ScrollView.LayoutParams(-1, -2));
        command = input(terminal, "Команда или ответ", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        command.setImeOptions(EditorInfo.IME_ACTION_SEND);
        command.setOnEditorActionListener((view, action, event) -> {
            if (action == EditorInfo.IME_ACTION_SEND || (event != null
                    && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN)) {
                sendLine();
                return true;
            }
            return false;
        });
        LinearLayout buttons = new LinearLayout(this);
        terminal.addView(buttons);
        send = button(buttons, "Выполнить", this::sendLine);
        interrupt = button(buttons, "Ctrl+C", () -> sendBytes(new byte[]{3}));
        secret = button(buttons, "Пароль", this::toggleSecret);
        for (Button action : new Button[]{send, interrupt, secret}) {
            action.setMinimumWidth(0);
            action.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        }
        disconnect = button(terminal, "Отключить SSH", this::disconnect);
        disconnect.setEnabled(false);
        terminal.setVisibility(android.view.View.GONE);
        setReady(false);
    }

    private static int passwordType() {
        return InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
    }

    private EditText input(LinearLayout parent, String hint, int type) {
        TextView caption = new TextView(this);
        caption.setText(hint);
        caption.setTextSize(12);
        caption.setTextColor(darkTheme ? 0xFF9E9E9E : 0xFF486050);
        parent.addView(caption);
        EditText field = new EditText(this);
        field.setId(android.view.View.generateViewId());
        caption.setLabelFor(field.getId());
        field.setTextSize(14);
        field.setMinHeight(dp(36));
        field.setPadding(dp(10), dp(6), dp(10), dp(6));
        field.setBackground(surface(darkTheme ? 0xFF363636 : 0xFFFFFFFF));
        field.setSingleLine();
        field.setInputType(type);
        field.setSaveEnabled(false);
        field.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(4);
        params.bottomMargin = dp(10);
        parent.addView(field, params);
        return field;
    }

    private Button button(LinearLayout parent, String title, Runnable action) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setMinimumHeight(dp(44));
        button.setPadding(dp(8), dp(6), dp(8), dp(6));
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x263F7050),
                surface(darkTheme ? 0xFF404040 : 0xFFF0F5F0), null));
        button.setOnClickListener(view -> action.run());
        parent.addView(button);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private android.graphics.drawable.GradientDrawable surface(int color) {
        var background = new android.graphics.drawable.GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(4));
        background.setStroke(dp(1), darkTheme ? 0xFF4A4A4A : 0xFFC6D6CA);
        return background;
    }

    private void connect() {
        if (requested || !connect.isEnabled()) return;
        String address = host.getText().toString().trim();
        String username = user.getText().toString().trim();
        String[] key = hostKey.getText().toString().trim().split("\\s+", 3);
        int number;
        try {
            number = Integer.parseInt(port.getText().toString());
        } catch (NumberFormatException error) {
            number = 0;
        }
        if (!address.matches("[A-Za-z0-9_.:\\-]+") || !username.matches("[A-Za-z0-9_.-]+")
                || number < 1 || number > 65535 || key.length < 2
                || !key[0].equals("ecdsa-sha2-nistp256") || !key[1].matches("[A-Za-z0-9+/]+=*")
                || password.length() == 0) {
            status.setText("Проверьте адрес, порт, пользователя, ключ рига и пароль.");
            return;
        }
        int targetPort = number;
        String knownHost = (number == 22 ? address : "[" + address + "]:" + number)
                + " " + key[0] + " " + key[1] + "\n";
        String prefix = "ssh-" + getIntent().getStringExtra("rig") + "-";
        getSharedPreferences("ssh", MODE_PRIVATE).edit()
                .putString(prefix + "host", address).putString(prefix + "port", String.valueOf(number))
                .putString(prefix + "user", username).putString(prefix + "host-key", key[0] + " " + key[1]).apply();

        byte[] login = password.getText().toString().getBytes(StandardCharsets.UTF_8);
        password.setText("");
        command.setText("");
        output.setText("");
        settings.setVisibility(android.view.View.GONE);
        terminal.setVisibility(android.view.View.VISIBLE);
        requested = true;
        connect.setEnabled(false);
        disconnect.setEnabled(true);
        status.setText("Подключение к " + address + "…");
        connection.execute(() -> runSession(address, username, targetPort, knownHost, login));
    }

    private void runSession(String host, String user, int port, String knownHost, byte[] login) {
        Session current = null;
        ChannelShell shell = null;
        String outcome = "SSH-сеанс закрыт.";
        try {
            JSch client = new JSch();
            client.setKnownHosts(new ByteArrayInputStream(knownHost.getBytes(StandardCharsets.UTF_8)));
            current = client.getSession(user, host, port);
            session = current;
            if (!requested) return;
            current.setConfig("StrictHostKeyChecking", "yes");
            current.setConfig("server_host_key", "ecdsa-sha2-nistp256");
            current.setConfig("PreferredAuthentications", "password");
            current.setPassword(login);
            current.setServerAliveInterval(15000);
            current.setServerAliveCountMax(3);
            current.connect(10000);
            if (!requested) return;

            shell = (ChannelShell) current.openChannel("shell");
            shell.setPtyType("dumb");
            remote = shell.getOutputStream();
            try (InputStreamReader reader = new InputStreamReader(shell.getInputStream(), StandardCharsets.UTF_8)) {
                shell.connect(10000);
                runOnUiThread(() -> {
                    if (!closed && requested) {
                        status.setText("SSH подключён");
                        setReady(true);
                        command.requestFocus();
                    }
                });
                char[] buffer = new char[4096];
                // Bound pending output when the UI cannot keep up with the rig.
                Semaphore pending = new Semaphore(4);
                int length;
                while (requested && (length = reader.read(buffer)) != -1) {
                    String chunk = new String(buffer, 0, length).replace("\r", "");
                    pending.acquire();
                    runOnUiThread(() -> {
                        try {
                            if (!closed) appendOutput(chunk);
                        } finally {
                            pending.release();
                        }
                    });
                }
            }
        } catch (Exception error) {
            if (requested) {
                String detail = error.getMessage() == null ? "" : error.getMessage();
                outcome = detail.contains("HostKey") || detail.contains("hostkey")
                        ? "Ключ рига не совпал. Сверьте его на Debian."
                        : "Ошибка SSH. Проверьте маршрут, ключ рига и данные входа.";
            }
        } finally {
            java.util.Arrays.fill(login, (byte) 0);
            remote = null;
            if (shell != null) shell.disconnect();
            if (current != null) current.disconnect();
            session = null;
            requested = false;
            String finalOutcome = outcome;
            runOnUiThread(() -> {
                if (closed) return;
                setReady(false);
                connect.setEnabled(true);
                disconnect.setEnabled(false);
                status.setText(finalOutcome);
                settings.setVisibility(android.view.View.VISIBLE);
            });
        }
    }

    private void appendOutput(String text) {
        boolean follow = !transcript.canScrollVertically(1) && !output.hasSelection();
        String previous = output.getText().toString();
        int selectionStart = output.getSelectionStart();
        int selectionEnd = output.getSelectionEnd();
        String combined = previous + text;
        int trim = Math.max(0, combined.length() - 64000);
        output.setText(combined.substring(trim), TextView.BufferType.SPANNABLE);
        if (selectionStart >= trim && selectionEnd >= trim && selectionStart != selectionEnd
                && output.getText() instanceof android.text.Spannable selection) {
            android.text.Selection.setSelection(selection, selectionStart - trim, selectionEnd - trim);
        }
        if (follow) transcript.post(() -> transcript.smoothScrollTo(0, output.getBottom()));
    }

    private void setReady(boolean ready) {
        command.setEnabled(ready);
        send.setEnabled(ready);
        interrupt.setEnabled(ready);
        secret.setEnabled(ready);
        if (!ready && secretInput) toggleSecret();
        if (!ready) command.setText("");
    }

    private void toggleSecret() {
        command.setText("");
        secretInput = !secretInput;
        command.setInputType(secretInput ? passwordType()
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        secret.setText(secretInput ? "Команда" : "Пароль");
        send.setText(secretInput ? "Отправить" : "Выполнить");
        command.setHint(secretInput ? "Пароль для запроса sudo" : "Команда или ответ");
        command.setImeOptions(EditorInfo.IME_ACTION_SEND);
    }

    private void sendLine() {
        if (remote == null || !send.isEnabled()) return;
        byte[] line = (command.getText().toString() + "\n").getBytes(StandardCharsets.UTF_8);
        command.setText("");
        sendBytes(line);
        if (secretInput) toggleSecret();
    }

    private void sendBytes(byte[] bytes) {
        OutputStream channel = remote;
        if (closed || !requested || channel == null) return;
        writes.execute(() -> {
            try {
                if (remote == channel && requested) {
                    channel.write(bytes);
                    channel.flush();
                }
            } catch (java.io.IOException error) {
                runOnUiThread(() -> {
                    if (!closed && remote == channel) disconnect();
                });
            } finally {
                java.util.Arrays.fill(bytes, (byte) 0);
            }
        });
    }

    private void disconnect() {
        requested = false;
        setReady(false);
        disconnect.setEnabled(false);
        Session current = session;
        if (current != null) new Thread(current::disconnect, "ssh-disconnect").start();
    }

    @Override
    protected void onDestroy() {
        closed = true;
        disconnect();
        writes.shutdownNow();
        connection.shutdownNow();
        super.onDestroy();
    }
}
