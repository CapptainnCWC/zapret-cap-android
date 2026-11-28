package org.zapretcap.app;

import android.content.Intent;
import android.net.Network;
import android.net.Uri;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

final class YoutubePlaybackRequest {
    static final String PACKAGE = "com.google.android.youtube";
    static final String CONFIRMED = "user_confirmed";
    static final String REJECTED = "user_rejected";
    static final String SKIPPED = "user_skipped";

    static Intent videoIntent() {
        return new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
                .setPackage(PACKAGE);
    }

    final List<String> profile;
    final Network network;
    boolean youtubeUdpOnly;
    volatile boolean launched;
    boolean leftApp;
    final CountDownLatch done = new CountDownLatch(1);
    final CountDownLatch restored = new CountDownLatch(1);
    volatile BypassVpnService service;
    volatile boolean ready;
    volatile boolean restoreFailed;
    volatile String status;

    YoutubePlaybackRequest(List<String> profile, Network network) {
        this.profile = new ArrayList<>(profile);
        this.network = network;
    }

    synchronized void finish(String status) {
        if (this.status == null) {
            this.status = status;
            done.countDown();
        }
    }
}
