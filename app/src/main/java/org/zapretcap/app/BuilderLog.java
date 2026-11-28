package org.zapretcap.app;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

final class BuilderLog implements AutoCloseable {
    private static final String TAG = "ZapretCapBuilder";
    private static final long SEGMENT_BYTES = 8L * 1024 * 1024;

    private final String run = Long.toString(System.currentTimeMillis());
    private final long started = SystemClock.elapsedRealtime();
    private final File current;
    private final File previous;
    private BufferedWriter writer;
    private long bytes;
    private boolean closed;

    BuilderLog(Context context) {
        File directory = new File(context.getFilesDir(), "builder-log");
        current = new File(directory, "current.jsonl");
        previous = new File(directory, "previous.jsonl");
        try {
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("mkdir " + directory.getName());
            }
            rotate();
        } catch (IOException e) {
            Log.w(TAG, "Could not open run log", e);
        }
    }

    void event(String event, String check, Object... fields) {
        write(true, event, check, fields);
    }

    void detail(String event, String check, Object... fields) {
        write(false, event, check, fields);
    }

    private synchronized void write(boolean mirror, String event, String check, Object... fields) {
        if (closed) {
            return;
        }
        try {
            JSONObject json = new JSONObject();
            json.put("time_ms", System.currentTimeMillis());
            json.put("elapsed_ms", SystemClock.elapsedRealtime() - started);
            json.put("run", run);
            json.put("event", event);
            if (check != null) {
                json.put("check", check);
            }
            for (int i = 0; i < fields.length; i += 2) {
                Object value = fields[i + 1];
                json.put((String) fields[i], value == null ? JSONObject.NULL : value);
            }
            String line = json.toString();
            if (mirror || writer == null) {
                Log.i(TAG, line);
            }
            if (writer != null) {
                bytes += line.getBytes(StandardCharsets.UTF_8).length + 1L;
                writer.write(line);
                writer.newLine();
                writer.flush();
                if (bytes >= SEGMENT_BYTES) {
                    rotate();
                }
            }
        } catch (JSONException | IOException e) {
            Log.w(TAG, "Could not write run log", e);
            closeWriter();
        }
    }

    private void rotate() throws IOException {
        closeWriter();
        if (current.exists()) {
            if ((previous.exists() && !previous.delete()) || !current.renameTo(previous)) {
                throw new IOException("Could not rotate run log");
            }
        }
        writer = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(current), StandardCharsets.UTF_8));
        bytes = 0;
    }

    private void closeWriter() {
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException e) {
                Log.w(TAG, "Could not close run log", e);
            } finally {
                writer = null;
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        closeWriter();
    }

    static String error(Throwable failure) {
        String message = failure.getMessage();
        if (message == null) {
            return failure.getClass().getSimpleName();
        }
        for (String line : message.split("\\r?\\n")) {
            if (line.startsWith("ERROR:")) {
                return sanitize(line);
            }
        }
        return sanitize(message.split("\\r?\\n", 2)[0]);
    }

    private static String sanitize(String text) {
        String clean = text.replaceAll("https?://\\S+", "[URL]");
        return clean.substring(0, Math.min(clean.length(), 350));
    }
}
