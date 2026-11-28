package org.zapretcap.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.IOException;
import java.io.Reader;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Reads a direct video URL from the watch page without downloading a stream over TCP. */
final class YoutubeMediaLocator {
    private static final int PAGE_LIMIT = 4 * 1024 * 1024;
    private static final Pattern PLAYER_RESPONSE = Pattern.compile(
            "(?:ytInitialPlayerResponse|[\\x22\\x27]ytInitialPlayerResponse[\\x22\\x27]\\])\\s*=\\s*(?=\\{)");
    private static final String USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/143.0.0.0 Mobile Safari/537.36";

    private YoutubeMediaLocator() {
    }

    static VideoTest.Media lookup(int socksPort) throws IOException, JSONException {
        OkHttpClient client = new OkHttpClient.Builder()
                .proxy(new Proxy(Proxy.Type.SOCKS, new InetSocketAddress("127.0.0.1", socksPort)))
                .followRedirects(false)
                .callTimeout(12, TimeUnit.SECONDS)
                .build();
        Request page = new Request.Builder().url(VideoTest.URL + "&hl=en")
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "en")
                .build();
        try (Response response = client.newCall(page).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) {
                throw new IOException("YouTube watch page returned HTTP " + response.code());
            }
            StringBuilder contents = new StringBuilder();
            try (Reader reader = body.charStream()) {
                char[] buffer = new char[8192];
                while (contents.length() < PAGE_LIMIT) {
                    int size = reader.read(buffer, 0, Math.min(buffer.length, PAGE_LIMIT - contents.length()));
                    if (size < 0) {
                        break;
                    }
                    contents.append(buffer, 0, size);
                }
            }
            return extract(contents.toString());
        } finally {
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        }
    }

    static VideoTest.Media extract(String page) throws JSONException {
        Matcher marker = PLAYER_RESPONSE.matcher(page);
        if (!marker.find()) {
            return null;
        }
        Object object = new JSONTokener(page.substring(marker.end())).nextValue();
        if (!(object instanceof JSONObject)) {
            return null;
        }
        JSONObject data = ((JSONObject) object).optJSONObject("streamingData");
        if (data == null) {
            return null;
        }
        JSONArray formats = new JSONArray();
        addFormats(formats, data.optJSONArray("adaptiveFormats"));
        addFormats(formats, data.optJSONArray("formats"));
        return VideoTest.selectVideoMedia(formats, null, USER_AGENT);
    }

    private static void addFormats(JSONArray destination, JSONArray source) throws JSONException {
        if (source == null) {
            return;
        }
        for (int i = 0; i < source.length(); i++) {
            JSONObject format = source.optJSONObject(i);
            if (format != null && format.optString("mimeType").startsWith("video/")) {
                format.put("protocol", "https");
                format.put("vcodec", "video");
                destination.put(format);
            }
        }
    }
}
