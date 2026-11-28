package org.zapretcap.app;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class YoutubeTcpPolicyTest {
    public static void main(String[] args) {
        List<String> targets = Arrays.asList("www.youtube.com", "youtu.be", "i.ytimg.com",
                "redirector.googlevideo.com");
        Set<String> reached = new HashSet<>(targets);
        require(!YoutubeTcpPolicy.canUseHttp3(targets, 4, reached));
        reached.remove("redirector.googlevideo.com");
        require(YoutubeTcpPolicy.canUseHttp3(targets, 3, reached));
        reached.remove("www.youtube.com");
        require(!YoutubeTcpPolicy.canUseHttp3(targets, 2, reached));
        reached.add("redirector.googlevideo.com");
        require(!YoutubeTcpPolicy.canUseHttp3(targets, 3, reached));
        require(!YoutubeTcpPolicy.canUseHttp3(
                Arrays.asList("www.youtube.com", "youtu.be", "i.ytimg.com", "example.com"),
                3, new HashSet<>(Arrays.asList("www.youtube.com", "youtu.be", "i.ytimg.com"))));
        System.out.println("YoutubeTcpPolicyTest passed");
    }

    private static void require(boolean value) {
        if (!value) {
            throw new AssertionError("Unexpected HTTP/3 fallback eligibility");
        }
    }
}
