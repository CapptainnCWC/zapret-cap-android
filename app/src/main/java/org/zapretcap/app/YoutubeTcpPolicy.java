package org.zapretcap.app;

import java.util.List;
import java.util.Set;

final class YoutubeTcpPolicy {
    private static final String TCP_FALLBACK = "redirector.googlevideo.com";
    private static final int MIN_UI_SITES = 3;

    private YoutubeTcpPolicy() {
    }

    static boolean canUseHttp3(List<String> targets, int succeeded, Set<String> reachableHosts) {
        return targets.contains(TCP_FALLBACK) && succeeded >= MIN_UI_SITES && succeeded == targets.size() - 1
                && !reachableHosts.contains(TCP_FALLBACK)
                && reachableHosts.contains("www.youtube.com")
                && reachableHosts.contains("youtu.be")
                && reachableHosts.contains("i.ytimg.com");
    }
}
