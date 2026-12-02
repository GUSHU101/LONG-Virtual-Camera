package com.gushu.longvc;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

record ProxyLocation(double latitude, double longitude, String area, int accuracyKm, String timeZone) {
    static ProxyLocation parse(String encoded) throws JSONException {
        if (encoded.isEmpty() || encoded.length() > 5464) throw new IllegalArgumentException("Location size");
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (bytes.length > 4096) throw new IllegalArgumentException("Location size");
        JSONTokener json = new JSONTokener(new String(bytes, StandardCharsets.UTF_8));
        if (!(json.nextValue() instanceof JSONObject row) || json.nextClean() != 0) {
            throw new IllegalArgumentException("Location response");
        }
        double latitude = row.optDouble("latitude", Double.NaN);
        double longitude = row.optDouble("longitude", Double.NaN);
        if (!Double.isFinite(latitude) || Math.abs(latitude) > 90
                || !Double.isFinite(longitude) || Math.abs(longitude) > 180) {
            throw new IllegalArgumentException("Location coordinates");
        }
        Set<String> parts = new LinkedHashSet<>();
        for (String field : new String[]{"city", "region", "country"}) {
            Object value = row.opt(field);
            if (value instanceof String part && !part.isBlank() && part.length() <= 90
                    && part.codePoints().noneMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT)) {
                parts.add(part.trim());
            }
        }
        int accuracy = row.optInt("accuracy", 0);
        String zone = row.optString("timezone", "");
        return new ProxyLocation(latitude, longitude, String.join(" · ", parts),
                accuracy > 0 && accuracy <= 20_000 ? accuracy : 0, validTimeZone(zone) ? zone : "");
    }

    static boolean validTimeZone(String zone) {
        return !zone.isEmpty() && zone.length() < 40 && ZoneId.getAvailableZoneIds().contains(zone);
    }

    String coordinates() { return String.format(Locale.ROOT, "%.5f, %.5f", latitude, longitude); }
}
