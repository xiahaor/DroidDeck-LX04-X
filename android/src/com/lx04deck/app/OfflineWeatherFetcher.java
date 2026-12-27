package com.lx04deck.app;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Lightweight direct Open-Meteo weather fetcher used when the Android client
 * is offline (not connected to a PC server). Produces the exact same JSON
 * schema as {@code pc/weather_tracker.py} and {@link DeckModels.WeatherState}.
 */
final class OfflineWeatherFetcher {
    private static final String TAG = "DroidDeckWeather";
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 10000;
    private static final int MAX_RESPONSE_BYTES = 64 * 1024;
    private static final String USER_AGENT = "DroidDeck/2.0";

    private OfflineWeatherFetcher() {
    }

    static final class Location {
        final String city;
        final double lat;
        final double lon;

        Location(String city, double lat, double lon) {
            this.city = city;
            this.lat = lat;
            this.lon = lon;
        }
    }

    static final class Result {
        final JSONObject weatherJson;
        final Location location;
        final String source;

        Result(JSONObject weatherJson, Location location, String source) {
            this.weatherJson = weatherJson;
            this.location = location;
            this.source = source;
        }
    }

    static Result fetch(String cachedCity, Double cachedLat, Double cachedLon, String cachedLatCity) {
        String cleanCity = cachedCity != null ? cachedCity.trim() : "";
        String cleanLatCity = cachedLatCity != null ? cachedLatCity.trim() : "";

        Location loc = null;
        String source;
        boolean hasCachedCoords = cachedLat != null && cachedLon != null
                && !Double.isNaN(cachedLat) && !Double.isNaN(cachedLon)
                && !Double.isInfinite(cachedLat) && !Double.isInfinite(cachedLon);

        if (hasCachedCoords && (cleanCity.isEmpty() || cleanCity.equalsIgnoreCase(cleanLatCity))) {
            String display = cleanCity.isEmpty() ? cleanLatCity : cleanCity;
            if (display.isEmpty()) display = "本地";
            loc = new Location(display, cachedLat, cachedLon);
            source = "cached_coords";
        } else if (!cleanCity.isEmpty()) {
            GeoOutcome geo = geocodeCity(cleanCity);
            if (geo.location != null) {
                // Keep the PC-synced city name verbatim while saving its resolved coords.
                loc = new Location(cleanCity, geo.location.lat, geo.location.lon);
                source = "geocoded";
            } else {
                // Never overwrite a PC-synced city with IP geolocation.
                Log.i(TAG, geo.networkFailed
                        ? "geocode network failed for synced city=" + cleanCity
                        : "geocode returned no result for synced city=" + cleanCity);
                return null;
            }
        } else {
            loc = detectLocation();
            source = "ip_geo";
        }

        if (loc == null) {
            Log.i(TAG, "no location resolved for offline weather");
            return null;
        }

        JSONObject weather = fetchByCoords(loc.lat, loc.lon, loc.city);
        if (weather == null) {
            return null;
        }
        Log.i(TAG, "updated offline weather via " + source + ": "
                + loc.city + " " + weather.optInt("temp") + "C " + weather.optString("desc"));
        return new Result(weather, loc, source);
    }

    private static final class GeoOutcome {
        final Location location;
        final boolean networkFailed;

        GeoOutcome(Location location, boolean networkFailed) {
            this.location = location;
            this.networkFailed = networkFailed;
        }
    }

    private static GeoOutcome geocodeCity(String city) {
        try {
            String encoded = URLEncoder.encode(city, "UTF-8");
            String url = "https://geocoding-api.open-meteo.com/v1/search?name="
                    + encoded + "&count=1&language=zh&format=json";
            String body = httpGet(url);
            if (body == null) return new GeoOutcome(null, true);
            JSONObject obj = new JSONObject(body);
            JSONArray results = obj.optJSONArray("results");
            if (results == null || results.length() == 0) {
                return new GeoOutcome(null, false);
            }
            JSONObject first = results.optJSONObject(0);
            if (first == null) return new GeoOutcome(null, false);
            double lat = first.optDouble("latitude", Double.NaN);
            double lon = first.optDouble("longitude", Double.NaN);
            if (Double.isNaN(lat) || Double.isNaN(lon)) {
                return new GeoOutcome(null, false);
            }
            String display = first.optString("name", "").trim();
            if (display.isEmpty()) display = city;
            return new GeoOutcome(new Location(display, lat, lon), false);
        } catch (Exception e) {
            Log.i(TAG, "geocode failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return new GeoOutcome(null, true);
        }
    }

    private static Location detectLocation() {
        try {
            String body = httpGet("http://ip-api.com/json/?lang=zh-CN");
            if (body != null) {
                JSONObject d = new JSONObject(body);
                if ("success".equals(d.optString("status"))) {
                    String city = d.optString("city", "").trim();
                    if (city.isEmpty()) city = d.optString("regionName", "").trim();
                    double lat = d.optDouble("lat", Double.NaN);
                    double lon = d.optDouble("lon", Double.NaN);
                    if (!city.isEmpty() && !Double.isNaN(lat) && !Double.isNaN(lon)) {
                        return new Location(city, lat, lon);
                    }
                }
            }
        } catch (Exception e) {
            Log.i(TAG, "ip-api failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        try {
            String body = httpGet("https://ipwho.is/");
            if (body != null) {
                JSONObject d = new JSONObject(body);
                if (d.optBoolean("success", false)) {
                    String city = d.optString("city", "").trim();
                    if (city.isEmpty()) city = d.optString("region", "").trim();
                    double lat = d.optDouble("latitude", Double.NaN);
                    double lon = d.optDouble("longitude", Double.NaN);
                    if (!city.isEmpty() && !Double.isNaN(lat) && !Double.isNaN(lon)) {
                        return new Location(city, lat, lon);
                    }
                }
            }
        } catch (Exception e) {
            Log.i(TAG, "ipwho.is failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        return null;
    }

    private static JSONObject fetchByCoords(double lat, double lon, String displayCity) {
        try {
            String url = "https://api.open-meteo.com/v1/forecast?latitude=" + lat
                    + "&longitude=" + lon
                    + "&current_weather=true"
                    + "&daily=weathercode,temperature_2m_max,temperature_2m_min"
                    + "&timezone=auto&forecast_days=3";
            String body = httpGet(url);
            if (body == null) return null;

            JSONObject fc = new JSONObject(body);
            JSONObject cur = fc.optJSONObject("current_weather");
            JSONObject daily = fc.optJSONObject("daily");
            if (cur == null) return null;

            int curTemp = (int) Math.round(cur.optDouble("temperature", 20.0));
            int curCode = cur.optInt("weathercode", 0);
            String[] curInfo = wmoInfo(curCode);

            JSONArray mins = daily != null ? daily.optJSONArray("temperature_2m_min") : null;
            JSONArray maxs = daily != null ? daily.optJSONArray("temperature_2m_max") : null;
            JSONArray codes = daily != null ? daily.optJSONArray("weathercode") : null;
            String[] labels = new String[]{"今天", "明天", "后天"};
            JSONArray days = new JSONArray();
            int count = (mins != null && maxs != null)
                    ? Math.min(3, Math.min(mins.length(), maxs.length())) : 0;
            for (int i = 0; i < count; i++) {
                int c = (codes != null && i < codes.length()) ? codes.optInt(i, curCode) : curCode;
                String[] info = wmoInfo(c);
                JSONObject day = new JSONObject();
                day.put("label", labels[i]);
                day.put("min", (int) Math.round(mins.optDouble(i, curTemp)));
                day.put("max", (int) Math.round(maxs.optDouble(i, curTemp)));
                day.put("icon", info[1]);
                day.put("desc", info[0]);
                days.put(day);
            }

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("city", displayCity);
            out.put("temp", curTemp);
            out.put("desc", curInfo[0]);
            out.put("icon", curInfo[1]);
            out.put("days", days);
            return out;
        } catch (Exception e) {
            Log.i(TAG, "forecast failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    private static String[] wmoInfo(int code) {
        switch (code) {
            case 0: return new String[]{"晴", "sun"};
            case 1: return new String[]{"晴间多云", "sun"};
            case 2: return new String[]{"多云", "cloud_sun"};
            case 3: return new String[]{"阴", "cloud"};
            case 45: return new String[]{"雾", "cloud"};
            case 48: return new String[]{"雾凇", "cloud"};
            case 51: return new String[]{"毛毛雨", "rain"};
            case 53: return new String[]{"小雨", "rain"};
            case 55: return new String[]{"中雨", "rain"};
            case 61: return new String[]{"小雨", "rain"};
            case 63: return new String[]{"中雨", "rain"};
            case 65: return new String[]{"大雨", "rain"};
            case 71: return new String[]{"小雪", "snow"};
            case 73: return new String[]{"中雪", "snow"};
            case 75: return new String[]{"大雪", "snow"};
            case 80: return new String[]{"阵雨", "rain"};
            case 81: return new String[]{"强阵雨", "rain"};
            case 82: return new String[]{"暴雨", "rain"};
            case 95:
            case 96: return new String[]{"雷阵雨", "storm"};
            case 99: return new String[]{"强雷暴", "storm"};
            default: return new String[]{"多云", "cloud_sun"};
        }
    }

    private static String httpGet(String urlStr) {
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = null;
            InputStream in = null;
            try {
                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", USER_AGENT);
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    Log.i(TAG, "http " + code + " for " + url.getHost());
                    return null;
                }
                in = conn.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int total = 0;
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_RESPONSE_BYTES) return null;
                    bos.write(buf, 0, n);
                }
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            } catch (java.net.SocketTimeoutException e) {
                Log.i(TAG, "timeout (" + (attempt + 1) + "/2) for " + urlStr + ": " + e.getMessage());
            } catch (Exception e) {
                Log.i(TAG, "http error for " + urlStr + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
                return null;
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Exception ignored) {
                    }
                }
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return null;
    }
}
