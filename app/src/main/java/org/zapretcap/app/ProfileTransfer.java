package org.zapretcap.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;

final class ProfileTransfer {
    private static final int MAX_BYTES = 256 * 1024;
    private static final String TELEGRAM = "# tgws-profile\n";

    private ProfileTransfer() {
    }

    static String importFile(Context context, Uri uri) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        String text;
        try (InputStream input = resolver.openInputStream(uri)) {
            if (input == null) {
                throw new IOException(context.getString(R.string.profile_file_invalid));
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int count;
            while ((count = input.read(chunk)) != -1) {
                if (buffer.size() + count > MAX_BYTES) {
                    throw new IOException(context.getString(R.string.profile_file_invalid));
                }
                buffer.write(chunk, 0, count);
            }
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(buffer.toByteArray())).toString();
        }
        text = text.replace("\r\n", "\n").replace('\r', '\n').replaceFirst("^\ufeff", "");
        int newline = text.indexOf('\n');
        String first = newline >= 0 ? text.substring(0, newline) : text;
        if (first.startsWith(Data.PROFILE_LABEL)) {
            return save(context, first.substring(Data.PROFILE_LABEL.length()).trim(),
                    newline >= 0 ? text.substring(newline + 1) : "");
        }

        String filename = displayName(resolver, uri);
        if (filename == null || !filename.toLowerCase(java.util.Locale.ROOT).endsWith(Data.EXT_VPN)) {
            throw new IOException(context.getString(R.string.profile_file_invalid));
        }
        List<String> importedRules = Data.readVpnRules(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
        for (String builtin : context.getAssets().list("strategies")) {
            if (!builtin.endsWith(Data.EXT_VPN)) {
                continue;
            }
            try (InputStream input = context.getAssets().open("strategies/" + builtin)) {
                if (importedRules.equals(Data.readVpnRules(input))) {
                    throw new IOException(context.getString(R.string.profile_builtin_import));
                }
            }
        }
        return save(context, filename.substring(0, filename.length() - Data.EXT_VPN.length()), text);
    }

    private static String save(Context context, String label, String profile) throws IOException {
        String clean = profile.trim() + "\n";
        boolean telegram = clean.startsWith(TELEGRAM);
        if (telegram) {
            clean = clean.substring(TELEGRAM.length());
        }
        try {
            if (clean.startsWith(TgRouteProfile.HEADER + "\n")) {
                TgRouteProfile routes = TgRouteProfile.readDraft(new BufferedReader(new StringReader(clean)));
                if (routes.rules.isEmpty()) {
                    throw new IOException();
                }
                validateRules(routes.fallback);
                for (List<String> rules : routes.rules.values()) {
                    validateRules(rules);
                }
                return Data.saveTelegramProfile(context, label, routes.serialize());
            }

            List<String> rules = java.util.Arrays.asList(clean.split("\n"));
            if (rules.stream().map(String::trim).noneMatch(line -> !line.isEmpty() && !line.startsWith("#"))) {
                throw new IOException();
            }
            validateRules(rules);
        } catch (IOException invalid) {
            throw new IOException(context.getString(R.string.profile_file_invalid), invalid);
        }
        return telegram ? Data.saveTelegramProfile(context, label, clean) : Data.saveGenerated(context, label, clean);
    }

    static void exportFile(Context context, String name, Uri uri) throws IOException {
        File file = Data.generatedFile(context, name);
        if (file == null || !file.isFile()) {
            throw new IOException(context.getString(R.string.profile_share_missing));
        }
        // Сначала открываем источник, чтобы не писать пустой файл после удаления профиля.
        try (InputStream input = new FileInputStream(file);
             OutputStream output = context.getContentResolver().openOutputStream(uri, "wt")) {
            if (output == null) {
                throw new IOException(context.getString(R.string.profile_export_failed));
            }
            if (name.startsWith("tg-auto-")) {
                exportTelegram(input, output);
            } else {
                byte[] bytes = new byte[8192];
                int size;
                while ((size = input.read(bytes)) != -1) {
                    output.write(bytes, 0, size);
                }
            }
        }
    }

    private static void exportTelegram(InputStream input, OutputStream output) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
        String header = reader.readLine();
        if (header == null || !header.startsWith(Data.PROFILE_LABEL)) {
            throw new IOException("Некорректный заголовок профиля Telegram");
        }
        output.write((header + "\n" + TELEGRAM).getBytes(StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            output.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String displayName(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            return cursor != null && cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    /** Принимаем параметры групп, которые используются в профилях, и ссылки на ресурсы приложения. */
    static void validateRules(List<String> lines) throws IOException {
        for (String line : lines) {
            String rule = line.trim();
            if (rule.isEmpty() || rule.startsWith("#")) {
                continue;
            }
            if (rule.length() > 8192 || rule.chars().anyMatch(c -> c < 32 && c != '\t' || c == 127)) {
                throw new IOException("Некорректная строка профиля");
            }
            String[] args = rule.split("\\s+");
            for (int i = 0; i < args.length; i++) {
                String option = args[i];
                if ("-S".equals(option) || "-Y".equals(option)) {
                    continue;
                }
                if (++i == args.length || !validValue(option, args[i])) {
                    throw new IOException("Некорректный аргумент профиля");
                }
            }
        }
    }

    private static boolean validValue(String option, String value) {
        switch (option) {
            case "-H":
                return value.matches("%LISTS%/vpn-list-(?:general|google|exclude)\\.txt|:[A-Za-z0-9.-]+");
            case "-j":
                return value.matches("%IPSET%|%LISTS%/vpn-ipset-(?:all|exclude)\\.txt|:[0-9A-Fa-f:./]+");
            case "-l":
                return value.matches("%FAKE%/[A-Za-z0-9_-]+\\.bin");
            case "-K":
                return value.matches("[thui](?:,[thui])*");
            case "-A":
                return value.matches("(?:torst|redirect|ssl_err|none)(?:,(?:torst|redirect|ssl_err|none))*");
            case "-n":
                return value.matches("[A-Za-z0-9.*?#-]{1,253}");
            case "-V": case "-R":
                return value.matches("[0-9]{1,5}(?:-[0-9]{1,5})?");
            case "-t": case "-a": case "-m": case "--fake-hold":
                return value.matches("[0-9]{1,5}");
            case "-s": case "-d": case "-o": case "-q": case "-f": case "-O": case "-r":
            case "--split": case "--disorder": case "--fake": case "--tlsrec":
                return value.matches("-?[0-9]{1,5}(?::[0-9]{0,4}){0,2}(?:\\+[A-Za-z]{1,4})?");
            case "-Q":
                return value.matches("(?:orig|rand|msize=[0-9]{1,5})(?:,(?:orig|rand|msize=[0-9]{1,5}))*");
            case "-M":
                return value.matches("(?:hcsmix|dcsmix|rmspace)(?:,(?:hcsmix|dcsmix|rmspace))*");
            case "-e":
                return value.length() == 1 && value.charAt(0) >= 33 && value.charAt(0) <= 126;
            default:
                return false;
        }
    }
}
