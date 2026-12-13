package com.skk.manga;

import android.graphics.Bitmap;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
final class Gemini {
    static final class Bubble {
        float top, left, bottom, right; // 0..1
        String text;
    }

    static final class HttpError extends IOException {
        final int code;
        HttpError(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    private static final String PROMPT =
            "This is a screenshot of a Japanese manga page. Find every speech bubble, caption and "
            + "narration box containing Japanese text. Read vertical text right to left. Translate "
            + "directly from Japanese into natural spoken Korean, keeping each character's tone and "
            + "using the other bubbles as context. Skip app UI, page numbers and ads. Return only a "
            + "JSON array of {\"box_2d\":[ymin,xmin,ymax,xmax],\"ko\":\"...\"} with coordinates "
            + "normalized to 0-1000. Return [] if there is no Japanese text.";

    interface Listener {
        /** Called for each bubble as it arrives. Return false to abandon the request. */
        boolean onBubble(Bubble bubble);
    }

    static void translate(Bitmap image, String key, String model, Listener listener) throws Exception {
        if (image.getWidth() > 768) { // smaller upload, faster answer
            image = Bitmap.createScaledBitmap(image, 768, image.getHeight() * 768 / image.getWidth(), true);
        }
        ByteArrayOutputStream jpg = new ByteArrayOutputStream();
        image.compress(Bitmap.CompressFormat.JPEG, 75, jpg);

        JSONObject inline = new JSONObject()
                .put("mime_type", "image/jpeg")
                .put("data", Base64.encodeToString(jpg.toByteArray(), Base64.NO_WRAP));
        JSONArray parts = new JSONArray()
                .put(new JSONObject().put("inline_data", inline))
                .put(new JSONObject().put("text", PROMPT));
        JSONObject config = new JSONObject().put("response_mime_type", "application/json");
        if (model.contains("lite")) {
            config.put("thinkingConfig", new JSONObject().put("thinkingLevel", "minimal"));
        }
        JSONObject body = new JSONObject()
                .put("contents", new JSONArray().put(new JSONObject().put("parts", parts)))
                .put("generationConfig", config);

        HttpURLConnection c = (HttpURLConnection) new URL(
                "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":streamGenerateContent?alt=sse")
                .openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("x-goog-api-key", key);
        c.setDoOutput(true);
        try (OutputStream out = c.getOutputStream()) {
            out.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        if (code != 200) {
            c.disconnect();
            throw new HttpError(code);
        }

        StringBuilder text = new StringBuilder(); // the JSON array, as far as received
        int scanned = 0, depth = 0, objectStart = 0;
        boolean inString = false, escaped = false;
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (!line.startsWith("data:")) continue;
                JSONArray candidates = new JSONObject(line.substring(5).trim()).optJSONArray("candidates");
                if (candidates == null) continue;
                JSONObject content = candidates.getJSONObject(0).optJSONObject("content");
                JSONArray out = content == null ? null : content.optJSONArray("parts");
                if (out == null) continue;
                for (int i = 0; i < out.length(); i++) text.append(out.getJSONObject(i).optString("text"));

                // hand over every object that is now complete
                for (; scanned < text.length(); scanned++) {
                    char ch = text.charAt(scanned);
                    if (inString) {
                        if (escaped) escaped = false;
                        else if (ch == '\\') escaped = true;
                        else if (ch == '"') inString = false;
                    } else if (ch == '"') {
                        inString = true;
                    } else if (ch == '{') {
                        if (depth++ == 0) objectStart = scanned;
                    } else if (ch == '}' && --depth == 0) {
                        Bubble b = parse(new JSONObject(text.substring(objectStart, scanned + 1)));
                        if (b != null && !listener.onBubble(b)) return;
                    }
                }
            }
        } finally {
            c.disconnect();
        }
    }

    private static Bubble parse(JSONObject o) throws Exception {
        JSONArray box = o.optJSONArray("box_2d");
        if (box == null || box.length() != 4) return null;
        Bubble b = new Bubble();
        b.top = (float) box.getDouble(0) / 1000f;
        b.left = (float) box.getDouble(1) / 1000f;
        b.bottom = (float) box.getDouble(2) / 1000f;
        b.right = (float) box.getDouble(3) / 1000f;
        b.text = o.optString("ko");
        return b;
    }
}
