package dev.surgebridge.probe;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Separate UID per flavor; performs real Android DNS and TCP/HTTP, no bound network. */
public final class ProbeActivity extends Activity {
    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView text = new TextView(this);
        text.setText("Controlled networking probe");
        setContentView(text);
        String requestId = getIntent().getStringExtra("requestId");
        String url = getIntent().getStringExtra("url");
        if (requestId == null || !requestId.matches("[a-zA-Z0-9_-]{1,100}") || url == null) { finish(); return; }
        new Thread(() -> runProbe(requestId, url), "http-probe").start();
    }
    private void runProbe(String id, String value) {
        JSONObject result = new JSONObject();
        HttpURLConnection connection = null;
        try {
            result.put("requestId", id);
            result.put("packageName", getPackageName());
            result.put("success", false);
            result.put("dnsResolved", false);
            URL url = new URL(value);
            boolean publicCheck = url.toString().equals("https://www.gstatic.com/generate_204");
            // Only synthetic origins and a fixed credential-free HTTPS connectivity check are allowed.
            String host = url.getHost();
            boolean fixtureHost = host.endsWith(".bridge.test") || host.equals("10.0.2.2")
                    || host.equals("192.0.2.1") || host.equals("198.51.100.10");
            if (!publicCheck && (!url.getProtocol().equals("http") || !fixtureHost)) {
                throw new IllegalArgumentException("Not a controlled probe URL");
            }
            JSONArray addresses = new JSONArray();
            for (InetAddress address : InetAddress.getAllByName(url.getHost())) addresses.put(address.getHostAddress());
            result.put("addresses", addresses);
            result.put("dnsResolved", true);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(4000);
            connection.setReadTimeout(4000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            if (!publicCheck) {
                connection.setRequestProperty("X-Probe-Package", getPackageName());
                connection.setRequestProperty("X-Probe-Request", id);
            }
            int status = connection.getResponseCode();
            result.put("status", status);
            byte[] body = new byte[2048];
            int count = 0;
            try (java.io.InputStream input = connection.getInputStream()) {
                while (count < body.length) {
                    int read = input.read(body, count, body.length - count);
                    if (read < 0) break;
                    count += read;
                }
            }
            result.put("body", new String(body, 0, count, StandardCharsets.UTF_8));
            result.put("success", status == (publicCheck ? 204 : 200));
        } catch (Exception error) {
            try { result.put("error", error.getClass().getSimpleName()); } catch (Exception ignored) { }
        } finally {
            if (connection != null) connection.disconnect();
            try {
                File temporary = new File(getFilesDir(), id + ".part");
                File target = new File(getFilesDir(), id + ".json");
                try (FileOutputStream stream = new FileOutputStream(temporary)) { stream.write(result.toString().getBytes(StandardCharsets.UTF_8)); }
                if (!temporary.renameTo(target)) throw new IllegalStateException("Cannot publish probe result");
            } catch (Exception error) { android.util.Log.e("SurgeBridgeProbe", "Cannot store probe result", error); }
            runOnUiThread(this::finish);
        }
    }
}
