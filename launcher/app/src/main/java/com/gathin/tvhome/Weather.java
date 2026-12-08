package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One weather line under the date, e.g. "72°F · Partly cloudy".
 *
 * Settings come from the launcher's config.json overlay:
 *   "weather_city": "Austin"   (empty hides the line)
 *   "weather_units": "f"       ("f" Fahrenheit, "c" Celsius)
 *
 * Data is Open-Meteo (open-meteo.com), free and keyless: its geocoding API turns the
 * city into coordinates (cached), and the forecast API gives the current temperature
 * and condition code. Refreshed every 30 minutes while Home is attached.
 */
final class Weather {
    private static final String TAG = "Weather";
    private static final long REFRESH_MS = 30 * 60 * 1000L;
    private static final String PREFS = "weather";
    private static final int TIMEOUT_MS = 10000;

    private final Context app;
    private final TextView view;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final String city;
    private final String units;
    private final SharedPreferences prefs;
    private final Runnable refresh = this::fetch;
    private volatile boolean stopped;

    private Weather(Context ctx, TextView view, String city, String units) {
        this.app = ctx.getApplicationContext();
        this.view = view;
        this.city = city;
        this.units = units;
        this.prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Attaches the weather line to {@code view}; hides it when weather_city is empty. */
    static void attach(Context ctx, TextView view) {
        String city = "";
        String units = "f";
        File dir = Config.dir(ctx);
        File file = dir != null ? new File(dir, Config.FILE_NAME) : null;
        if (file != null && file.isFile()) {
            try (BufferedReader r = new BufferedReader(new java.io.FileReader(file))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
                JSONObject json = new JSONObject(sb.toString());
                city = json.optString("weather_city", "").trim();
                units = json.optString("weather_units", "f").trim().toLowerCase();
            } catch (Exception e) {
                Log.w(TAG, "config not readable: " + e);
            }
        }
        if (city.isEmpty()) {
            view.setVisibility(View.GONE);
            return;
        }
        Weather weather = new Weather(ctx, view, city, units);
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { weather.start(); }
            @Override public void onViewDetachedFromWindow(View v) { weather.stop(); }
        });
        if (view.isAttachedToWindow()) weather.start();
    }

    private void start() {
        if (stopped) return;
        String cached = prefs.getString("text", null);
        if (cached != null) view.setText(cached);
        view.setVisibility(View.VISIBLE);
        handler.removeCallbacks(refresh);
        handler.post(refresh);
    }

    private void stop() {
        stopped = true;
        handler.removeCallbacksAndMessages(null);
        executor.shutdownNow();
    }

    private void fetch() {
        executor.execute(() -> {
            String text = null;
            try {
                text = fetchWeather();
            } catch (Exception e) {
                Log.w(TAG, "fetch failed: " + e);
            }
            final String result = text;
            handler.post(() -> {
                if (stopped) return;
                if (result != null) {
                    prefs.edit().putString("text", result).apply();
                    view.setText(result);
                    view.setVisibility(View.VISIBLE);
                }
                handler.postDelayed(refresh, REFRESH_MS);
            });
        });
    }

    private String fetchWeather() throws Exception {
        double lat;
        double lon;
        String cityKey = "coords." + city.toLowerCase();
        String cached = prefs.getString(cityKey, null);
        if (cached != null) {
            String[] parts = cached.split(",");
            lat = Double.parseDouble(parts[0]);
            lon = Double.parseDouble(parts[1]);
        } else {
            JSONObject geo = new JSONObject(get("https://geocoding-api.open-meteo.com/v1/search?count=1&language=en&format=json&name="
                    + URLEncoder.encode(city, "UTF-8")));
            JSONArray results = geo.optJSONArray("results");
            if (results == null || results.length() == 0) throw new IllegalStateException("unknown city " + city);
            JSONObject first = results.getJSONObject(0);
            lat = first.getDouble("latitude");
            lon = first.getDouble("longitude");
            prefs.edit().putString(cityKey, lat + "," + lon).apply();
        }
        String unit = "c".equals(units) ? "celsius" : "fahrenheit";
        JSONObject f = new JSONObject(get("https://api.open-meteo.com/v1/forecast?current_weather=true&temperature_unit="
                + unit + "&latitude=" + lat + "&longitude=" + lon));
        JSONObject current = f.getJSONObject("current_weather");
        int temp = Math.round((float) current.getDouble("temperature"));
        int code = current.getInt("weathercode");
        return temp + (unit.startsWith("f") ? "°F" : "°C") + " · " + describe(code);
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setRequestProperty("User-Agent", "CleanYourTV-weather");
            if (c.getResponseCode() != 200) throw new IllegalStateException("HTTP " + c.getResponseCode());
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    /** Short text for an Open-Meteo WMO weather code. */
    private static String describe(int code) {
        if (code == 0) return "Clear";
        if (code <= 2) return "Partly cloudy";
        if (code == 3) return "Overcast";
        if (code == 45 || code == 48) return "Fog";
        if (code >= 51 && code <= 57) return "Drizzle";
        if (code >= 61 && code <= 67) return "Rain";
        if (code >= 71 && code <= 77) return "Snow";
        if (code >= 80 && code <= 82) return "Showers";
        if (code == 85 || code == 86) return "Snow showers";
        if (code >= 95) return "Thunderstorm";
        return "Weather";
    }
}
