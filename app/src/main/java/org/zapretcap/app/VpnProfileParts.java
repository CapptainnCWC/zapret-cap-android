package org.zapretcap.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Извлекает действия движка из готового профиля и ограничивает их проверяемым трафиком. */
final class VpnProfileParts {
    static final String GOOGLE = "%LISTS%/vpn-list-google.txt";
    static final String GENERAL = "%LISTS%/vpn-list-general.txt";
    static final String EXCLUDE = "%LISTS%/vpn-list-exclude.txt";
    private static final String IPSET = "%IPSET%";
    private static final Set<String> ACTIONS = new LinkedHashSet<>(java.util.Arrays.asList(
            "-s", "-d", "-o", "-q", "-f", "-r", "-O", "-l", "-t", "-Q", "-n", "-e", "-a", "-S",
            "--fake-hold", "--split", "--disorder", "--fake", "--tlsrec"));

    private VpnProfileParts() {
    }

    static boolean under(String host, String parent) {
        return host.equals(parent) || host.endsWith("." + parent);
    }

    static boolean inList(String host, List<String> hosts) {
        for (String entry : hosts) {
            if (under(host, entry)) {
                return true;
            }
        }
        return false;
    }

    static List<String> tcp(List<String> profile, List<String> hosts, List<String> google, List<String> general) {
        List<String> piece = new ArrayList<>();
        for (String host : hosts) {
            String tls = tcpActions(profile, host, "t", google, general);
            String http = tcpActions(profile, host, "h", google, general);
            if (tls.equals(http)) {
                piece.add(rule("t,h", host, tls));
            } else {
                piece.add(rule("t", host, tls));
                piece.add(rule("h", host, http));
            }
        }
        return piece;
    }

    private static String tcpActions(List<String> profile, String host, String proto,
                                     List<String> google, List<String> general) {
        for (String line : profile) {
            if (!hasProtocol(line, proto) || selector(line, "-j") != null) {
                continue;
            }
            String filter = selector(line, "-H");
            if (filter == null || filter.equals(EXCLUDE)) {
                continue;
            }
            boolean matches = filter.equals(GOOGLE) ? inList(host, google)
                    : filter.equals(GENERAL) ? inList(host, general)
                    : filter.startsWith(":") && under(host, filter.substring(1));
            if (matches) {
                return actions(line);
            }
        }
        return matchingIpsetActions(profile, proto);
    }

    static List<String> freeze(List<String> profile, List<String> hosts) {
        String tls = ipsetActions(profile, "t");
        String http = ipsetActions(profile, "h");
        List<String> rules = new ArrayList<>();
        for (String host : hosts) {
            if (tls.equals(http)) {
                rules.add(rule("t,h", host, tls));
            } else {
                rules.add(rule("t", host, tls));
                rules.add(rule("h", host, http));
            }
        }
        return rules;
    }

    private static String ipsetActions(List<String> profile, String proto) {
        String actions = matchingIpsetActions(profile, proto);
        if (!actions.isEmpty()) {
            return actions;
        }
        for (String line : profile) {
            if (hasProtocol(line, proto) && GENERAL.equals(selector(line, "-H"))) {
                return actions(line);
            }
        }
        return "";
    }

    private static String matchingIpsetActions(List<String> profile, String proto) {
        for (String line : profile) {
            if (hasProtocol(line, proto) && IPSET.equals(selector(line, "-j"))) {
                return actions(line);
            }
        }
        return "";
    }

    static List<String> generatedTcp(List<String> hosts, String actions) {
        List<String> piece = new ArrayList<>();
        for (String host : hosts) {
            piece.add(rule("t,h", host, actions));
        }
        return piece;
    }

    static List<String> udp443(List<String> profile) {
        for (String line : profile) {
            if (isUdp443(line)) {
                return Collections.singletonList(line);
            }
        }
        return Collections.singletonList("-K u -V 443");
    }

    static boolean isUdp443(String line) {
        return "u".equals(selector(line, "-K")) && "443".equals(selector(line, "-V"));
    }

    static List<String> assemble(List<String> base, List<List<String>> pieces) {
        List<String> result = new ArrayList<>();
        for (String line : base) {
            if (line.contains("-exclude.txt")) {
                result.add(line);
            }
        }
        for (List<String> piece : pieces) {
            result.addAll(piece);
        }
        boolean newUdp = result.stream().anyMatch(VpnProfileParts::isUdp443);
        for (String line : base) {
            if (!line.contains("-exclude.txt") && (!newUdp || !isUdp443(line))) {
                result.add(line);
            }
        }
        return result;
    }

    private static boolean hasProtocol(String line, String proto) {
        String protocols = selector(line, "-K");
        return protocols != null && java.util.Arrays.asList(protocols.split(",")).contains(proto);
    }

    private static String rule(String proto, String host, String actions) {
        return "-K " + proto + " -H :" + host + (actions.isEmpty() ? "" : " " + actions);
    }

    private static String selector(String rule, String option) {
        String[] tokens = rule.split("\\s+");
        for (int i = 0; i + 1 < tokens.length; i++) {
            if (tokens[i].equals(option)) {
                return tokens[i + 1];
            }
        }
        return null;
    }

    private static String actions(String rule) {
        String[] tokens = rule.split("\\s+");
        for (int i = 0; i < tokens.length; i++) {
            if (ACTIONS.contains(tokens[i])) {
                return String.join(" ", java.util.Arrays.copyOfRange(tokens, i, tokens.length));
            }
        }
        return "";
    }
}
