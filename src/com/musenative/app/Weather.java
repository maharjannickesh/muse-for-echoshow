package com.musenative.app;

import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.TimeZone;
import org.json.JSONObject;

/** Current conditions for where the device is: approximate location from its internet address
 *  (the Echo has no GPS), then Open-Meteo for the weather there. No account or key. */
final class Weather {
    interface Sink { void weather(int wmoCode, boolean isDay, String place, TimeZone tz, float temp, float[] hi, float[] lo, int[] codes, boolean fahrenheit); }
    private static double lat = Double.NaN, lon;
    private static String place = "", zone, country = "";

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000); c.setReadTimeout(8000); c.setRequestProperty("User-Agent", "muse-native-launcher");
        try { InputStream in = c.getInputStream(); ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[4096]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n); return o.toString("UTF-8"); }
        finally { c.disconnect(); }
    }

    static void refresh(Sink sink) {
        try {
            if (Double.isNaN(lat)) {
                JSONObject j = new JSONObject(get("https://ipapi.co/json/"));
                lat = j.getDouble("latitude"); lon = j.getDouble("longitude");
                place = j.optString("city", ""); country = j.optString("country_code", ""); zone = j.optString("timezone", null);
            }
            // two decimals is about a kilometre: enough for weather, no more precise than needed
            boolean f = "US".equals(country);
            String u = "https://api.open-meteo.com/v1/forecast?latitude=" + Math.round(lat * 100) / 100.0 + "&longitude=" + Math.round(lon * 100) / 100.0 + "&current=is_day,weather_code,temperature_2m&daily=weather_code,temperature_2m_max,temperature_2m_min&forecast_days=4&timezone=auto" + (f ? "&temperature_unit=fahrenheit" : "");
            JSONObject all = new JSONObject(get(u)); JSONObject cur = all.getJSONObject("current"), d = all.getJSONObject("daily");
            int n = d.getJSONArray("weather_code").length(); float[] hi = new float[n], lo = new float[n]; int[] codes = new int[n];
            for (int i = 0; i < n; i++) { hi[i] = (float) d.getJSONArray("temperature_2m_max").getDouble(i); lo[i] = (float) d.getJSONArray("temperature_2m_min").getDouble(i); codes[i] = d.getJSONArray("weather_code").getInt(i); }
            int code = cur.getInt("weather_code"); boolean day = cur.getInt("is_day") == 1;
            Log.i("MuseNative", "weather: code " + code + " day=" + day);
            sink.weather(code, day, place, zone == null ? null : TimeZone.getTimeZone(zone), (float) cur.getDouble("temperature_2m"), hi, lo, codes, f);
        } catch (Throwable t) { Log.w("MuseNative", "weather unavailable: " + t); }
    }
}
