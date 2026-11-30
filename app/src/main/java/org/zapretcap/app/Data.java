package org.zapretcap.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.util.AtomicFile;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/** Стратегии, списки и фейки: лежат в assets, движкам нужны как обычные файлы. */
final class Data {
    static final String YOUTUBE_UDP_PROFILE = "YouTube только UDP";
    static final String EXT_VPN = ".vpn";
    static final String PROFILE_LABEL = "# Название: ";
    private static final String[] DIRS = {"strategies", "lists", "fake"};
    /** TTL фейков в конфигах. Если подбор нашёл значение лучше, оно хранится отдельно для каждого конфига. */
    static final String FAKE_TTL = "8";
    static final String TTL_KEY_PREFIX = "ttl:";
    /** Порты Firebase Cloud Messaging, через них приходят пуш-уведомления почти всех приложений. */
    static final String PUSH_PORTS = "5228-5230";
    static final String STRATEGY_KEY_PREFIX = "strategy:";
    static final String SCORE_KEY_PREFIX = "score:";

    private Data() {
    }

    static File dir(Context context) {
        return new File(context.getFilesDir(), "data");
    }

    /** Копирует файлы один раз на каждую установленную версию. */
    static synchronized void extract(Context context) throws IOException {
        File dir = dir(context);
        File stamp = new File(dir, ".stamp");
        String version = packageStamp(context);
        if (stamp.exists() && version.equals(readFirstLine(stamp))) {
            return;
        }
        deleteRecursive(dir);
        AssetManager assets = context.getAssets();
        for (String sub : DIRS) {
            File target = new File(dir, sub);
            if (!target.mkdirs()) {
                throw new IOException("mkdir " + target);
            }
            for (String name : assets.list(sub)) {
                copy(assets, sub + "/" + name, new File(target, name));
            }
        }
        try (OutputStream out = new FileOutputStream(stamp)) {
            out.write(version.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String packageStamp(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.versionName + "/" + info.lastUpdateTime;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    private static void copy(AssetManager assets, String from, File to) throws IOException {
        try (InputStream in = assets.open(from); OutputStream out = new FileOutputStream(to)) {
            byte[] buffer = new byte[16384];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
        }
    }

    private static void deleteRecursive(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursive(child);
            }
        }
        file.delete();
    }

    private static String readFirstLine(File file) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
            return reader.readLine();
        }
    }

    /**
     * Записывает действующие списки доменов перед запуском движка: те, что настроил человек, и домены,
     * через которые прокси Telegram ходит к Cloudflare. Их подсеть часто ограничена. В исходном проекте это
     * совет добавить их в zapret, здесь он выполняется сам. В assets этих имён нет, они зависят от настроек.
     */
    static void applyLists(Context context) throws IOException {
        List<String> telegram = TgProxySettings.bypassDomains(context);
        UserLists.apply(context, telegram);
        BypassSettings.apply(context);
        StringBuilder domains = new StringBuilder();
        for (String domain : telegram) {
            domains.append(domain).append('\n');
        }
        writeText(new File(new File(dir(context), "lists"), "list-telegram.txt"), domains.toString());
    }

    private static void writeText(File file, String text) throws IOException {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Конфиг для вида сети: выбранный человеком, а если выбора ещё не было, рекомендованный для этой сети. */
    static String strategyFor(Context context, String kind) {
        return strategyFor(context, kind, NetKind.scopes(context, kind));
    }

    static String strategyFor(Context context, String kind, List<String> scopes) {
        SharedPreferences prefs = BypassVpnService.prefs(context);
        // своя запись этой сети, а в новой Wi-Fi сети - последний выбор для Wi-Fi
        for (String scope : scopes) {
            String own = prefs.getString(STRATEGY_KEY_PREFIX + scope, null);
            if (own != null) {
                File saved = generatedFile(context, own);
                if (saved == null || saved.isFile()) {
                    return own;
                }
            }
        }
        return recommended(kind);
    }

    /**
     * Что показало себя лучше в тестах на настоящих сетях: и на Wi-Fi, и на мобильной сети лучшим оказался один конфиг.
     * Отдельный выбор для каждой сети всё равно нужен: на другом провайдере лучшим может быть другой, его найдёт «Подобрать».
     */
    static String recommended(String kind) {
        return "vpn combo";
    }

    /** Выбор запоминается для текущей Wi-Fi сети и заодно становится выбором по умолчанию для новых сетей. */
    static void setStrategyFor(Context context, String kind, String name) {
        SharedPreferences.Editor editor = BypassVpnService.prefs(context).edit();
        for (String scope : NetKind.scopes(context, kind)) {
            editor.putString(STRATEGY_KEY_PREFIX + scope, name);
        }
        editor.apply();
    }

    /** Строка из самой точной записи, где она есть: сеть по имени, по адресам, общая для вида сети. */
    static String scoped(SharedPreferences prefs, List<String> scopes, java.util.function.Function<String, String> key) {
        for (String scope : scopes) {
            String value = prefs.getString(key.apply(scope), null);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /** Имена стратегий: general первая, номера по порядку, ALT2 раньше ALT10. */
    static List<String> strategies(Context context) throws IOException {
        List<String> names = new ArrayList<>();
        for (String file : context.getAssets().list("strategies")) {
            if (file.endsWith(EXT_VPN)) {
                names.add(file.substring(0, file.length() - EXT_VPN.length()));
            }
        }
        names.addAll(generatedStrategies(context, "auto-"));
        Collections.sort(names, Data::compareNatural);
        return names;
    }

    static List<String> generatedStrategies(Context context, String prefix) {
        List<String> names = new ArrayList<>();
        File[] generated = generatedDir(context).listFiles(
                (dir, name) -> name.startsWith(prefix) && name.matches("(?:tg-)?auto-[a-f0-9-]{36}\\.vpn")
                        && new File(dir, name).isFile());
        if (generated != null) {
            for (File file : generated) {
                names.add(file.getName().substring(0, file.getName().length() - EXT_VPN.length()));
            }
        }
        return names;
    }

    static int compareNatural(String a, String b) {
        boolean generalA = a.equals("general");
        boolean generalB = b.equals("general");
        if (generalA != generalB) {
            return generalA ? -1 : 1;
        }
        return padNumbers(a).compareTo(padNumbers(b));
    }

    private static String padNumbers(String text) {
        StringBuilder out = new StringBuilder();
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i <= text.length(); i++) {
            char c = i < text.length() ? text.charAt(i) : 0;
            if (c >= '0' && c <= '9') {
                digits.append(c);
                continue;
            }
            if (digits.length() > 0) {
                for (int pad = digits.length(); pad < 6; pad++) {
                    out.append('0');
                }
                out.append(digits);
                digits.setLength(0);
            }
            if (c != 0) {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Process.isAlive появился только в Android 8, а приложение работает с Android 7. */
    static boolean isAlive(Process process) {
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException running) {
            return true;
        }
    }

    /** TTL зависит от расстояния до оборудования провайдера, поэтому хранится отдельно для каждой сети. */
    static String ttlKey(String kind, String strategy) {
        return TTL_KEY_PREFIX + kind + ":" + strategy;
    }

    static String scoreKey(String kind, String strategy) {
        return SCORE_KEY_PREFIX + kind + ":" + strategy;
    }

    /** Итог теста видео: VideoTest.Score.encode(). */
    static String videoKey(String kind, String strategy) {
        return "video:" + kind + ":" + strategy;
    }

    /** Итог проверки фризов: "застыло/всего". */
    static String freezeKey(String kind, String strategy) {
        return "freeze:" + kind + ":" + strategy;
    }

    static List<String> ciadpiCommand(Context context, int port, int dnsPort, List<String> args) {
        List<String> command = new ArrayList<>();
        command.add(new File(context.getApplicationInfo().nativeLibraryDir, "libciadpi.so").getPath());
        command.add("-i");
        command.add("127.0.0.1");
        command.add("-p");
        command.add(Integer.toString(port));
        if (dnsPort > 0) {
            // настройка всего движка, поэтому раньше групп
            command.add("--dns-port");
            command.add(Integer.toString(dnsPort));
        }
        command.addAll(args);
        return command;
    }

    private static List<String> excludeFirst(List<String> lines) {
        List<String> ordered = new ArrayList<>();
        for (String line : lines) {
            if (line.contains("-exclude.txt")) {
                ordered.add(line);
            }
        }
        for (String line : lines) {
            if (!line.contains("-exclude.txt")) {
                ordered.add(line);
            }
        }
        return ordered;
    }

    /** Аргументы ciadpi с TTL, который выбрал человек, а если не выбрал - который подобрала проверка конфигов. */
    static List<String> vpnArgs(Context context, String kind, String strategy) throws IOException {
        int chosen = BypassSettings.fakeTtl(context, kind);
        return vpnArgs(context, strategy, chosen > 0 ? chosen : savedTtl(context, kind, strategy), chosen > 0);
    }

    static List<String> vpnResolvedRules(Context context, String kind, String strategy) throws IOException {
        int chosen = BypassSettings.fakeTtl(context, kind);
        int ttl = chosen > 0 ? chosen : savedTtl(context, kind, strategy);
        List<String> rules = vpnRules(context, strategy);
        if (ttl > 0) {
            for (int i = 0; i < rules.size(); i++) {
                rules.set(i, String.join(" ", ruleTokens(rules.get(i), ttl, chosen > 0)));
            }
        }
        return rules;
    }

    private static int savedTtl(Context context, String kind, String strategy) {
        SharedPreferences prefs = BypassVpnService.prefs(context);
        for (String scope : NetKind.scopes(context, kind)) {
            if (prefs.contains(ttlKey(scope, strategy))) {
                return prefs.getInt(ttlKey(scope, strategy), 0);
            }
        }
        return 0;
    }

    static List<String> vpnArgs(Context context, String strategy, int ttl) throws IOException {
        return vpnArgs(context, strategy, ttl, false);
    }

    /**
     * Аргументы ciadpi: строка файла - группа, группы разделяет -An.
     *
     * @param ttl TTL фейков вместо записанного в конфиге, 0 - оставить как есть
     * @param everyFake заменить TTL всех фейков с малым TTL, а не только стандартный {@link #FAKE_TTL}:
     *                  так человек задаёт TTL для любого конфига, в том числе для vpn combo с его 5 и 6
     */
    static List<String> vpnArgs(Context context, String strategy, int ttl, boolean everyFake) throws IOException {
        return vpnArgs(context, strategy, ttl, everyFake, false);
    }

    /** @param anyIpset группы IPSet ловят любой адрес, как в режиме any: для проверки фризов на адресах хостингов */
    static List<String> vpnArgs(Context context, String strategy, int ttl, boolean everyFake, boolean anyIpset)
            throws IOException {
        return vpnArgs(context, vpnRules(context, strategy), ttl, everyFake, anyIpset);
    }

    static List<String> vpnRules(Context context, String strategy) throws IOException {
        File saved = generatedFile(context, strategy);
        File file = saved == null ? new File(new File(dir(context), "strategies"), strategy + EXT_VPN) : saved;
        try (InputStream input = new java.io.FileInputStream(file)) {
            return readVpnRules(input);
        }
    }

    static List<String> readVpnRules(InputStream input) throws IOException {
        List<String> lines = new ArrayList<>();
        BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            line = line.trim();
            if (!line.isEmpty() && !line.startsWith("#")) {
                lines.add(line);
            }
        }
        return lines;
    }

    private static File generatedDir(Context context) {
        return new File(context.getFilesDir(), "generated-strategies");
    }

    static File generatedFile(Context context, String name) {
        return name != null && name.matches("(?:tg-)?auto-[a-f0-9-]{36}")
                ? new File(generatedDir(context), name + EXT_VPN) : null;
    }

    static synchronized void deleteGenerated(Context context, String name) throws IOException {
        File file = generatedFile(context, name);
        if (file == null || !file.isFile() || !file.delete()) {
            throw new IOException(context.getString(R.string.profile_share_missing));
        }
        // Удаляем выбор профиля со всех сетей. Дальше для них сработает штатный выбор по умолчанию.
        SharedPreferences prefs = BypassVpnService.prefs(context);
        SharedPreferences.Editor editor = prefs.edit();
        for (java.util.Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            String key = entry.getKey();
            if ((key.startsWith(STRATEGY_KEY_PREFIX) && name.equals(entry.getValue()))
                    || (key.endsWith(":" + name) && (key.startsWith(TTL_KEY_PREFIX) || key.startsWith(SCORE_KEY_PREFIX)
                    || key.startsWith("freeze:") || key.startsWith("video:")))) {
                editor.remove(key);
            }
        }
        editor.apply();
    }

    static boolean validProfileLabel(String label) {
        if (label.isEmpty() || label.length() > 60 || label.equals(".") || label.equals("..")) {
            return false;
        }
        for (int i = 0; i < label.length(); i++) {
            char ch = label.charAt(i);
            if (Character.isISOControl(ch) || "<>:\"/\\|?*".indexOf(ch) >= 0) {
                return false;
            }
        }
        return true;
    }

    static String strategyLabel(Context context, String name) {
        File file = generatedFile(context, name);
        if (file != null) {
            try {
                String header = readFirstLine(file);
                if (header != null && header.startsWith(PROFILE_LABEL)) {
                    String label = header.substring(PROFILE_LABEL.length());
                    if (validProfileLabel(label)) {
                        return label;
                    }
                }
            } catch (IOException ignored) {
                // The ID remains usable if the title could not be read.
            }
        }
        return name;
    }

    static String saveGenerated(Context context, String label, String profile) throws IOException {
        return saveGenerated(context, label, profile, "auto-");
    }

    static String saveTelegramProfile(Context context, String label, String profile) throws IOException {
        return saveGenerated(context, label, profile, "tg-auto-");
    }

    private static synchronized String saveGenerated(Context context, String label, String profile, String prefix) throws IOException {
        if (!validProfileLabel(label)) {
            throw new IOException(context.getString(R.string.profile_name_invalid));
        }
        byte[] data = (PROFILE_LABEL + label + "\n" + profile).getBytes(StandardCharsets.UTF_8);
        String name = prefix + UUID.nameUUIDFromBytes(data);
        File directory = generatedDir(context);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("mkdir " + directory);
        }
        AtomicFile file = new AtomicFile(new File(directory, name + EXT_VPN));
        FileOutputStream output = file.startWrite();
        try {
            output.write(data);
            file.finishWrite(output);
        } catch (IOException e) {
            file.failWrite(output);
            throw e;
        }
        return name;
    }

    static List<String> vpnArgs(Context context, List<String> lines, int ttl, boolean everyFake, boolean anyIpset) {
        File dir = dir(context);
        String lists = new File(dir, "lists").getPath();
        String fake = new File(dir, "fake").getPath();
        List<String> args = new ArrayList<>();
        // Порты FCM и исключения доменов идут перед любыми действиями стратегии.
        args.add("-V");
        args.add(PUSH_PORTS);
        String exclusion = "-K t,h -H %LISTS%/vpn-list-exclude.txt";
        args.add("-An");
        args.addAll(BypassSettings.substitute(context, ruleTokens(exclusion, 0, false), lists, fake, anyIpset));
        for (String line : excludeFirst(lines)) {
            if (line.equals(exclusion)) {
                continue;
            }
            args.add("-An");
            args.addAll(BypassSettings.substitute(context, ruleTokens(line, ttl, everyFake), lists, fake, anyIpset));
        }
        return args;
    }

    private static List<String> ruleTokens(String line, int ttl, boolean everyFake) {
        String previous = "";
        List<String> tokens = new ArrayList<>();
        for (String token : line.split("\\s+")) {
            boolean fakeTtl = ttl > 0 && previous.equals("-t")
                    && (everyFake ? isSmallTtl(token) : token.equals(FAKE_TTL));
            tokens.add(fakeTtl ? Integer.toString(ttl) : token);
            previous = token;
        }
        return tokens;
    }

    /** TTL фейка, который не должен дойти до сайта. Обычный TTL у фейков UDP (64) сюда не входит. */
    private static boolean isSmallTtl(String token) {
        try {
            int value = Integer.parseInt(token);
            return value > 0 && value < 32;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
