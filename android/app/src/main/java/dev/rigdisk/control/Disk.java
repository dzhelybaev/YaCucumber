package dev.rigdisk.control;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

final class Disk {
    static final String RIGS = "app:/rigdisk-v1/rigs";
    private static final String API = "https://cloud-api.yandex.net/v1/disk/resources";
    private final String token;
    private final Map<String, JSONObject> systemSnapshots = new HashMap<>();

    Disk(String token) {
        this.token = token;
    }

    static final class HttpError extends IOException {
        final int status;

        HttpError(int status) {
            super("HTTP " + status);
            this.status = status;
        }
    }

    private String request(URI uri, String method, boolean authorize, byte[] payload)
            throws IOException {
        for (int redirects = 0; ; redirects++) {
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
                throw new IOException("Требуется HTTPS");
            }
            HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(15000);
                connection.setRequestMethod(method);
                if (authorize) {
                    connection.setRequestProperty("Authorization", "OAuth " + token);
                }
                if (payload != null) {
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    connection.setFixedLengthStreamingMode(payload.length);
                    try (var output = connection.getOutputStream()) {
                        output.write(payload);
                    }
                }
                int status = connection.getResponseCode();
                if ("GET".equals(method) && (status == 301 || status == 302 || status == 303
                        || status == 307 || status == 308)) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.isEmpty() || redirects == 5) {
                        throw new HttpError(status);
                    }
                    URI next;
                    try {
                        next = uri.resolve(location);
                    } catch (IllegalArgumentException error) {
                        throw new HttpError(status);
                    }
                    if (authorize && (!uri.getHost().equalsIgnoreCase(next.getHost())
                            || (uri.getPort() == -1 ? 443 : uri.getPort())
                            != (next.getPort() == -1 ? 443 : next.getPort()))) {
                        throw new HttpError(status);
                    }
                    uri = next;
                    continue;
                }
                if (status < 200 || status >= 300) {
                    throw new HttpError(status);
                }
                try (var input = connection.getInputStream()) {
                    var output = new java.io.ByteArrayOutputStream();
                    byte[] buffer = new byte[4096];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (output.size() + count > 1_048_576) {
                            throw new IOException("Слишком большой ответ Диска");
                        }
                        output.write(buffer, 0, count);
                    }
                    return new String(output.toByteArray(), StandardCharsets.UTF_8);
                }
            } finally {
                connection.disconnect();
            }
        }
    }

    private JSONObject api(String suffix, String path, String query) throws Exception {
        String encoded = URLEncoder.encode(path, StandardCharsets.UTF_8.name());
        return new JSONObject(request(URI.create(API + suffix + "?path=" + encoded + query),
                "GET", true, null));
    }

    void checkAccess() throws Exception {
        api("", "app:/", "&fields=type");
        String path = "app:/yacucumber-check-" + java.util.UUID.randomUUID() + ".json";
        URI uri = URI.create(api("/upload", path, "&overwrite=false").getString("href"));
        request(uri, "PUT", false, "{}".getBytes(StandardCharsets.UTF_8));
        String encoded = URLEncoder.encode(path, StandardCharsets.UTF_8.name());
        request(URI.create(API + "?permanently=true&path=" + encoded), "DELETE", true, null);
    }

    JSONObject read(String path) throws Exception {
        URI uri = URI.create(api("/download", path, "").getString("href"));
        return new JSONObject(request(uri, "GET", false, null));
    }

    void send(String id, String action, String commandId, JSONObject payload) throws Exception {
        String path = RIGS + "/" + id + "/commands/" + commandId + ".json";
        URI uri = URI.create(api("/upload", path, "&overwrite=false").getString("href"));
        JSONObject command = new JSONObject().put("rig", id).put("action", action)
                .put("expires", System.currentTimeMillis() / 1000 + 180);
        if (payload != null) command.put("flight-sheet".equals(action) ? "sheet" : "payload", payload);
        request(uri, "PUT", false, command.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void mergeSystemInventory(String id, JSONObject status) throws org.json.JSONException {
        String bootId = status.optString("system_boot_id");
        JSONObject telemetry = status.optJSONObject("system");
        if (bootId.isEmpty() || telemetry == null) return;
        JSONObject snapshot = systemSnapshots.get(id);
        if (snapshot == null || !bootId.equals(snapshot.optString("boot_id"))) {
            try {
                snapshot = read(RIGS + "/" + id + "/system.json");
            } catch (Exception unavailable) {
                return;
            }
            if (!bootId.equals(snapshot.optString("boot_id"))
                    || snapshot.optJSONObject("inventory") == null) return;
            systemSnapshots.put(id, snapshot);
        }
        JSONObject inventory = snapshot.getJSONObject("inventory");
        JSONObject storage = telemetry.optJSONObject("storage");
        JSONObject drive = inventory.optJSONObject("storage");
        if (storage != null && drive != null) {
            for (var fields = drive.keys(); fields.hasNext();) {
                String field = fields.next();
                storage.put(field, drive.get(field));
            }
        }
        for (var fields = inventory.keys(); fields.hasNext();) {
            String field = fields.next();
            if (!telemetry.has(field)) telemetry.put(field, inventory.get(field));
        }
    }

    List<JSONObject> rigs() throws Exception {
        List<JSONObject> rigs = new ArrayList<>();
        int offset = 0;
        while (true) {
            JSONArray items;
            try {
                items = api("", RIGS, "&limit=100&offset=" + offset + "&fields=_embedded.items.name,_embedded.items.type")
                        .getJSONObject("_embedded").getJSONArray("items");
            } catch (HttpError error) {
                if (error.status == 404 && offset == 0) {
                    return rigs;
                }
                throw error;
            }
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                String id = item.getString("name");
                if ("dir".equals(item.getString("type")) && id.matches("[0-9a-f]{32}")) {
                    try {
                        JSONObject status = read(RIGS + "/" + id + "/status.json");
                        status.put("id", id);
                        mergeSystemInventory(id, status);
                        try {
                            status.put("result", read(RIGS + "/" + id + "/result.json"));
                        } catch (HttpError error) {
                            if (error.status != 404) throw error;
                        }
                        rigs.add(status);
                    } catch (HttpError error) {
                        if (error.status != 404) throw error;
                    }
                }
            }
            if (items.length() < 100) return rigs;
            offset += items.length();
        }
    }
}
