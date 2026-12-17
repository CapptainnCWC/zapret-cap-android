package org.zapretcap.app;

import android.content.Context;
import android.net.Network;
import android.net.ConnectivityManager;
import android.os.SystemClock;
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
import java.net.BindException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

final class TgProfileTest {
    private static final int CANDIDATES_AT_ONCE = 2;
    private static final int PROBES_AT_ONCE = 8;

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
    private volatile boolean cancelled;
    private final Consumer<String> progress;
    private String kind;
    private final List<Integer> routes = new ArrayList<>();
    private final Map<Integer, List<String>> accepted = new LinkedHashMap<>();
    private AtomicFile draft;
    private Network network;
    private final String probeSecret = ProxyConfig.randomSecret();
    private final byte[] secret;
    private long attempts;
    private boolean enginePrepared;

    TgProfileTest(Context context, ProxyConfig config, Consumer<String> progress) {
        this.context = context.getApplicationContext();
        this.config = config;
        this.progress = progress;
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
        network = awaitNetwork(true);
        kind = NetKind.of(context.getSystemService(ConnectivityManager.class).getNetworkCapabilities(network));
        draft = new AtomicFile(File.createTempFile("tgws-", ".vpn", context.getCacheDir()));
        ExecutorService executor = Executors.newFixedThreadPool(PROBES_AT_ONCE);
        try {
            Candidate initial = loadCandidate(selected);
            if (initial != null) {
                check(Collections.singletonList(initial), routes, executor, false);
                if (accepted.size() == routes.size()) {
                    return new Match(selected, null, String.join("\n", initial.results.values()));
                }
            }

            Set<String> presets = new LinkedHashSet<>();
            presets.add(TgEngine.DIRECT);
            presets.addAll(profiles);
            presets.remove(selected);
            List<Candidate> batch = new ArrayList<>();
            for (String name : presets) {
                Candidate candidate = loadCandidate(name);
                if (candidate != null) {
                    batch.add(candidate);
                }
                if (batch.size() == CANDIDATES_AT_ONCE) {
                    Match match = tryBatch(batch, executor);
                    if (match != null) {
                        return match;
                    }
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                Match match = tryBatch(batch, executor);
                if (match != null) {
                    return match;
                }
                batch.clear();
            }

            prepareEngine();
            VpnStrategySearch search = VpnStrategySearch.actions(BypassSettings.fakeTtl(context, kind));
            while (search.hasNext()) {
                requireActive();
                while (batch.size() < CANDIDATES_AT_ONCE && search.hasNext()) {
                    TgRouteProfile profile = TgRouteProfile.all(Collections.singletonList(search.next()));
                    batch.add(new Candidate(context.getString(R.string.tg_profile_generated), profile));
                }
                Match match = tryBatch(batch, executor);
                if (match != null) {
                    return match;
                }
                batch.clear();
            }
            return null;
        } finally {
            executor.shutdownNow();
            draft.delete();
        }
    }

    private Candidate loadCandidate(String name) throws IOException, InterruptedException {
        requireActive();
        if (!name.isEmpty()) {
            prepareEngine();
        }
        String label = TgProxySettings.strategyLabel(context, name);
        try {
            return new Candidate(label, TgRouteProfile.load(context, kind, name));
        } catch (IOException error) {
            ProxyLog.w("Проверка профиля Telegram · " + label + " · " + error.getClass().getSimpleName());
            return null;
        }
    }

    private Match tryBatch(List<Candidate> batch, ExecutorService executor) throws IOException, InterruptedException {
        List<Integer> pending = new ArrayList<>(routes);
        pending.removeAll(accepted.keySet());
        check(batch, pending, executor, false);
        if (accepted.size() != routes.size()) {
            return null;
        }
        TgRouteProfile assembled;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(draft.openRead(), StandardCharsets.UTF_8))) {
            assembled = TgRouteProfile.readDraft(reader);
        }
        Candidate finalCandidate = new Candidate(context.getString(R.string.tg_profile_final), assembled);
        check(Collections.singletonList(finalCandidate), routes, executor, true);
        if (accepted.size() != routes.size()) {
            return null;
        }
        return new Match(null, assembled.serialize(), String.join("\n", finalCandidate.results.values()));
    }

    private void check(List<Candidate> batch, List<Integer> tested, ExecutorService executor, boolean finalCheck)
            throws IOException, InterruptedException {
        CompletionService<ProbeResult> completed = new ExecutorCompletionService<>(executor);
        List<Future<ProbeResult>> futures = new ArrayList<>();
        List<CandidateRun> runs = new ArrayList<>();
        IOException launchFailure = null;
        try {
            for (Candidate candidate : batch) {
                requireActive();
                candidate.number = ++attempts;
                for (int dc : tested) {
                    candidate.results.put(dc, routeLine(dc, context.getString(R.string.tg_profile_waiting)));
                }
                showProgress(batch);
                CandidateRun run;
                try {
                    run = new CandidateRun(candidate, tested, finalCheck);
                } catch (IOException failure) {
                    launchFailure = failure;
                    for (int dc : tested) {
                        record(candidate, dc, error(failure));
                    }
                    continue;
                }
                runs.add(run);
                for (int dc : tested) {
                    futures.add(completed.submit(() -> run.check(dc)));
                }
            }
            if (runs.isEmpty() && launchFailure != null) {
                if (launchFailure instanceof BindException) {
                    throw new IOException(error(launchFailure), launchFailure);
                }
                throw launchFailure;
            }
            for (int remaining = futures.size(); remaining > 0; remaining--) {
                requireActive();
                ProbeResult outcome;
                try {
                    outcome = completed.take().get();
                } catch (ExecutionException failure) {
                    throw new IOException(failure.getCause());
                }
                requireActive();
                int dc = outcome.dc;
                Candidate candidate = outcome.candidate;
                if (outcome.failure == null) {
                    if (!finalCheck && !accepted.containsKey(dc)) {
                        accepted.put(dc, candidate.profile.forRoute(dc));
                        writeDraft();
                    }
                    record(candidate, dc, context.getString(R.string.tg_profile_ok));
                } else {
                    if (finalCheck) {
                        accepted.remove(dc);
                        writeDraft();
                    }
                    record(candidate, dc, error(outcome.failure));
                }
                showProgress(batch);
                if (!finalCheck && accepted.size() == routes.size()) {
                    break;
                }
            }
        } finally {
            for (Future<ProbeResult> future : futures) {
                future.cancel(true);
            }
            for (CandidateRun run : runs) {
                run.probe.close();
            }
            boolean interrupted = false;
            for (CandidateRun run : runs) {
                try {
                    run.close();
                } catch (InterruptedException failure) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                throw new InterruptedException();
            }
        }
    }

    private static final class Candidate {
        final String label;
        final TgRouteProfile profile;
        final Map<Integer, String> results = new LinkedHashMap<>();
        long number;

        Candidate(String label, TgRouteProfile profile) {
            this.label = label;
            this.profile = profile;
        }
    }

    private static final class ProbeResult {
        final Candidate candidate;
        final int dc;
        final IOException failure;

        ProbeResult(Candidate candidate, int dc, IOException failure) {
            this.candidate = candidate;
            this.dc = dc;
            this.failure = failure;
        }
    }

    private final class CandidateRun implements AutoCloseable {
        final Candidate candidate;
        final MtprotoProbe probe = new MtprotoProbe();
        final TgRouteProfile.Running engine;
        final TgWsProxy proxy;

        CandidateRun(Candidate candidate, List<Integer> tested, boolean finalCheck) throws IOException, InterruptedException {
            this.candidate = candidate;
            Map<Integer, List<String>> rules = new LinkedHashMap<>();
            for (int dc : tested) {
                rules.put(dc, candidate.profile.forRoute(dc));
            }
            // Контрольный прогон запускает тот же профиль, что и служба.
            TgRouteProfile runtime = finalCheck ? candidate.profile : new TgRouteProfile(Collections.emptyList(), rules);
            engine = runtime.start(context);
            proxy = new TgWsProxy(config.forProfileTest(engine.fallback, engine.ports, probeSecret));
            boolean ready = false;
            try {
                proxy.start();
                ready = true;
            } finally {
                if (!ready) {
                    close();
                }
            }
        }

        ProbeResult check(int dc) {
            try {
                probe.check(proxy.localPort(), secret, dc);
                return new ProbeResult(candidate, dc, null);
            } catch (IOException failure) {
                return new ProbeResult(candidate, dc, failure);
            }
        }

        @Override
        public void close() throws InterruptedException {
            try {
                proxy.stop();
            } finally {
                engine.close();
            }
        }
    }

    private String routeLine(int dc, String result) {
        String route = context.getString(dc < 0 ? R.string.tg_profile_media : R.string.tg_profile_main);
        return context.getString(R.string.tg_profile_routes, Math.abs(dc), route, result);
    }

    private void record(Candidate candidate, int dc, String result) {
        String line = routeLine(dc, result);
        candidate.results.put(dc, line);
        ProxyLog.i("Проверка профиля Telegram · " + candidate.label + " · " + line);
    }

    private void showProgress(List<Candidate> batch) {
        List<String> lines = new ArrayList<>();
        lines.add(context.getString(R.string.tg_profile_count, accepted.size(), routes.size()));
        for (Candidate candidate : batch) {
            if (candidate.number != 0) {
                lines.add(context.getString(R.string.tg_profile_attempt, candidate.number, candidate.label,
                        String.join("\n", candidate.results.values())));
            }
        }
        progress.accept(String.join("\n\n", lines));
    }

    private TgRouteProfile assembled() {
        return new TgRouteProfile(Collections.emptyList(), accepted);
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
        cancelled = true;
    }

    private String error(IOException failure) {
        if (failure instanceof BindException) {
            return context.getString(R.string.tg_test_port_unavailable);
        }
        if (failure instanceof SocketTimeoutException) {
            return context.getString(R.string.tg_profile_timeout);
        }
        if (failure instanceof EOFException) {
            return context.getString(R.string.tg_profile_closed);
        }
        return failure.getLocalizedMessage() == null ? failure.getClass().getSimpleName() : failure.getLocalizedMessage();
    }

    private void requireActive() throws IOException, InterruptedException {
        awaitNetwork(false);
    }

    private Network awaitNetwork(boolean starting) throws IOException, InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + 2000;
        while (true) {
            if (cancelled || Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }
            Network current = NetKind.physical(context, network);
            if (current != null && (starting || current.equals(network))) {
                return current;
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw new IOException(context.getString(starting ? R.string.tg_test_no_network : R.string.test_network_changed));
            }
            Thread.sleep(200);
        }
    }
}
