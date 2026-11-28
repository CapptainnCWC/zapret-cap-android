package org.zapretcap.app;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class TgRouteProfile {
    private static final String HEADER = "# tgws-routes-v1";
    private static final String ROUTE = "# dc ";

    final List<String> fallback;
    final Map<Integer, List<String>> rules;

    TgRouteProfile(List<String> fallback, Map<Integer, List<String>> rules) {
        this.fallback = new ArrayList<>(fallback);
        this.rules = new LinkedHashMap<>();
        rules.forEach((dc, lines) -> this.rules.put(dc, new ArrayList<>(lines)));
    }

    static TgRouteProfile all(List<String> rules) {
        return new TgRouteProfile(rules, Collections.emptyMap());
    }

    List<String> forRoute(int dc) {
        return rules.getOrDefault(dc, fallback);
    }

    static TgRouteProfile load(Context context, String kind, String name) throws IOException {
        if (TgEngine.DIRECT.equals(name)) {
            return all(Collections.emptyList());
        }
        File file = Data.generatedFile(context, name);
        if (name.startsWith("tg-auto-") && file != null) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8))) {
                reader.readLine();
                if (HEADER.equals(reader.readLine())) {
                    return readRoutes(reader);
                }
            }
        }
        return all(Data.vpnResolvedRules(context, kind, name));
    }

    static TgRouteProfile readDraft(BufferedReader reader) throws IOException {
        if (!HEADER.equals(reader.readLine())) {
            throw new IOException("Некорректный файл профиля TG WS Proxy");
        }
        return readRoutes(reader);
    }

    private static TgRouteProfile readRoutes(BufferedReader reader) throws IOException {
        List<String> fallback = new ArrayList<>();
        Map<Integer, List<String>> routes = new LinkedHashMap<>();
        List<String> current = fallback;
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith(ROUTE)) {
                int dc;
                try {
                    dc = Integer.parseInt(line.substring(ROUTE.length()));
                } catch (NumberFormatException invalid) {
                    throw new IOException("Некорректная секция TG WS Proxy", invalid);
                }
                if (dc == 0 || dc <= -10000 || dc >= 10000 || routes.containsKey(dc)) {
                    throw new IOException("Некорректный номер секции TG WS Proxy: " + dc);
                }
                current = new ArrayList<>();
                routes.put(dc, current);
            } else if (!line.trim().isEmpty() && !line.startsWith("#")) {
                current.add(line);
            }
        }
        return new TgRouteProfile(fallback, routes);
    }

    String serialize() {
        StringBuilder result = new StringBuilder(HEADER).append('\n');
        fallback.forEach(line -> result.append(line).append('\n'));
        rules.forEach((dc, lines) -> {
            result.append(ROUTE).append(dc).append('\n');
            lines.forEach(line -> result.append(line).append('\n'));
        });
        return result.toString();
    }

    Running start(Context context) throws IOException, InterruptedException {
        Running running = new Running();
        boolean ready = false;
        try {
            running.fallback = running.port(context, fallback);
            for (Map.Entry<Integer, List<String>> route : rules.entrySet()) {
                running.ports.put(route.getKey(), running.port(context, route.getValue()));
            }
            ready = true;
            return running;
        } finally {
            if (!ready) {
                running.close();
            }
        }
    }

    static final class Running implements AutoCloseable {
        final Map<List<String>, ConfigTester.Engine> engines = new LinkedHashMap<>();
        final Map<Integer, Integer> ports = new LinkedHashMap<>();
        int fallback;

        private int port(Context context, List<String> rules) throws IOException, InterruptedException {
            if (rules.isEmpty()) {
                return 0;
            }
            ConfigTester.Engine engine = engines.get(rules);
            if (engine == null) {
                engine = ConfigTester.Engine.start(context, Data.vpnArgs(context, rules, 0, false, false), 0);
                if (engine == null) {
                    throw new IOException(context.getString(R.string.tg_profile_engine_failed));
                }
                engines.put(rules, engine);
            }
            return engine.port;
        }

        @Override
        public void close() throws InterruptedException {
            for (ConfigTester.Engine engine : engines.values()) {
                engine.process.destroy();
            }
            for (ConfigTester.Engine engine : engines.values()) {
                engine.process.waitFor();
            }
        }
    }
}
