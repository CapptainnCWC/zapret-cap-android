package org.zapretcap.app;

public final class YoutubeMediaLocatorTest {
    public static void main(String[] args) throws Exception {
        String video = "{\"mimeType\":\"video/mp4\",\"height\":360,"
                + "\"url\":\"https://r1.googlevideo.com/videoplayback?token=fixture\"}";
        String audio = "{\"mimeType\":\"audio/mp4\","
                + "\"url\":\"https://r2.googlevideo.com/videoplayback?token=audio\"}";
        String data = "{\"streamingData\":{\"adaptiveFormats\":[" + audio + "," + video + "]}}";
        VideoTest.Media found = YoutubeMediaLocator.extract(
                "<script>var ytInitialPlayerResponse = " + data + ";</script>");
        require(found != null && "r1.googlevideo.com".equals(found.uri.getHost()));
        require(YoutubeMediaLocator.extract(
                "<script>window[\"ytInitialPlayerResponse\"] = " + data + ";</script>") != null);
        require(YoutubeMediaLocator.extract("ytInitialPlayerResponse = "
                + data.replace("r1.googlevideo.com", "example.org")) == null);
        require(YoutubeMediaLocator.extract("ytInitialPlayerResponse = "
                + "{\"streamingData\":{\"adaptiveFormats\":[" + audio + "]}}") == null);
        System.out.println("YoutubeMediaLocatorTest passed");
    }

    private static void require(boolean value) {
        if (!value) {
            throw new AssertionError("Unexpected direct-media extraction result");
        }
    }
}
