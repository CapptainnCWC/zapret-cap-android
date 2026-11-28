package org.zapretcap.app;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class VpnStrategySearchTest {
    private static final String UDP = "-K u -V 443 -a 6 -t 64 -l %FAKE%/quic.bin";
    private static final String EXCLUSION = "-K t,h -H %LISTS%/vpn-list-exclude.txt";
    private static final String GOOGLE = "-K t,h -H %LISTS%/vpn-list-google.txt";
    private static final String GENERAL = "-K t,h -H %LISTS%/vpn-list-general.txt";
    private static final List<String> TEMPLATE = Arrays.asList(UDP, EXCLUSION, GOOGLE + " -s 1", GENERAL + " -s 1");

    public static void main(String[] args) {
        VpnStrategySearch search = new VpnStrategySearch(TEMPLATE, 0);
        Set<String> seen = new HashSet<>();
        int maxSteps = 0;
        boolean foundNewTtl = false;
        for (int i = 0; i < 3000; i++) {
            String profile = search.next();
            String[] rules = profile.split("\n");
            require(rules.length == 4 && rules[0].equals(UDP) && rules[1].equals(EXCLUSION),
                    "UDP or exclusion changed");
            require(rules[2].startsWith(GOOGLE + " ") && rules[3].startsWith(GENERAL + " "),
                    "Domain lists changed");
            require(seen.add(profile), "Duplicate profile");
            String steps = rules[2].substring(GOOGLE.length() + 1);
            maxSteps = Math.max(maxSteps, (int) Arrays.stream(steps.split(" "))
                    .filter(x -> x.matches("-[sdoqrf]")).count());
            foundNewTtl |= steps.contains("-t 3 ");
        }
        require(maxSteps > 3, "No combinations longer than three actions");
        require(foundNewTtl, "No new TTL values");

        VpnStrategySearch manual = new VpnStrategySearch(TEMPLATE, 9);
        boolean testedManual = false;
        for (int i = 0; i < 50; i++) {
            String rule = manual.next().split("\n")[2];
            if (rule.contains("-f ")) {
                require(rule.contains("-t 9 "), "Manual TTL was overridden");
                testedManual = true;
            }
        }
        require(testedManual, "No fake strategy to verify manual TTL");
        System.out.println("VpnStrategySearchTest passed");
    }

    private static void require(boolean predicate, String message) {
        if (!predicate) {
            throw new AssertionError(message);
        }
    }
}
