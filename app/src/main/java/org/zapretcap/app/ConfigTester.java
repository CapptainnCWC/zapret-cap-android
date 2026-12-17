package org.zapretcap.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Network;
import android.os.SystemClock;

import org.json.JSONArray;
import org.zapretcap.tgproxy.Dialer;
import org.zapretcap.tgproxy.LocalTestListener;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLSocket;

import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Подбор конфига: то же, что тест конфигураций в service.bat. Для каждого конфига запускает отдельный ciadpi
 * и открывает через него те же сайты, что и тест Windows-версии. Разрешение на VPN не нужно, и работающему
 * обходу проверка не мешает: само приложение исключено из VPN, а у каждого ciadpi свой порт.
 */
final class ConfigTester {
    /**
     * Сайты, которые обход должен открыть, и те, которые он не должен сломать. Поисковики и их ресурсы часто
     * работают и без обхода, а фейк с малым TTL доходит до их близких серверов и ломает соединение. Конфиг,
     * который открыл YouTube ценой поиска, не должен выигрывать.
     */
    private static final List<String> YOUTUBE_DOMAINS = Arrays.asList("youtube.com", "youtu.be", "ytimg.com",
            "googlevideo.com", "youtube-nocookie.com", "youtube.googleapis.com", "youtubei.googleapis.com",
            "youtubeembeddedplayer.googleapis.com");
    private static final String YOUTUBE_HOST = "www.youtube.com";
    private static final String MUSIC_HOST = "music.youtube.com";
    private static final List<String> DISCORD_TCP_TARGETS = Arrays.asList(
            "discord.com", "gateway.discord.gg", "cdn.discordapp.com", "updates.discord.com");
    private static final int DISCORD_TCP_MINIMUM = 3;
    private static final String DISCORD_GIF_URL = "https://cdn.discordapp.com/emojis/1575632775338262688.gif";
    private static final int DISCORD_GIF_MIN_BYTES = 200 * 1024;
    private static final int DISCORD_GIF_MAX_BYTES = 512 * 1024;
    /** Два последовательных прогона уже собранного профиля. */
    private static final int RECHECK_TIMES = 2;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 5000;
    /**
     * Сколько читать ответ. DPI часто пропускает рукопожатие и первые 16-20 КБ, а затем останавливает соединение.
     * Ради этого и читаем больше: страница, застывшая на середине, считается ошибкой.
     */
    private static final int READ_LIMIT = 64 * 1024;
    private static final int GENERATED_WORKERS = 2;

    static final class Result {
        final String name;
        final int ttl;
        final int ok;
        final long millis;
        /** Замирание на 16-20 КБ. Null, пока не проверено. */
        final FreezeTest.Score freeze;
        /** Загрузка видео через yt-dlp. Null, если не проверялась. */
        final VideoTest.Score video;

        Result(String name, int ttl, int ok, long millis) {
            this(name, ttl, ok, millis, null, null);
        }

        Result(String name, int ttl, int ok, long millis, FreezeTest.Score freeze) {
            this(name, ttl, ok, millis, freeze, null);
        }

        Result(String name, int ttl, int ok, long millis, FreezeTest.Score freeze, VideoTest.Score video) {
            this.name = name;
            this.ttl = ttl;
            this.ok = ok;
            this.millis = millis;
            this.freeze = freeze;
            this.video = video;
        }

        int frozenPermille() {
            return freeze == null ? 1001 : freeze.frozenPermille();
        }
    }

    private static ConfigTester current;

    static final class Selection {
        final boolean youtube;
        final boolean music;
        final boolean discord;
        final boolean freeze;
        final List<String> websites;

        Selection(boolean youtube, boolean music, boolean discord, boolean freeze, List<String> websites) {
            this.youtube = youtube;
            this.music = music;
            this.discord = discord;
            this.freeze = freeze;
            this.websites = new ArrayList<>(websites);
        }
    }

    private final Context context;
    private final String kind;
    private final Network network;
    private final Selection selection;
    /** Какая именно сеть: итоги и TTL запоминаются для неё, а для Wi-Fi ещё и как общие для новых сетей. */
    private final List<String> scopes;
    private final List<String> targets = new ArrayList<>();
    private final List<Result> results = new ArrayList<>();
    private final Map<String, InetAddress> addresses = new LinkedHashMap<>();
    private final List<String> unresolved = new ArrayList<>();
    private final List<String> udpFakes = new ArrayList<>();
    private String generatedName;
    private String draftProfile;
    private Result draftResult;
    private List<String> baseProfile;
    private List<Point> selectedPoints = Collections.emptyList();
    private List<Point> partialPoints;
    private List<String> partialProfile;
    private Point partialYoutubeRetry;
    private final CountDownLatch partialChoice = new CountDownLatch(1);
    private boolean acceptingPartial = true;
    private boolean verifyPartial;
    private String partialVerificationMessage;
    private volatile boolean awaitingFreezeChoice;
    private boolean continueFreezeSearch;
    private final DnsForwarder dns = new DnsForwarder();
    /** Порт DNS подбора для движков: по нему ciadpi разрешает имена, которые присылает yt-dlp. */
    private int dnsPort;
    private volatile boolean cancelled;
    private volatile boolean saveAndSkip;
    private volatile boolean checkingPartial;
    private volatile boolean finished;
    private volatile boolean shown;
    private volatile String progress = "";
    private volatile String error;
    private volatile Result baseline;
    private FreezeTest freezeTest;
    /** Тест загрузки видео. Null, если yt-dlp на этом телефоне нет. */
    private volatile YoutubePlaybackRequest playback;
    private boolean finalYoutubePlaybackConfirmed;
    private boolean finalYoutubePlaybackSkipped;
    private Point rejectedYoutube;
    private BuilderLog log;

    private ConfigTester(Context context, Selection selection) {
        this.context = context.getApplicationContext();
        this.selection = selection;
        if (selection.discord) {
            targets.addAll(DISCORD_TCP_TARGETS);
        }
        targets.addAll(selection.websites);
        network = NetKind.physical(context);
        kind = NetKind.current(context);
        scopes = NetKind.scopes(context, kind);
    }

    /** Запускает проверку, а если она уже идёт, возвращает её. */
    static synchronized ConfigTester start(Context context, Selection selection) {
        if (current == null || current.finished) {
            current = new ConfigTester(context, selection);
            Thread thread = new Thread(current::run, "config-tester");
            thread.setDaemon(true);
            thread.start();
        }
        return current;
    }

    /** Проверка, результат которой ещё не показан: экран могли закрыть, пока она шла. */
    static synchronized ConfigTester pending() {
        return current != null && !current.shown ? current : null;
    }

    synchronized void cancel() {
        if (saveAndSkip && !checkingPartial) {
            return;
        }
        cancelled = true;
        notifyAll();
        YoutubePlaybackRequest request = playback;
        if (request != null) {
            request.finish("cancelled");
        }
    }

    static synchronized YoutubePlaybackRequest playbackRequest() {
        return current == null ? null : current.playback;
    }

    boolean cancelled() {
        return cancelled;
    }

    private boolean stopping() {
        return cancelled || (saveAndSkip && !checkingPartial);
    }

    boolean partial() {
        return saveAndSkip;
    }

    boolean awaitingPartialChoice() {
        return saveAndSkip && partialChoice.getCount() != 0;
    }

    boolean checkingPartial() {
        return checkingPartial;
    }

    String partialVerificationMessage() {
        return partialVerificationMessage;
    }

    boolean checksYoutube() {
        return selection.youtube;
    }

    boolean awaitingFreezeChoice() {
        return awaitingFreezeChoice;
    }

    boolean skippedFreeze() {
        return selectedPoints.stream().anyMatch(point -> point.kind == Kind.FREEZE && point.skipped);
    }

    synchronized void chooseFreezeSearch(boolean continueSearch) {
        if (awaitingFreezeChoice) {
            continueFreezeSearch = continueSearch;
            awaitingFreezeChoice = false;
            notifyAll();
        }
    }

    synchronized boolean canSaveAndSkip() {
        if (!acceptingPartial || cancelled || saveAndSkip) {
            return false;
        }
        boolean accepted = false;
        boolean pending = false;
        for (Point point : selectedPoints) {
            if (point.rules != null) {
                accepted = true;
            } else if (!point.skipped) {
                pending = true;
            }
        }
        return accepted && pending;
    }

    synchronized void requestSaveAndSkip() {
        if (!canSaveAndSkip()) {
            return;
        }
        partialPoints = new ArrayList<>();
        for (Point point : selectedPoints) {
            if (point.rules != null) {
                partialPoints.add(point);
            }
        }
        partialProfile = assembled(baseProfile, partialPoints);
        saveAndSkip = true;
        notifyAll();
    }

    synchronized void choosePartialVerification(boolean verify) {
        if (awaitingPartialChoice()) {
            verifyPartial = verify;
            partialChoice.countDown();
        }
    }

    boolean finished() {
        return finished;
    }

    void markShown() {
        shown = true;
    }

    String progress() {
        return saveAndSkip && !checkingPartial ? context.getString(R.string.test_progress_saving_partial) : progress;
    }

    String error() {
        return error;
    }

    Result baseline() {
        return baseline;
    }

    int total() {
        return targets.size();
    }

    /** Сколько адресов хостингов в проверке фризов. */
    int freezeTargets() {
        return freezeTest == null ? 0 : freezeTest.targets();
    }

    /** Сколько запросов проверки фризов в одном прогоне. */
    int freezeTotal() {
        return freezeTest == null ? 0 : freezeTest.probesPerRun();
    }

    /** Для какой сети подобран конфиг: пока шла проверка, телефон мог перейти на другую. */
    String kind() {
        return kind;
    }

    /** От лучшего к худшему. Читать только после завершения. */
    List<Result> results() {
        return results;
    }

    private void run() {
        log = new BuilderLog(context);
        log.event("run_start", null, "network", kind, "workers", GENERATED_WORKERS);
        try {
            test();
        } catch (IOException | RuntimeException e) {
            if (!saveAndSkip) {
                error = String.valueOf(e.getMessage());
                log.event("run_error", null, "error", BuilderLog.error(e));
            }
        } catch (InterruptedException e) {
            cancelled = !saveAndSkip;
        } finally {
            synchronized (this) {
                acceptingPartial = false;
            }
            try {
                if (saveAndSkip) {
                    finishPartial();
                }
            } finally {
                dns.stop();
                log.event("run_end", null, "status", saveAndSkip ? "partial" : cancelled ? "cancelled"
                                : error == null ? "finished" : "error",
                        "ranked_profiles", results.size(), "profile_ready_for_naming", draftProfile != null,
                        "top_ranked", results.isEmpty() ? null : results.get(0).name);
                log.close();
                finished = true;
            }
        }
    }

    private void finishPartial() {
        draftProfile = String.join("\n", partialProfile) + "\n";
        try {
            partialChoice.await();
            if (!verifyPartial) {
                partialVerificationMessage = context.getString(R.string.profile_partial_hint);
                log.event("partial_verification", null, "status", "skipped");
                return;
            }
            checkingPartial = true;
            List<Point> failed = new ArrayList<>();
            runFinal(partialPoints, partialProfile, "partial", failed);
            retryPartialYoutube(failed);
            if (cancelled) {
                reportPartialInterrupted();
            } else if (failed.isEmpty()) {
                partialVerificationMessage = context.getString(finalYoutubePlaybackSkipped
                        ? R.string.profile_partial_youtube_skipped : R.string.profile_partial_verified);
                log.event("partial_verification", null, "status", "passed");
            } else {
                List<String> names = new ArrayList<>();
                for (Point point : failed) {
                    names.add(point.name);
                }
                partialVerificationMessage = context.getString(R.string.profile_partial_failed, String.join(", ", names));
                log.event("partial_verification", null, "status", "failed", "points", new JSONArray(names));
            }
        } catch (IOException | RuntimeException e) {
            partialVerificationMessage = context.getString(R.string.profile_partial_failed, e.getMessage());
            log.event("partial_verification", null, "status", "error", "error", BuilderLog.error(e));
        } catch (InterruptedException e) {
            reportPartialInterrupted();
        } finally {
            partialYoutubeRetry = null;
            checkingPartial = false;
            cancelled = false;
        }
    }

    private void retryPartialYoutube(List<Point> failed) throws IOException, InterruptedException {
        int ttl = BypassSettings.fakeTtl(context, kind);
        int retry = 0;
        while (rejectedYoutube != null && !stopping()) {
            Point point = rejectedYoutube;
            partialYoutubeRetry = point;
            rejectPiece(point);
            partialProfile = assembled(baseProfile, partialPoints);
            draftProfile = String.join("\n", partialProfile) + "\n";
            if (!findPiece(point, partialProfile, ttl, false)
                    && !findPiece(point, partialProfile, ttl, true)) {
                return;
            }
            partialProfile = assembled(baseProfile, partialPoints);
            draftProfile = String.join("\n", partialProfile) + "\n";
            failed.clear();
            runFinal(partialPoints, partialProfile, "partial/retry/" + ++retry, failed);
        }
    }

    private void reportPartialInterrupted() {
        partialVerificationMessage = context.getString(R.string.profile_partial_interrupted);
        log.event("partial_verification", null, "status", "cancelled");
    }

    private enum Kind { TCP, DISCORD, UDP, FREEZE }

    private static final class Point {
        final String name;
        final Kind kind;
        final List<String> targets;
        final List<String> hosts;
        final Map<List<String>, String> presets = new LinkedHashMap<>();
        final Set<List<String>> triedPresets = new HashSet<>();
        Iterator<String> generated;
        long attempts;
        long udpIndex;
        boolean skipped;
        List<String> rules;
        String source;

        Point(String name, Kind kind, List<String> targets, List<String> hosts) {
            this.name = name;
            this.kind = kind;
            this.targets = targets;
            this.hosts = hosts;
        }
    }

    private static final class PointResult {
        final boolean ok;
        final Result result;
        PointResult(boolean ok, Result result) {
            this.ok = ok;
            this.result = result;
        }
    }

    private void test() throws IOException, InterruptedException {
        Data.extract(context);
        Data.applyLists(context);
        log.event("stage", null, "stage", "resolve_sites", "targets", targets.size());
        resolveTargets();
        if (selection.youtube) {
            addresses.put(YOUTUBE_HOST, resolve(YOUTUBE_HOST));
        }
        if (selection.music) {
            addresses.put(MUSIC_HOST, resolve(MUSIC_HOST));
        }
        requireSameNetwork();
        if (!unresolved.isEmpty()) {
            throw new IOException(context.getString(R.string.test_dns_unresolved, String.join(", ", unresolved)));
        }

        if (selection.freeze) {
            progress = context.getString(R.string.test_progress_freeze_targets);
            freezeTest = new FreezeTest(context, this::resolve, NetKind.CELL.equals(kind));
            if (freezeTest.probesPerRun() == 0) {
                throw new IOException(context.getString(R.string.test_freeze_unavailable));
            }
            log.event("freeze_suite", null, "targets", freezeTargets(), "probes", freezeTotal());
        }
        dnsPort = dns.start();

        String active = Data.strategyFor(context, kind);
        List<String> base = rulesWithSavedTtl(Data.YOUTUBE_UDP_PROFILE.equals(active) ? "vpn combo" : active);
        List<String> google = UserLists.load(context, UserLists.Kind.GOOGLE);
        List<String> general = UserLists.load(context, UserLists.Kind.GENERAL);
        List<Point> points = points();
        synchronized (this) {
            baseProfile = base;
            selectedPoints = points;
        }
        if (selection.youtube || selection.music) {
            for (String file : context.getAssets().list("fake")) {
                if (file.startsWith("quic_initial_") && file.endsWith(".bin")) {
                    udpFakes.add(file);
                }
            }
            Collections.sort(udpFakes);
        }
        int manualTtl = BypassSettings.fakeTtl(context, kind);
        List<String> names = Data.strategies(context);
        names.remove(active);
        names.add(0, active);
        for (String name : names) {
            List<String> profile = rulesWithSavedTtl(name);
            for (Point point : points) {
                point.presets.putIfAbsent(extract(point, profile, google, general), name);
            }
        }

        log.event("stage", null, "stage", "baseline");
        progress = context.getString(R.string.test_progress_direct);
        baseline = runProfile(points, Collections.emptyList(), "baseline", null);
        if (stopping()) {
            return;
        }
        logResult("baseline", baseline);
        if (!Data.YOUTUBE_UDP_PROFILE.equals(active)
                && points.stream().allMatch(point -> point.kind == Kind.UDP || point.rules != null)) {
            List<Point> failing = new ArrayList<>();
            Result existing = runFinal(points, base, "active", failing);
            if (stopping()) {
                return;
            }
            if (failing.isEmpty()) {
                results.add(new Result(active, 0, existing.ok, existing.millis, existing.freeze, existing.video));
                return;
            }
            if (rejectedYoutube != null) {
                rejectedYoutube.triedPresets.add(VpnProfileParts.udp443(base));
            }
        }

        log.event("stage", null, "stage", "presets", "profiles", names.size(), "points", points.size());
        progress = context.getString(R.string.test_progress_pieces);
        findPresets(points, assembled(base, points), manualTtl);
        int cycle = 0;
        List<Point> pending = missing(points);
        while (!stopping()) {
            for (Point point : pending) {
                if (point.rules != null || point.skipped) {
                    continue;
                }
                if (point.kind == Kind.FREEZE && !confirmFreezeSearch(point)) {
                    continue;
                }
                if (!findPiece(point, assembled(base, points), manualTtl, true) && !stopping()) {
                    throw new IOException(context.getString(R.string.test_piece_unavailable, point.name));
                }
            }
            if (stopping()) {
                return;
            }
            if (points.stream().allMatch(point -> point.skipped)) {
                cancelled = true;
                return;
            }
            List<String> profile = assembled(base, points);
            List<Point> failed = new ArrayList<>();
            Result integrated = runFinal(points, profile, "combined/" + ++cycle, failed);
            if (stopping()) {
                return;
            }
            if (failed.isEmpty()) {
                requireSameNetwork();
                draftProfile = String.join("\n", profile) + "\n";
                draftResult = integrated;
                log.event("generated_verified", null, "youtube_playback_confirmed", finalYoutubePlaybackConfirmed);
                return;
            }
            pending = failed;
            synchronized (this) {
                for (Point point : pending) {
                    rejectPiece(point);
                }
            }
            // Подбираем заново только пункты, провалившие общий прогон.
            findPresets(pending, assembled(base, points), manualTtl);
        }
    }

    private void rejectPiece(Point point) {
        log.event("component_rejected", point.name, "source", point.source,
                "reason", point == rejectedYoutube ? "youtube_user_rejected" : "integrated_regression");
        point.rules = null;
        point.source = null;
    }

    private List<Point> points() {
        List<Point> points = new ArrayList<>();

        List<String> discord = Arrays.asList("discord.com", "discord.gg", "discordapp.com", "discordapp.net");
        List<String> discordTargets = new ArrayList<>();
        for (String target : targets) {
            String host = hostOf(target);
            if (VpnProfileParts.inList(host, YOUTUBE_DOMAINS)) {
                continue;
            } else if (selection.discord && VpnProfileParts.inList(host, discord)) {
                discordTargets.add(target);
            } else {
                points.add(new Point(target, Kind.TCP, Collections.singletonList(target), Collections.singletonList(host)));
            }
        }
        if (selection.discord) {
            points.add(0, new Point("Discord TCP", Kind.DISCORD, discordTargets, discord));
        }
        if (selection.youtube || selection.music) {
            List<String> hosts = new ArrayList<>();
            if (selection.youtube) {
                hosts.add(YOUTUBE_HOST);
            }
            if (selection.music) {
                hosts.add(MUSIC_HOST);
            }
            String label = selection.youtube ? "YouTube UDP/443" : "YouTube Music UDP/443";
            if (selection.youtube && selection.music) {
                label = "YouTube и YouTube Music UDP/443";
            }
            points.add(0, new Point(label, Kind.UDP, Collections.emptyList(), hosts));
        }
        if (selection.freeze) {
            points.add(new Point("16–20 КБ", Kind.FREEZE, Collections.emptyList(), freezeTest.hosts()));
        }
        return points;
    }

    private List<String> rulesWithSavedTtl(String name) throws IOException {
        List<String> rules = Data.vpnRules(context, name);
        SharedPreferences prefs = BypassVpnService.prefs(context);
        for (String scope : scopes) {
            int ttl = prefs.getInt(Data.ttlKey(scope, name), 0);
            if (ttl > 0) {
                for (int i = 0; i < rules.size(); i++) {
                    String rule = rules.get(i);
                    if (!rule.startsWith("-K u ") && rule.contains(" -f ")) {
                        rules.set(i, rule.replaceAll("(?<= -t )8(?=\\s|$)", Integer.toString(ttl)));
                    }
                }
                break;
            }
        }
        return rules;
    }

    private static List<String> extract(Point point, List<String> profile, List<String> google, List<String> general) {
        switch (point.kind) {
            case UDP:
                return VpnProfileParts.udp443(profile);
            case FREEZE:
                return VpnProfileParts.freeze(profile, point.hosts);
            default:
                return VpnProfileParts.tcp(profile, point.hosts, google, general);
        }
    }

    private static List<String> plainPiece(Point point) {
        return point.kind == Kind.UDP ? VpnProfileParts.udp443(Collections.emptyList())
                : VpnProfileParts.generatedTcp(point.hosts, "");
    }

    private static List<Point> missing(List<Point> points) {
        List<Point> pending = new ArrayList<>();
        for (Point point : points) {
            if (point.rules == null && !point.skipped) {
                pending.add(point);
            }
        }
        return pending;
    }

    private static List<String> assembled(List<String> base, List<Point> points) {
        List<List<String>> parts = new ArrayList<>();
        for (Point point : points) {
            if (point.rules != null) {
                parts.add(point.rules);
            }
        }
        return VpnProfileParts.assemble(base, parts);
    }

    private synchronized boolean confirmFreezeSearch(Point point) throws InterruptedException {
        if (!continueFreezeSearch && !stopping()) {
            log.event("freeze_search_choice", point.name, "attempts", point.attempts);
            awaitingFreezeChoice = true;
            try {
                while (awaitingFreezeChoice && !stopping()) {
                    wait();
                }
            } finally {
                awaitingFreezeChoice = false;
            }
            if (!continueFreezeSearch && !stopping()) {
                point.skipped = true;
                log.event("component_skipped", point.name, "reason", "user_choice");
            }
        }
        return continueFreezeSearch && !stopping();
    }

    private void findPresets(List<Point> points, List<String> base, int ttl) throws IOException, InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(GENERATED_WORKERS);
        List<Future<Boolean>> tasks = new ArrayList<>();
        try {
            for (Point point : missing(points)) {
                tasks.add(pool.submit(() -> findPiece(point, base, ttl, false)));
            }
            for (Future<Boolean> task : tasks) {
                try {
                    task.get();
                } catch (ExecutionException e) {
                    throw new IOException(e.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private boolean findPiece(Point point, List<String> base, int ttl, boolean generated)
            throws IOException, InterruptedException {
        if (!generated) {
            for (Map.Entry<List<String>, String> preset : point.presets.entrySet()) {
                if (stopping()) {
                    return false;
                }
                if (point.triedPresets.add(preset.getKey())
                        && tryPiece(point, base, preset.getKey(), preset.getValue(), ttl, false)) {
                    return true;
                }
            }
            return false;
        }

        if (point.generated == null && point.kind != Kind.UDP) {
            point.generated = VpnStrategySearch.actions(ttl);
        }
        log.event("stage", null, "stage", "generated", "point", point.name);
        while (!stopping()) {
            List<String> piece = nextGenerated(point);
            if (piece == null) {
                return false;
            }
            if (!point.triedPresets.contains(piece) && tryPiece(point, base, piece, "generated", ttl, true)) {
                return true;
            }
        }
        return false;
    }

    private List<String> nextGenerated(Point point) {
        if (point.kind != Kind.UDP) {
            return point.generated.hasNext()
                    ? VpnProfileParts.generatedTcp(point.hosts, point.generated.next()) : null;
        }
        long index = point.udpIndex++;
        int[] repeats = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 16, 24, 32};
        if (index >= (long) repeats.length * udpFakes.size()) {
            return null;
        }
        String fake = udpFakes.get((int) (index % udpFakes.size()));
        return Collections.singletonList("-K u -V 443 -a " + repeats[(int) (index / udpFakes.size())]
                + " -t 64 -l %FAKE%/" + fake);
    }

    private static final String[] HTTPS_CONTROLS = {
            "https://www.google.com/generate_204", "https://cp.cloudflare.com/generate_204"
    };

    private boolean networkControl(String check) {
        for (String url : HTTPS_CONTROLS) {
            javax.net.ssl.HttpsURLConnection connection = null;
            try {
                if (network == null) {
                    break;
                }
                connection = (javax.net.ssl.HttpsURLConnection) network.openConnection(new java.net.URL(url));
                connection.setConnectTimeout(2500);
                connection.setReadTimeout(2500);
                connection.setInstanceFollowRedirects(false);
                if (connection.getResponseCode() == 204) {
                    return true;
                }
            } catch (IOException e) {
                log.detail("control_https_error", check, "host", java.net.URI.create(url).getHost(),
                        "error", BuilderLog.error(e));
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
        log.event("control_https_failed", check);
        return false;
    }

    private void awaitStableNetwork(String check, int retry) throws IOException, InterruptedException {
        requireSameNetwork();
        log.event("network_retry", check, "retry", retry);
        progress = context.getString(R.string.test_network_retry);
        if (retry >= 3) {
            throw new IOException(context.getString(R.string.test_network_unstable));
        }
        for (int i = 0; i < 10 && !stopping(); i++) {
            Thread.sleep(500);
        }
    }

    private boolean tryPiece(Point point, List<String> base, List<String> piece, String source, int ttl,
                             boolean generated) throws IOException, InterruptedException {
        java.util.concurrent.ScheduledExecutorService controls = Executors.newSingleThreadScheduledExecutor();
        try {
            for (int retry = 0; !stopping(); retry++) {
                Object controlLock = new Object();
                boolean[] controlState = new boolean[2]; // stopped, failed
                String check = point.name + "/" + (point.attempts + 1);
                Future<?> control = controls.scheduleWithFixedDelay(() -> {
                    synchronized (controlLock) {
                        if (!controlState[0] && !networkControl(check)) {
                            controlState[1] = true;
                        }
                    }
                }, 0, 4, TimeUnit.SECONDS);
                boolean passed;
                try {
                    passed = tryPieceOnce(point, base, piece, source, ttl, generated);
                } finally {
                    control.cancel(false);
                    synchronized (controlLock) {
                        controlState[0] = true;
                    }
                }
                if (passed || stopping()) {
                    log.event("component_result", point.name + "/" + point.attempts, "passed", passed);
                    return passed;
                }
                boolean healthyNow = networkControl(point.name);
                if (!controlState[1] && healthyNow) {
                    log.event("component_result", point.name + "/" + point.attempts, "passed", false);
                    return false;
                }
                awaitStableNetwork(point.name, retry + 1);
            }
            return false;
        } finally {
            controls.shutdownNow();
        }
    }

    private boolean tryPieceOnce(Point point, List<String> base, List<String> piece, String source, int ttl,
                             boolean generated) throws IOException, InterruptedException {
        requireSameNetwork();
        String check = point.name + "/" + ++point.attempts;
        if (generated) {
            progress = context.getString(R.string.test_progress_piece, point.name, point.attempts);
        }
        log.event("component_start", check, "point", point.name, "source", source, "rules", new JSONArray(piece));
        List<String> trial = VpnProfileParts.assemble(base, Collections.singletonList(piece));
        List<String> args = Data.vpnArgs(context, trial, ttl, ttl > 0, false);
        Engine engine = startEngine(args, check, "component");
        if (engine == null) {
            log.detail("component_probe", check, "passed", false, "reason", "engine_unavailable");
            return false;
        }
        try {
            PointResult result = checkPoint(point, engine.port, check);
            log.detail("component_probe", check, "passed", result.ok);
            return result.ok && acceptPoint(point, piece, source);
        } finally {
            engine.stop();
        }
    }

    private synchronized boolean acceptPoint(Point point, List<String> rules, String source) {
        if (cancelled || (saveAndSkip && point != partialYoutubeRetry)) {
            return false;
        }
        point.rules = rules;
        point.source = source;
        return true;
    }

    private Result runFinal(List<Point> points, List<String> profile, String id, List<Point> failed)
            throws IOException, InterruptedException {
        log.event("stage", null, "stage", "final", "profile", id);
        finalYoutubePlaybackConfirmed = false;
        finalYoutubePlaybackSkipped = false;
        rejectedYoutube = null;
        Result result = null;
        for (int pass = 1; pass <= RECHECK_TIMES && !stopping(); pass++) {
            requireSameNetwork();
            progress = context.getString(R.string.test_progress_combined, pass, RECHECK_TIMES);
            result = runProfile(points, profile, id + "/" + pass, failed);
            if (!failed.isEmpty()) {
                break;
            }
        }
        Point youtube = null;
        for (Point point : points) {
            if (point.kind == Kind.UDP && point.hosts.contains(YOUTUBE_HOST)) {
                youtube = point;
                break;
            }
        }
        if (!stopping() && failed.isEmpty() && youtube != null) {
            String playbackStatus = verifyPlayback(profile, id);
            if ("cancelled".equals(playbackStatus)) {
                cancelled = true;
            } else if (YoutubePlaybackRequest.CONFIRMED.equals(playbackStatus)) {
                finalYoutubePlaybackConfirmed = true;
            } else if (YoutubePlaybackRequest.REJECTED.equals(playbackStatus)) {
                rejectedYoutube = youtube;
                failed.add(youtube);
            } else if (YoutubePlaybackRequest.SKIPPED.equals(playbackStatus)) {
                finalYoutubePlaybackSkipped = true;
            } else if ("player_unavailable".equals(playbackStatus)) {
                throw new IOException(context.getString(R.string.test_youtube_video_unavailable));
            } else {
                throw new IOException(context.getString(R.string.test_youtube_player_failed, playbackStatus));
            }
        }
        return result;
    }

    private String verifyPlayback(List<String> profile, String id) throws IOException, InterruptedException {
        requireSameNetwork();
        YoutubePlaybackRequest.Players players = YoutubePlaybackRequest.findPlayers(context.getPackageManager());
        if (players.vpnPackages().isEmpty()) {
            return "player_unavailable";
        }
        YoutubePlaybackRequest request = new YoutubePlaybackRequest(profile, network, players);
        playback = request;
        progress = context.getString(R.string.test_youtube_player);
        log.event("youtube_player_start", id, "verification", "manual");
        try {
            long deadline = SystemClock.elapsedRealtime() + 40_000;
            while (!request.launched && !request.waitingForLaunchChoice && SystemClock.elapsedRealtime() < deadline
                    && !request.done.await(250, TimeUnit.MILLISECONDS)) {
                // MainActivity launches YouTube once the temporary VPN is ready.
            }
            if (request.status == null) {
                if (!request.launched && !request.waitingForLaunchChoice) {
                    request.finish("player_timeout");
                } else {
                    request.done.await();
                }
            }
            log.event("youtube_player_result", id, "status", request.status, "verification", "manual",
                    "player", request.playerPackage == null ? "" : request.playerPackage);
            return request.status;
        } finally {
            request.finish("cancelled");
            try {
                BypassVpnService service = request.service;
                if (service != null) {
                    service.endPlayback(request);
                    if (!request.restored.await(20, TimeUnit.SECONDS) || request.restoreFailed) {
                        log.event("youtube_player_restore_error", id);
                        throw new IOException(context.getString(R.string.test_youtube_vpn_restore_failed));
                    }
                }
            } finally {
                playback = null;
            }
        }
    }

    private Result runProfile(List<Point> points, List<String> profile, String id, List<Point> failures)
            throws IOException, InterruptedException {
        boolean direct = failures == null;
        int ttl = BypassSettings.fakeTtl(context, kind);
        List<String> args = direct ? Collections.emptyList() : Data.vpnArgs(context, profile, ttl, ttl > 0, false);
        Engine engine = startEngine(args, id, "profile");
        if (engine == null) {
            throw new IOException(context.getString(R.string.test_profile_engine_failed));
        }
        int sites = 0;
        long duration = 0;
        FreezeTest.Score freeze = null;
        VideoTest.Score media = null;
        ExecutorService baselineWorkers = direct ? Executors.newFixedThreadPool(4) : null;
        List<Future<PointResult>> baselineChecks = new ArrayList<>();
        try {
            if (baselineWorkers != null) {
                for (Point point : points) {
                    baselineChecks.add(baselineWorkers.submit(() -> checkPoint(point, engine.port, id + "/" + point.name)));
                }
            }
            for (int i = 0; i < points.size(); i++) {
                Point point = points.get(i);
                if (stopping()) {
                    break;
                }
                if (point.skipped) {
                    continue;
                }
                String check = id + "/" + point.name;
                PointResult measured;
                try {
                    measured = direct ? baselineChecks.get(i).get() : checkPoint(point, engine.port, check);
                } catch (ExecutionException e) {
                    throw new IOException(e.getCause());
                }
                log.event("profile_point", check, "passed", measured.ok, "source", direct ? "direct" : point.source);
                if (direct && measured.ok) {
                    List<String> rules = plainPiece(point);
                    if (point.kind == Kind.UDP) {
                        point.presets.putIfAbsent(rules, "direct");
                    } else if (acceptPoint(point, rules, "direct")) {
                        point.triedPresets.add(rules);
                    }
                } else if (!direct && !measured.ok) {
                    failures.add(point);
                }
                if (measured.result != null) {
                    sites += measured.result.ok;
                    duration += measured.result.millis;
                    if (measured.result.freeze != null) {
                        freeze = measured.result.freeze;
                    }
                    if (measured.result.video != null) {
                        media = measured.result.video;
                    }
                }
            }
            return new Result("", 0, sites, duration, freeze, media);
        } finally {
            if (baselineWorkers != null) {
                baselineWorkers.shutdownNow();
            }
            engine.stop();
        }
    }

    private PointResult checkPoint(Point point, int port, String check) throws InterruptedException {
        if (stopping() || Thread.currentThread().isInterrupted()) {
            return new PointResult(false, null);
        }
        if (point.kind == Kind.UDP) {
            boolean passed = true;
            for (String host : point.hosts) {
                passed &= checkUdp(host, port, check);
            }
            return new PointResult(passed, null);
        }
        if (point.kind == Kind.FREEZE) {
            FreezeTest.Score freeze = checkFreeze(port, check);
            int minimum = baseline == null || baseline.freeze == null ? 1 : Math.max(1, baseline.freeze.ok);
            return new PointResult(freeze.ok >= minimum && freeze.frozen == 0,
                    new Result("", 0, 0, 0, freeze));
        }
        Set<String> reached = new HashSet<>();
        Result sites = measure("", 0, port, check, point.targets, reached);
        log.detail("component_sites", check, "ok", sites.ok, "total", point.targets.size(),
                "duration_ms", sites.millis);
        if (point.kind != Kind.DISCORD) {
            return new PointResult(sites.ok == point.targets.size(), sites);
        }
        int discordOk = 0;
        for (String target : DISCORD_TCP_TARGETS) {
            if (reached.contains(target)) {
                discordOk++;
            }
        }
        // Дополнительные адреса пользователя не входят в число четырёх стандартных проб.
        boolean extraSitesPassed = sites.ok - discordOk == point.targets.size() - DISCORD_TCP_TARGETS.size();
        boolean tcpPassed = discordOk >= DISCORD_TCP_MINIMUM;
        log.event("discord_tcp", check, "ok", discordOk, "total", DISCORD_TCP_TARGETS.size(),
                "minimum", DISCORD_TCP_MINIMUM, "passed", tcpPassed, "extra_sites_passed", extraSitesPassed);
        long started = System.nanoTime();
        boolean passed = tcpPassed && extraSitesPassed && !stopping() && downloadDiscordGif(port, check);
        return new PointResult(passed, new Result("", 0, sites.ok,
                sites.millis + (System.nanoTime() - started) / 1_000_000L));
    }

    private boolean downloadDiscordGif(int port, String check) {
        long started = System.nanoTime();
        int status = 0;
        long expected = -1;
        long received = 0;
        boolean passed = false;
        String error = null;
        OkHttpClient client = new OkHttpClient.Builder()
                .proxy(new Proxy(Proxy.Type.SOCKS, new InetSocketAddress("127.0.0.1", port)))
                .protocols(Collections.singletonList(Protocol.HTTP_1_1))
                .followRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .build();
        Request request = new Request.Builder().url(DISCORD_GIF_URL)
                .header("Accept-Encoding", "identity")
                .build();
        try (Response response = client.newCall(request).execute()) {
            status = response.code();
            ResponseBody body = response.body();
            if (status != 200 || body == null || !"image/gif".equalsIgnoreCase(response.header("Content-Type"))) {
                error = "invalid_response";
                return false;
            }
            expected = body.contentLength();
            if (expected == -1 && !"chunked".equalsIgnoreCase(response.header("Transfer-Encoding"))) {
                error = "missing_body_length";
                return false;
            }
            InputStream in = body.byteStream();
            byte[] buffer = new byte[8192];
            int count;
            while (!stopping() && (count = in.read(buffer)) != -1) {
                received += count;
                if (received > DISCORD_GIF_MAX_BYTES) {
                    error = "response_too_large";
                    return false;
                }
            }
            passed = !stopping() && received >= DISCORD_GIF_MIN_BYTES && (expected == -1 || received == expected);
            if (!passed) {
                error = stopping() ? "cancelled" : "incomplete_gif";
            }
            return passed;
        } catch (IOException e) {
            error = BuilderLog.error(e);
            return false;
        } finally {
            client.connectionPool().evictAll();
            log.event("discord_gif", check, "passed", passed, "http_status", status,
                    "received_bytes", received, "expected_bytes", expected < 0 ? null : expected,
                    "error", error, "duration_ms", (System.nanoTime() - started) / 1_000_000L);
        }
    }

    private boolean checkUdp(String host, int port, String check) {
        long start = System.nanoTime();
        boolean ok = false;
        String error = null;
        try {
            InetAddress address = addresses.get(host);
            if (address == null) {
                error = "missing_dns";
                return false;
            }
            ok = VpnQuicProbe.probe(host, address, port);
            return ok;
        } catch (IOException | GeneralSecurityException e) {
            error = BuilderLog.error(e);
            return false;
        } finally {
            log.event("quic_initial", check, "host", host, "passed", ok, "error", error,
                    "duration_ms", (System.nanoTime() - start) / 1_000_000L);
        }
    }

    boolean sameNetwork() {
        return Objects.equals(network, NetKind.physical(context));
    }

    String generatedName() {
        return generatedName;
    }

    boolean youtubePlaybackConfirmed() {
        return finalYoutubePlaybackConfirmed;
    }

    boolean youtubePlaybackSkipped() {
        return finalYoutubePlaybackSkipped;
    }

    boolean hasDraft() {
        return finished && draftProfile != null;
    }

    void saveDraft(String label) throws IOException {
        if (!hasDraft()) {
            return;
        }
        generatedName = Data.saveGenerated(context, label, draftProfile);
        if (!saveAndSkip) {
            results.add(new Result(generatedName, 0, draftResult.ok, draftResult.millis,
                    draftResult.freeze, draftResult.video));
            saveScores();
        }
        draftProfile = null;
        draftResult = null;
    }

    private void requireSameNetwork() throws IOException {
        if (!sameNetwork()) {
            throw new IOException(context.getString(R.string.test_network_changed));
        }
    }

    static Map<String, List<String>> websiteChoices(Context context) throws IOException {
        List<String> excluded = UserLists.load(context, UserLists.Kind.EXCLUDE);
        Map<String, List<String>> websites = new LinkedHashMap<>();
        addWebsite(websites, excluded, "WhatsApp", "web.whatsapp.com", "www.whatsapp.com");
        addWebsite(websites, excluded, "google.com", "google.com");
        // A larger response detects stalls that short HTTPS pages can miss.
        addWebsite(websites, excluded, "Cloudflare", "www.cloudflare.com", "speed.cloudflare.com/__down?bytes=100000");
        addWebsite(websites, excluded, "Instagram", "www.instagram.com");
        addWebsite(websites, excluded, "Facebook", "www.facebook.com");
        addWebsite(websites, excluded, "Chess.com", "www.chess.com");
        return websites;
    }

    private static void addWebsite(Map<String, List<String>> websites, List<String> excluded,
                                   String label, String... targets) {
        List<String> sites = new ArrayList<>();
        for (String target : targets) {
            if (!VpnProfileParts.inList(hostOf(target), excluded)) {
                sites.add(target);
            }
        }
        if (!sites.isEmpty()) {
            websites.put(label, sites);
        }
    }

    private void saveScores() {
        SharedPreferences.Editor editor = BypassVpnService.prefs(context).edit();
        for (Result result : results) {
            for (String key : scopes) {
                editor.putString(Data.scoreKey(key, result.name), result.ok + "/" + targets.size());
                if (result.freeze != null) {
                    editor.putString(Data.freezeKey(key, result.name), result.freeze.frozen + "/" + result.freeze.total());
                } else {
                    editor.remove(Data.freezeKey(key, result.name));
                }
                if (result.video != null) {
                    editor.putString(Data.videoKey(key, result.name), result.video.encode());
                } else {
                    editor.remove(Data.videoKey(key, result.name));
                }
            }
        }
        editor.apply();
    }

    private void logResult(String check, Result result) {
        log.event("candidate_result", check, "name", result.name, "ttl", result.ttl,
                "sites_ok", result.ok, "sites_total", targets.size(),
                "site_duration_ms", result.millis == Long.MAX_VALUE ? null : result.millis,
                "freeze_ok", result.freeze == null ? null : result.freeze.ok,
                "freeze_fail", result.freeze == null ? null : result.freeze.fail,
                "freeze_frozen", result.freeze == null ? null : result.freeze.frozen,
                "video_status", result.video == null ? "not_tested" : result.video.status());
    }

    private Engine startEngine(List<String> args, String check, String phase)
            throws IOException, InterruptedException {
        long start = System.nanoTime();
        try {
            Engine engine = Engine.start(context, args, dnsPort);
            log.detail("engine", check, "phase", phase, "ready", engine != null,
                    "duration_ms", (System.nanoTime() - start) / 1_000_000L);
            return engine;
        } catch (IOException e) {
            log.event("engine_error", check, "phase", phase, "error", BuilderLog.error(e));
            throw e;
        }
    }

    private FreezeTest.Score checkFreeze(int port, String check) throws InterruptedException {
        long start = System.nanoTime();
        FreezeTest.Score score = freezeTest.run(port, log, check);
        log.detail("freeze_result", check, "ok", score.ok, "failed", score.fail, "frozen", score.frozen,
                "duration_ms", (System.nanoTime() - start) / 1_000_000L);
        return score;
    }

    /** Отдельный ciadpi на свободном порту. Null, если движок не принял аргументы. */
    static final class Engine {
        final Process process;
        final int port;

        private Engine(Process process, int port) {
            this.process = process;
            this.port = port;
        }

        static synchronized Engine start(Context context, List<String> args, int dnsPort) throws IOException, InterruptedException {
            int port;
            try (ServerSocket socket = LocalTestListener.open(1)) {
                port = socket.getLocalPort();
            }
            Process process = new ProcessBuilder(Data.ciadpiCommand(context, port, dnsPort, args)).redirectErrorStream(true).start();
            drain(process);
            boolean ready = false;
            try {
                ready = waitForPort(process, port);
                return ready ? new Engine(process, port) : null;
            } finally {
                if (!ready) {
                    process.destroy();
                }
            }
        }

        void stop() throws InterruptedException {
            process.destroy();
            process.waitFor();
        }
    }

    private static void drain(Process process) {
        Thread thread = new Thread(() -> {
            byte[] buffer = new byte[4096];
            try (InputStream in = process.getInputStream()) {
                while (in.read(buffer) >= 0) {
                    // вывод движка здесь не нужен, но без чтения он остановился бы на полном буфере
                }
            } catch (IOException ignored) {
                // процесс завершён
            }
        }, "tester-drain");
        thread.setDaemon(true);
        thread.start();
    }

    private static boolean waitForPort(Process process, int port) throws InterruptedException {
        for (int attempt = 0; attempt < 50; attempt++) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 100);
                return true;
            } catch (IOException notYet) {
                if (!Data.isAlive(process)) {
                    return false;
                }
                Thread.sleep(50);
            }
        }
        return false;
    }

    private Result measure(String name, int ttl, int socksPort, String checkId, List<String> subset,
                           Set<String> reached) throws InterruptedException {
        long started = System.nanoTime();
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, subset.size()));
        List<Future<Boolean>> checks = new ArrayList<>();
        for (String target : subset) {
            InetAddress address = addresses.get(target);
            checks.add(pool.submit(() -> opens(target, address, socksPort, checkId)));
        }
        try {
            int ok = 0;
            for (int i = 0; i < checks.size(); i++) {
                try {
                    if (checks.get(i).get()) {
                        ok++;
                        reached.add(hostOf(subset.get(i)));
                    }
                } catch (ExecutionException e) {
                    // Исключение отдельной проверки означает, что сайт не открылся.
                }
            }
            return new Result(name, ttl, ok, (System.nanoTime() - started) / 1_000_000L);
        } finally {
            pool.shutdownNow();
        }
    }

    /** Открывается ли сайт: TLS с проверкой сертификата, ответ HTTP и данные, которые не застывают на середине. */
    private boolean opens(String target, InetAddress address, int socksPort, String check) {
        long started = System.nanoTime();
        String host = hostOf(target);
        String path = target.substring(host.length());
        if (path.isEmpty()) {
            path = "/";
        }
        Socket plain = null;
        Socket tls = null;
        String phase = "connect";
        String error = null;
        int received = 0;
        boolean ok = false;
        try {
            plain = Dialer.tcp(address.getHostAddress(), 443, CONNECT_TIMEOUT_MS, socksPort);
            phase = "tls";
            SSLSocket secure = Dialer.tls(plain, host, 443, true, CONNECT_TIMEOUT_MS);
            tls = secure;
            secure.setSoTimeout(READ_TIMEOUT_MS);
            phase = "http";
            OutputStream out = secure.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nUser-Agent: Mozilla/5.0 (Android)\r\nAccept: */*\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = secure.getInputStream();
            byte[] buffer = new byte[8192];
            byte[] start = new byte[5];
            int n;
            while (received < READ_LIMIT && (n = in.read(buffer)) >= 0) {
                if (received < start.length) {
                    System.arraycopy(buffer, 0, start, received, Math.min(n, start.length - received));
                }
                received += n;
            }
            ok = received >= start.length && new String(start, StandardCharsets.US_ASCII).equals("HTTP/");
            if (!ok) {
                error = "invalid_http_response";
            }
            return ok;
        } catch (IOException | RuntimeException e) {
            error = e.getClass().getSimpleName();
            return false;
        } finally {
            Dialer.closeQuietly(tls);
            Dialer.closeQuietly(plain);
            log.detail("site", check, "host", host, "ok", ok, "phase", phase, "error", error,
                    "received_bytes", received, "duration_ms", (System.nanoTime() - started) / 1_000_000L);
        }
    }

    /**
     * Адреса те же, что получат приложения через VPN: через локальный DNS. Системный DNS спросили бы только
     * в крайнем случае: у провайдера он может отвечать заглушкой, и тогда не открылся бы ни один конфиг.
     */
    private void resolveTargets() throws IOException, InterruptedException {
        if (targets.isEmpty()) {
            return;
        }
        ExecutorService pool = Executors.newFixedThreadPool(targets.size());
        List<Future<InetAddress>> lookups = new ArrayList<>();
        for (String target : targets) {
            lookups.add(pool.submit(() -> resolve(hostOf(target))));
        }
        for (int i = 0; i < targets.size(); i++) {
            try {
                addresses.put(targets.get(i), lookups.get(i).get());
                log.detail("dns", null, "host", hostOf(targets.get(i)), "ok", true);
            } catch (ExecutionException e) {
                log.event("dns", null, "host", hostOf(targets.get(i)), "ok", false, "error", BuilderLog.error(e.getCause()));
                unresolved.add(hostOf(targets.get(i)));
            }
        }
        pool.shutdownNow();
    }

    /** Цель - домен или домен с путём запроса. */
    private static String hostOf(String target) {
        int slash = target.indexOf('/');
        return slash < 0 ? target : target.substring(0, slash);
    }

    private InetAddress resolve(String host) throws IOException {
        InetAddress address = dns.lookupIpv4(host);
        return address != null ? address : InetAddress.getByName(host);
    }
}
