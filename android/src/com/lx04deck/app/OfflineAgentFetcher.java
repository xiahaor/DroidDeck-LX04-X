package com.lx04deck.app;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Direct LLM/Agent API balance fetcher used when the Android client is offline
 * (not connected to a PC server) and the user explicitly opted into syncing
 * provider keys from the PC over a trusted LAN.
 *
 * Mirrors {@code pc/agent_tracker.py} endpoints and JSON schema. Never logs API
 * keys or raw response bodies.
 */
final class OfflineAgentFetcher {
    private static final String TAG = "DroidDeckAgent";
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 10000;
    private static final int MAX_RESPONSE_BYTES = 128 * 1024;
    private static final String USER_AGENT = "DroidDeck/2.0";

    private OfflineAgentFetcher() {
    }

    static final class FetchResult {
        final JSONObject agentsJson;
        final String dayKey;
        final int okCount;
        final int totalCount;

        FetchResult(JSONObject agentsJson, String dayKey, int okCount, int totalCount) {
            this.agentsJson = agentsJson;
            this.dayKey = dayKey;
            this.okCount = okCount;
            this.totalCount = totalCount;
        }
    }

    static FetchResult fetch(JSONArray providerConfigs, JSONObject prevSnapshot, String prevDayKey) {
        if (providerConfigs == null || providerConfigs.length() == 0) return null;

        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        boolean sameDay = today.equals(prevDayKey);
        String nowHm = new SimpleDateFormat("HH:mm", Locale.US).format(new Date());
        String nowHms = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());

        Map<String, JSONObject> prevById = new HashMap<>();
        if (prevSnapshot != null) {
            JSONArray prevArr = prevSnapshot.optJSONArray("providers");
            if (prevArr != null) {
                for (int i = 0; i < prevArr.length(); i++) {
                    JSONObject po = prevArr.optJSONObject(i);
                    if (po != null) {
                        String id = po.optString("id", "");
                        if (!id.isEmpty()) prevById.put(id, po);
                    }
                }
            }
        }

        JSONArray outProviders = new JSONArray();
        double totalBalance = 0.0;
        double usedTodayTotal = 0.0;
        String primarySymbol = "";
        int okCount = 0;
        int totalCount = 0;

        for (int i = 0; i < providerConfigs.length(); i++) {
            JSONObject cfg = providerConfigs.optJSONObject(i);
            if (cfg == null) continue;
            String key = cfg.optString("api_key", "").trim();
            if (key.isEmpty()) continue;
            totalCount++;

            String id = cfg.optString("id", "");
            JSONObject prev = prevById.get(id);
            JSONObject queried = queryProvider(cfg, nowHm);

            JSONObject merged = new JSONObject();
            try {
                // Start from previous snapshot entry to preserve PC-synced trend / heatmap / stats.
                if (prev != null) {
                    JSONArray keys = prev.names();
                    if (keys != null) {
                        for (int k = 0; k < keys.length(); k++) {
                            String kn = keys.optString(k);
                            merged.put(kn, prev.opt(kn));
                        }
                    }
                }

                merged.put("id", id);
                merged.put("name", queried.optString("name", cfg.optString("name", "API")));
                merged.put("provider", queried.optString("provider", cfg.optString("provider", "deepseek")));

                boolean ok = queried.optBoolean("ok", false);
                if (ok) {
                    okCount++;
                    double newBal = queried.optDouble("balance", 0.0);
                    boolean hasNewUsed = queried.has("used_total") && !queried.isNull("used_total");
                    double newUsed = hasNewUsed ? queried.optDouble("used_total", 0.0) : Double.NaN;
                    String cur = queried.optString("currency", "USD");
                    String sym = queried.optString("symbol", "$");

                    double prevToday = (sameDay && prev != null) ? prev.optDouble("used_today", 0.0) : 0.0;
                    double delta = 0.0;
                    if (prev != null && prev.optBoolean("ok", false)) {
                        if (hasNewUsed && prev.has("used_total") && !prev.isNull("used_total")) {
                            double d = newUsed - prev.optDouble("used_total", newUsed);
                            if (d > 0) delta = d;
                        } else if (prev.has("balance") && !prev.isNull("balance")) {
                            double d = prev.optDouble("balance", newBal) - newBal;
                            if (d > 0) delta = d;
                        }
                    }
                    double usedToday = round4(prevToday + delta);

                    merged.put("currency", cur);
                    merged.put("symbol", sym);
                    merged.put("balance", round4(newBal));
                    if (hasNewUsed) merged.put("used_total", round4(newUsed));
                    merged.put("used_today", usedToday);
                    merged.put("ok", true);
                    merged.put("error", "");
                    merged.put("updated_at", nowHm);

                    totalBalance += newBal;
                    usedTodayTotal += usedToday;
                    if (primarySymbol.isEmpty()) primarySymbol = sym;
                } else {
                    // Keep last known balance on transient failure instead of wiping it to 0.
                    merged.put("ok", prev != null && prev.optBoolean("ok", false));
                    merged.put("error", queried.optString("error", "查询失败"));
                    if (!sameDay) merged.put("used_today", 0.0);
                    if (prev != null && prev.optBoolean("ok", false)) {
                        totalBalance += prev.optDouble("balance", 0.0);
                        usedTodayTotal += sameDay ? prev.optDouble("used_today", 0.0) : 0.0;
                        if (primarySymbol.isEmpty()) primarySymbol = prev.optString("symbol", "¥");
                    }
                }
                outProviders.put(merged);
            } catch (Exception ignored) {
            }
        }

        if (okCount == 0) {
            Log.i(TAG, "offline refresh failed for all providers (" + totalCount + ")");
            return null;
        }

        JSONObject out = new JSONObject();
        try {
            if (prevSnapshot != null) {
                JSONArray keys = prevSnapshot.names();
                if (keys != null) {
                    for (int k = 0; k < keys.length(); k++) {
                        String kn = keys.optString(k);
                        out.put(kn, prevSnapshot.opt(kn));
                    }
                }
            }
            out.put("configured", true);
            out.put("demo", false);
            out.put("total_balance", round2(totalBalance));
            out.put("used_today", round2(usedTodayTotal));
            out.put("symbol", primarySymbol.isEmpty() ? "¥" : primarySymbol);
            out.put("providers", outProviders);
            out.put("updated_at", nowHms);
        } catch (Exception e) {
            return null;
        }

        Log.i(TAG, "updated offline agent balances ok=" + okCount + "/" + totalCount);
        return new FetchResult(out, today, okCount, totalCount);
    }

    private static JSONObject queryProvider(JSONObject cfg, String nowHm) {
        String id = cfg.optString("id", "");
        String ptype = cfg.optString("provider", "deepseek").trim().toLowerCase(Locale.US);
        String defaultUrl = presetBaseUrl(ptype);
        String defaultCur = presetCurrency(ptype);
        String name = cfg.optString("name", "").trim();
        if (name.isEmpty()) name = presetLabel(ptype);
        String apiKey = cfg.optString("api_key", "").trim();
        String baseUrl = trimTrailingSlash(cfg.optString("base_url", "").trim());
        if (baseUrl.isEmpty()) baseUrl = defaultUrl;
        String currency = cfg.optString("currency", "").trim().toUpperCase(Locale.US);
        if (currency.isEmpty()) currency = defaultCur;

        JSONObject res = new JSONObject();
        try {
            res.put("id", id);
            res.put("name", name);
            res.put("provider", ptype);
            res.put("currency", currency);
            res.put("symbol", currencySymbol(currency));
            res.put("ok", false);
            res.put("error", "");
            res.put("updated_at", nowHm);

            if (apiKey.isEmpty()) {
                res.put("error", "未填写 API Key");
                return res;
            }

            if ("deepseek".equals(ptype)) {
                String url = (baseUrl.isEmpty() ? "https://api.deepseek.com" : baseUrl) + "/user/balance";
                HttpResp r = httpGetJson(url, apiKey);
                if (!r.ok) {
                    res.put("error", r.error);
                    return res;
                }
                JSONArray infos = r.json.optJSONArray("balance_infos");
                if (infos != null && infos.length() > 0) {
                    JSONObject chosen = infos.optJSONObject(0);
                    if (chosen != null) {
                        double bal = chosen.optDouble("total_balance", 0.0);
                        String cur = chosen.optString("currency", currency).toUpperCase(Locale.US);
                        res.put("balance", round4(bal));
                        res.put("currency", cur);
                        res.put("symbol", currencySymbol(cur));
                        res.put("ok", true);
                        return res;
                    }
                }
                res.put("error", "返回无余额字段");
                return res;
            }

            if ("openrouter".equals(ptype)) {
                String root = baseUrl.isEmpty() ? "https://openrouter.ai/api/v1" : baseUrl;
                HttpResp r1 = httpGetJson(root + "/credits", apiKey);
                if (r1.ok && r1.json != null && r1.json.optJSONObject("data") != null) {
                    JSONObject d = r1.json.optJSONObject("data");
                    double totalC = d.optDouble("total_credits", 0.0);
                    double totalU = d.optDouble("total_usage", 0.0);
                    res.put("balance", round4(Math.max(0.0, totalC - totalU)));
                    res.put("used_total", round4(totalU));
                    res.put("currency", "USD");
                    res.put("symbol", "$");
                    res.put("ok", true);
                    return res;
                }
                HttpResp r2 = httpGetJson(root + "/auth/key", apiKey);
                if (r2.ok && r2.json != null && r2.json.optJSONObject("data") != null) {
                    JSONObject d = r2.json.optJSONObject("data");
                    double usage = d.optDouble("usage", 0.0);
                    double bal = 0.0;
                    if (d.has("limit_remaining") && !d.isNull("limit_remaining")) {
                        bal = d.optDouble("limit_remaining", 0.0);
                    } else if (d.has("limit") && !d.isNull("limit")) {
                        bal = Math.max(0.0, d.optDouble("limit", 0.0) - usage);
                    }
                    res.put("balance", round4(bal));
                    res.put("used_total", round4(usage));
                    res.put("currency", "USD");
                    res.put("symbol", "$");
                    res.put("ok", true);
                    return res;
                }
                res.put("error", !r1.error.isEmpty() ? r1.error : r2.error);
                return res;
            }

            if ("siliconflow".equals(ptype)) {
                String url = (baseUrl.isEmpty() ? "https://api.siliconflow.cn" : baseUrl) + "/v1/user/info";
                HttpResp r = httpGetJson(url, apiKey);
                if (!r.ok) {
                    res.put("error", r.error);
                    return res;
                }
                JSONObject d = r.json.optJSONObject("data");
                if (d != null) {
                    double bal = d.has("totalBalance") && !d.isNull("totalBalance")
                            ? d.optDouble("totalBalance", 0.0)
                            : d.optDouble("balance", 0.0);
                    res.put("balance", round4(bal));
                    res.put("currency", "CNY");
                    res.put("symbol", "¥");
                    res.put("ok", true);
                    return res;
                }
                res.put("error", "解析失败");
                return res;
            }

            if ("moonshot".equals(ptype)) {
                String url = (baseUrl.isEmpty() ? "https://api.moonshot.cn" : baseUrl) + "/v1/users/me/balance";
                HttpResp r = httpGetJson(url, apiKey);
                if (!r.ok) {
                    res.put("error", r.error);
                    return res;
                }
                JSONObject d = r.json.optJSONObject("data");
                if (d != null) {
                    double bal = d.optDouble("available_balance", 0.0);
                    res.put("balance", round4(bal));
                    res.put("currency", "CNY");
                    res.put("symbol", "¥");
                    res.put("ok", true);
                    return res;
                }
                res.put("error", "解析失败");
                return res;
            }

            if ("zcode".equals(ptype)) {
                String[] urls = baseUrl.isEmpty()
                        ? new String[]{
                        "https://zcode.z.ai/api/v1/zcode-plan/billing/balance",
                        "https://api.z.ai/api/monitor/usage/quota/limit"
                }
                        : new String[]{
                        baseUrl,
                        "https://zcode.z.ai/api/v1/zcode-plan/billing/balance",
                        "https://api.z.ai/api/monitor/usage/quota/limit"
                };
                String lastErr = "";
                for (String u : urls) {
                    HttpResp r = httpGetJson(u, apiKey);
                    if (r.ok && r.json != null) {
                        double[] pair = extractGenericBalance(r.json);
                        if (!Double.isNaN(pair[0])) {
                            res.put("balance", round4(pair[0]));
                            if (!Double.isNaN(pair[1])) res.put("used_total", round4(pair[1]));
                            res.put("ok", true);
                            return res;
                        }
                    }
                    lastErr = !r.error.isEmpty() ? r.error : "未找到余额字段";
                }
                res.put("error", lastErr);
                return res;
            }

            if ("workbuddy".equals(ptype) || "qoder".equals(ptype)) {
                if (baseUrl.isEmpty()) {
                    res.put("error", "请填写接口 Base URL");
                    return res;
                }
                String root = baseUrl.endsWith("/v1") ? baseUrl.substring(0, baseUrl.length() - 3) : baseUrl;
                String[] urls = new String[]{
                        baseUrl,
                        root + "/v1/dashboard/billing/credit_grants",
                        root + "/v1/credits",
                        root + "/api/user/balance"
                };
                String lastErr = "";
                for (String u : urls) {
                    HttpResp r = httpGetJson(u, apiKey);
                    if (r.ok && r.json != null) {
                        double[] pair = extractGenericBalance(r.json);
                        if (!Double.isNaN(pair[0])) {
                            res.put("balance", round4(pair[0]));
                            if (!Double.isNaN(pair[1])) res.put("used_total", round4(pair[1]));
                            res.put("ok", true);
                            return res;
                        }
                    }
                    lastErr = !r.error.isEmpty() ? r.error : "接口不支持余额查询";
                }
                res.put("error", lastErr);
                return res;
            }

            // oneapi / newapi / custom OpenAI-compatible billing endpoints
            if (baseUrl.isEmpty()) {
                res.put("error", "请填写接口 Base URL");
                return res;
            }
            String root = baseUrl.endsWith("/v1") ? baseUrl.substring(0, baseUrl.length() - 3) : baseUrl;
            HttpResp rSub = httpGetJson(root + "/v1/dashboard/billing/subscription", apiKey);
            if (rSub.ok && rSub.json != null
                    && (rSub.json.has("hard_limit_usd") || rSub.json.has("soft_limit_usd"))) {
                double limitUsd = rSub.json.has("hard_limit_usd")
                        ? rSub.json.optDouble("hard_limit_usd", 0.0)
                        : rSub.json.optDouble("soft_limit_usd", 0.0);
                SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
                long now = System.currentTimeMillis();
                String start = df.format(new Date(now - 90L * 86400L * 1000L));
                String end = df.format(new Date(now + 86400L * 1000L));
                HttpResp rUsage = httpGetJson(
                        root + "/v1/dashboard/billing/usage?start_date=" + start + "&end_date=" + end, apiKey);
                double usedUsd = 0.0;
                if (rUsage.ok && rUsage.json != null) {
                    usedUsd = rUsage.json.optDouble("total_usage", 0.0) / 100.0;
                }
                res.put("balance", round4(Math.max(0.0, limitUsd - usedUsd)));
                res.put("used_total", round4(usedUsd));
                res.put("ok", true);
                return res;
            }
            HttpResp rCg = httpGetJson(root + "/v1/dashboard/billing/credit_grants", apiKey);
            if (rCg.ok && rCg.json != null
                    && (rCg.json.has("total_available") || rCg.json.has("total_granted"))) {
                double avail = rCg.json.optDouble("total_available", 0.0);
                double used = rCg.json.optDouble("total_used", 0.0);
                res.put("balance", round4(avail));
                res.put("used_total", round4(used));
                res.put("ok", true);
                return res;
            }
            res.put("error", !rSub.error.isEmpty() ? rSub.error : (!rCg.error.isEmpty() ? rCg.error : "接口不支持余额查询"));
        } catch (Exception e) {
            try {
                res.put("error", e.getClass().getSimpleName());
            } catch (Exception ignored) {
            }
        }
        return res;
    }

    private static double[] extractGenericBalance(JSONObject data) {
        double bal = Double.NaN;
        double used = Double.NaN;
        double limit = Double.NaN;

        String[] balKeys = new String[]{
                "remaining_credits", "remaining_points", "remaining", "available_balance",
                "total_available", "totalBalance", "credits", "points", "balance", "quota", "available"
        };
        String[] usedKeys = new String[]{
                "used_credits", "used_points", "total_usage", "total_used", "used", "usage"
        };
        String[] limitKeys = new String[]{
                "total_credits", "total_points", "total_quota", "hard_limit_usd", "limit", "total"
        };

        JSONObject[] cands = new JSONObject[]{
                data.optJSONObject("data"),
                data.optJSONObject("result"),
                data
        };
        for (JSONObject obj : cands) {
            if (obj == null) continue;
            if (Double.isNaN(bal)) bal = optFirstFinite(obj, balKeys);
            if (Double.isNaN(used)) used = optFirstFinite(obj, usedKeys);
            if (Double.isNaN(limit)) limit = optFirstFinite(obj, limitKeys);
        }
        if (Double.isNaN(bal) && !Double.isNaN(limit) && !Double.isNaN(used)) {
            bal = Math.max(0.0, limit - used);
        }
        return new double[]{bal, used};
    }

    private static double optFirstFinite(JSONObject obj, String[] keys) {
        for (String k : keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                double v = obj.optDouble(k, Double.NaN);
                if (!Double.isNaN(v) && !Double.isInfinite(v)) return v;
            }
        }
        return Double.NaN;
    }

    private static final class HttpResp {
        final boolean ok;
        final JSONObject json;
        final String error;

        HttpResp(boolean ok, JSONObject json, String error) {
            this.ok = ok;
            this.json = json;
            this.error = error;
        }
    }

    private static HttpResp httpGetJson(String urlStr, String bearerKey) {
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
                conn.setRequestProperty("Authorization", "Bearer " + bearerKey);
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("User-Agent", USER_AGENT);
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    Log.i(TAG, "http " + code + " for " + url.getHost());
                    return new HttpResp(false, null, "HTTP " + code);
                }
                in = conn.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int total = 0;
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_RESPONSE_BYTES) {
                        return new HttpResp(false, null, "响应过大");
                    }
                    bos.write(buf, 0, n);
                }
                String raw = new String(bos.toByteArray(), StandardCharsets.UTF_8);
                return new HttpResp(true, new JSONObject(raw), "");
            } catch (SocketTimeoutException e) {
                Log.i(TAG, "timeout (" + (attempt + 1) + "/2) for " + safeHost(urlStr));
            } catch (Exception e) {
                Log.i(TAG, "error for " + safeHost(urlStr) + ": " + e.getClass().getSimpleName());
                return new HttpResp(false, null, e.getClass().getSimpleName());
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
        return new HttpResp(false, null, "请求超时");
    }

    private static String safeHost(String urlStr) {
        try {
            return new URL(urlStr).getHost();
        } catch (Exception e) {
            return "?";
        }
    }

    private static String trimTrailingSlash(String s) {
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String presetLabel(String ptype) {
        switch (ptype) {
            case "workbuddy": return "WorkBuddy";
            case "qoder": return "Qoder";
            case "zcode": return "ZCode";
            case "deepseek": return "DeepSeek";
            case "openrouter": return "OpenRouter";
            case "siliconflow": return "硅基流动";
            case "moonshot": return "Moonshot Kimi";
            case "oneapi": return "OneAPI / NewAPI 中转";
            default: return "自定义 OpenAI 兼容";
        }
    }

    private static String presetBaseUrl(String ptype) {
        switch (ptype) {
            case "qoder": return "https://api.qoder.com.cn";
            case "zcode": return "https://zcode.z.ai/api/v1/zcode-plan/billing/balance";
            case "deepseek": return "https://api.deepseek.com";
            case "openrouter": return "https://openrouter.ai/api/v1";
            case "siliconflow": return "https://api.siliconflow.cn";
            case "moonshot": return "https://api.moonshot.cn";
            default: return "";
        }
    }

    private static String presetCurrency(String ptype) {
        switch (ptype) {
            case "workbuddy":
            case "qoder":
            case "zcode": return "PTS";
            case "deepseek":
            case "siliconflow":
            case "moonshot": return "CNY";
            default: return "USD";
        }
    }

    private static String currencySymbol(String cur) {
        String c = cur != null ? cur.toUpperCase(Locale.US) : "USD";
        if ("CNY".equals(c) || "RMB".equals(c) || "¥".equals(c)) return "¥";
        if ("EUR".equals(c) || "€".equals(c)) return "€";
        if ("PTS".equals(c) || "POINTS".equals(c) || "CREDITS".equals(c) || "积分".equals(c)) return "pts";
        return "$";
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
