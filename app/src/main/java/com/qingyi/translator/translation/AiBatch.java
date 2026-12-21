package com.qingyi.translator.translation;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** No Android dependencies. An unresolved slot is retried locally by the caller. */
final class AiBatch {
    static int end(List<String> texts, int start) {
        int chars = 0, i = start;
        while (i < texts.size() && i - start < 10) {
            int next = texts.get(i).length();
            if (i > start && chars + next > 6000) break;
            chars += next;
            i++;
        }
        return i;
    }

    static String[] decode(String raw, List<String> keys) {
        String[] out = new String[keys.size()];
        if (raw == null) return out;
        try {
            JSONObject choice = new JSONObject(raw).getJSONArray("choices").getJSONObject(0);
            String finish = choice.optString("finish_reason", "stop");
            if (!"stop".equals(finish)) return out;
            Object data = choice.getJSONObject("message").get("content");
            if (data instanceof String) {
                String body = ((String) data).trim();
                if (body.startsWith("```") && body.endsWith("```") && body.indexOf('\n') >= 0) {
                    body = body.substring(body.indexOf('\n') + 1, body.length() - 3).trim();
                }
                data = body.startsWith("{") ? new JSONObject(body).getJSONArray("translations")
                        : new JSONArray(body);
            }
            if (!(data instanceof JSONArray rows)) return out;
            boolean[] seen = new boolean[out.length];
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                Object token = row.opt("id");
                if (!(token instanceof Number || token instanceof String)) continue;
                String idText = token.toString();
                if (idText.length() != 1) continue; // batches have at most ten slots
                int id = idText.charAt(0) - '0';
                if (id < 0 || id >= out.length) continue;
                if (seen[id]) {
                    out[id] = null;
                    continue;
                }
                seen[id] = true;
                if (!(row.opt("zh") instanceof String value)) continue;
                value = value.trim();
                if (!value.isEmpty() && value.length() <= 4096 && !value.equalsIgnoreCase("null")
                        && !value.equalsIgnoreCase(keys.get(id))) out[id] = value;
            }
        } catch (JSONException | IndexOutOfBoundsException malformed) {
            return new String[keys.size()];
        }
        return out;
    }
}
