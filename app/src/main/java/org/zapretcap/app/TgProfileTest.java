package org.zapretcap.app;

import android.content.Context;
import android.net.Network;
import android.util.AtomicFile;

import org.zapretcap.tgproxy.MtprotoProbe;
import org.zapretcap.tgproxy.ProxyConfig;
import org.zapretcap.tgproxy.ProxyLog;
import org.zapretcap.tgproxy.TgWsProxy;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

final class TgProfileTest {
    static final class Match {
        final String name;
        final String generatedRules;
        final String checks;

        Match(String name, String generatedRules, String checks) {
            this.name = name;
            this.generatedRules = generatedRules;
            this.checks = checks;
        }
    }

    private final Context context;
    private final ProxyConfig config;
    private final MtprotoProbe probe = new MtprotoProbe();
    private final Consumer<String> progress;
    private final String kind;
    private final List<Integer> routes = new ArrayList<>();
    private final Map<Integer, List<String>> accepted = new LinkedHashMap<>();
    private List<String> fallback = Collections.emptyList();
    private AtomicFile draft;
    private final Network network;
    private final String probeSecret = ProxyConfig.randomSecret();
    private final byte[] secret;
    private long attempts;
    private boolean enginePrepared;

    TgProfileTest(Context context, ProxyConfig config, Consumer<String> progress) {
        this.context = context.getApplicationContext();
        this.config = config;
        this.progress = progress;
        this.kind = NetKind.current(context);
        this.network = NetKind.physical(context);
        List<Integer> dcs = new ArrayList<>(config.dcRedirects.keySet());
        dcs.removeIf(dc -> dc <= 0 || dc >= 10000);
        if (dcs.isEmpty()) {
            dcs.addAll(ProxyConfig.defaultDcRedirects().keySet());
        }
        routes.addAll(dcs);
        for (int dc : dcs) {
            routes.add(-dc);
        }
        secret = ProxyConfig.fromHex(probeSecret);
    }

    Match search(String selected, List<String> profiles) throws IOException, InterruptedException {
        draft = new AtomicFile(File.createTempFile("tgws-", ".vpn", context.getCacheDir()));
        try {
            Set<String> presets = new LinkedHashSet<>();
            presets.add(selected);
            presets.add(TgEngine.DIRECT);
            presets.addAll(profiles);
            for (String name : presets) {
                requireActive();
                if (!name.isEmpty()) {
                    prepareEngine();
                }
                TgRouteProfile candidate;
                try {
                    candidate = TgRouteProfile.load(context, kind, name);
                } catch (IOException error) {
                    ProxyLog.w("Проверка профиля Telegram · " + label(name) + " · " + error.getClass().getSimpleName());
                    continue;
                }
                if (name.equals(selected)) {
                    fallback = candidate.fallback;
                }
                Match match = tryCandidate(name, candidate, name.equals(selected));
                if (match != null) {
                    return match;
                }
            }

            prepareEngine();
            VpnStrategySearch search = VpnStrategySearch.actions(BypassSettings.fakeTtl(context, kind));
            while (search.hasNext()) {
                requireActive();
                Match match = tryCandidate(null, TgRouteProfile.all(Collections.singletonList(search.next())), false);
                if (match != null) {
                    return match;
                }
            }
            return null;
        } finally {
            draft.delete();
        }
    }

    private Match tryCandidate(String name, TgRouteProfile candidate, boolean initial)
            throws IOException, InterruptedException {
        List<Integer> pending = new ArrayList<>(routes);
        pending.removeAll(accepted.keySet());
        attempts++;
        Map<Integer, String> checks = check(candidate, pending, label(name), false);
        if (accepted.size() != routes.size()) {
            return null;
        }
        if (initial) {
            return new Match(name, null, String.join("\n", checks.values()));
        }
        TgRouteProfile assembled;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(draft.openRead(), StandardCharsets.UTF_8))) {
            assembled = TgRouteProfile.readDraft(reader);
        }
        checks = check(assembled, routes, context.getString(R.string.tg_profile_final), true);
        if (accepted.size() != routes.size()) {
            return null;
        }
        return new Match(null, assembled.serialize(), String.join("\n", checks.values()));
    }

    private Map<Integer, String> check(TgRouteProfile profile, List<Integer> tested, String label, boolean finalCheck)
            throws IOException, InterruptedException {
        Map<Integer, String> results = new LinkedHashMap<>();
        showProgress(label, results, "");
        ProxyLog.i("Проверка профиля Telegram · " + attempts + " · " + label);
        Map<Integer, List<String>> rules = new LinkedHashMap<>();
        for (int dc : tested) {
            rules.put(dc, profile.forRoute(dc));
        }
        // При контрольном прогоне запускаем тот же набор движков, который получит служба.
        TgRouteProfile runtime = finalCheck ? profile : new TgRouteProfile(Collections.emptyList(), rules);
        try (TgRouteProfile.Running engine = runtime.start(context)) {
            TgWsProxy proxy = new TgWsProxy(config.forProfileTest(engine.fallback, engine.ports, probeSecret));
            try {
                requireActive();
                proxy.start();
                for (int dc : tested) {
                    requireActive();
                    String route = context.getString(dc < 0 ? R.string.tg_profile_media : R.string.tg_profile_main);
                    int number = Math.abs(dc);
                    showProgress(label, results, context.getString(R.string.tg_profile_routes, number, route,
                            context.getString(R.string.tg_profile_waiting)));
                    String result;
                    try {
                        probe.check(proxy.localPort(), secret, dc);
                        result = context.getString(R.string.tg_profile_ok);
                    } catch (IOException failure) {
                        requireActive();
                        if (finalCheck) {
                            accepted.remove(dc);
                            writeDraft();
                        }
                        result = error(failure);
                        record(results, dc, label, number, route, result);
                        continue;
                    }
                    requireActive();
                    if (!finalCheck) {
                        accepted.put(dc, profile.forRoute(dc));
                        writeDraft();
                    }
                    record(results, dc, label, number, route, result);
                }
                requireActive();
                return results;
            } finally {
                proxy.stop();
            }
        }
    }

    private void record(Map<Integer, String> results, int dc, String label, int number, String route, String result) {
        String line = context.getString(R.string.tg_profile_routes, number, route, result);
        results.put(dc, line);
        ProxyLog.i("Проверка профиля Telegram · " + label + " · " + line);
    }

    private void showProgress(String label, Map<Integer, String> results, String running) {
        List<String> lines = new ArrayList<>();
        lines.add(context.getString(R.string.tg_profile_count, accepted.size(), routes.size()));
        lines.addAll(results.values());
        lines.add(running);
        progress.accept(context.getString(R.string.tg_profile_attempt, attempts, label, String.join("\n", lines)));
    }

    private TgRouteProfile assembled() {
        return new TgRouteProfile(fallback, accepted);
    }

    private void writeDraft() throws IOException {
        FileOutputStream output = draft.startWrite();
        try {
            output.write(assembled().serialize().getBytes(StandardCharsets.UTF_8));
            draft.finishWrite(output);
        } catch (IOException failure) {
            draft.failWrite(output);
            throw failure;
        }
    }

    private void prepareEngine() throws IOException {
        if (!enginePrepared) {
            Data.extract(context);
            Data.applyLists(context);
            enginePrepared = true;
        }
    }

    void cancel() {
        probe.close();
    }

    private String error(IOException failure) {
        if (failure instanceof SocketTimeoutException) {
            return context.getString(R.string.tg_profile_timeout);
        }
        if (failure instanceof EOFException) {
            return context.getString(R.string.tg_profile_closed);
        }
        return failure.getLocalizedMessage() == null ? failure.getClass().getSimpleName() : failure.getLocalizedMessage();
    }

    private void requireActive() throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
        if (network == null || !Objects.equals(network, NetKind.physical(context))) {
            throw new IOException(context.getString(R.string.test_network_changed));
        }
    }

    private String label(String name) {
        return name == null ? context.getString(R.string.tg_profile_generated) : TgProxySettings.strategyLabel(context, name);
    }
}
