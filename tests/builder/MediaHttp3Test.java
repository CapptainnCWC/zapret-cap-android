package org.zapretcap.app;

import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class MediaHttp3Test {
    public static void main(String[] args) {
        Map<String, List<String>> range = Collections.singletonMap("content-range",
                Collections.singletonList("bytes 0-524287/1000000"));
        require(MediaHttp3.correctRange(206, "h3", range));
        require(!MediaHttp3.correctRange(206, "h2", range));
        require(!MediaHttp3.correctRange(200, "h3", range));
        require(!MediaHttp3.correctRange(206, "h3", Collections.singletonMap("Content-Range",
                Collections.singletonList("bytes 0-1023/1000000"))));
        require(!MediaHttp3.correctRange(206, "h3", Collections.singletonMap("Content-Range",
                Collections.singletonList("bytes 0-524287/invalid"))));
        System.out.println("MediaHttp3Test passed");
    }

    private static void require(boolean value) {
        if (!value) {
            throw new AssertionError("Unexpected HTTP/3 media response classification");
        }
    }
}
