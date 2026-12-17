package org.zapretcap.app;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Network;
import android.net.Uri;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

final class YoutubePlaybackRequest {
    static final String PACKAGE = "com.google.android.youtube";
    static final String CONFIRMED = "user_confirmed";
    static final String REJECTED = "user_rejected";
    static final String SKIPPED = "user_skipped";
    private static final String VIDEO_ID = "dQw4w9WgXcQ";
    static final String VIDEO_URL = "https://www.youtube.com/watch?v=" + VIDEO_ID;
    private static final String VIDEO_SCHEME_URL = "vnd.youtube:" + VIDEO_ID;
    private static final String GBOX = "com.gbox.android";
    private static final String GBOX_YOUTUBE = "com.gbox.com.google.android.youtube";
    private static final String GSPACE = "com.gspace.android";

    private static boolean appAvailable(PackageManager packages, String name) {
        try {
            return packages.getApplicationInfo(name, 0).enabled;
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        }
    }

    static Players findPlayers(PackageManager packages) {
        Set<String> direct = new LinkedHashSet<>();
        List<Intent> launchers = new ArrayList<>();
        Set<String> browsers = new LinkedHashSet<>();
        if (appAvailable(packages, PACKAGE)) {
            direct.add(PACKAGE);
            return new Players(direct, launchers, browsers);
        }
        for (String name : new String[]{GBOX_YOUTUBE, GBOX, GSPACE}) {
            if (appAvailable(packages, name)) {
                direct.add(name);
                Intent launcher = packages.getLaunchIntentForPackage(name);
                if (launcher != null) {
                    launchers.add(launcher);
                }
            }
        }
        Intent videoScheme = videoIntent(VIDEO_SCHEME_URL).addCategory(Intent.CATEGORY_BROWSABLE);
        for (ResolveInfo handler : packages.queryIntentActivities(videoScheme, PackageManager.MATCH_DEFAULT_ONLY)) {
            direct.add(handler.activityInfo.packageName);
        }
        // Use general web handlers so a domain-specific app link cannot take over the browser check.
        Intent web = videoIntent("https://example.com/").addCategory(Intent.CATEGORY_BROWSABLE);
        for (ResolveInfo handler : packages.queryIntentActivities(web, PackageManager.MATCH_DEFAULT_ONLY)) {
            browsers.add(handler.activityInfo.packageName);
        }
        ResolveInfo preferred = packages.resolveActivity(web, PackageManager.MATCH_DEFAULT_ONLY);
        if (preferred != null && browsers.remove(preferred.activityInfo.packageName)) {
            Set<String> ordered = new LinkedHashSet<>();
            ordered.add(preferred.activityInfo.packageName);
            ordered.addAll(browsers);
            browsers = ordered;
        }
        return new Players(direct, launchers, browsers);
    }

    private static Intent videoIntent(String url) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(url));
    }

    private static boolean launch(Activity activity, Intent intent) {
        try {
            activity.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            return false;
        }
    }

    static final class Players {
        final Set<String> direct;
        final List<Intent> launchers;
        final Set<String> browsers;

        Players(Set<String> direct, List<Intent> launchers, Set<String> browsers) {
            this.direct = direct;
            this.launchers = launchers;
            this.browsers = browsers;
        }

        Set<String> vpnPackages() {
            Set<String> packages = new LinkedHashSet<>(direct);
            packages.addAll(browsers);
            return packages;
        }
    }

    final List<String> profile;
    final Network network;
    final Players players;
    boolean youtubeUdpOnly;
    volatile boolean launched;
    volatile boolean waitingForLaunchChoice;
    volatile String playerPackage;
    boolean browserPlayback;
    boolean leftApp;
    final CountDownLatch done = new CountDownLatch(1);
    final CountDownLatch restored = new CountDownLatch(1);
    volatile BypassVpnService service;
    volatile boolean ready;
    volatile boolean restoreFailed;
    volatile String status;

    YoutubePlaybackRequest(List<String> profile, Network network) {
        this(profile, network, new Players(Collections.singleton(PACKAGE),
                Collections.emptyList(), Collections.emptySet()));
    }

    YoutubePlaybackRequest(List<String> profile, Network network, Players players) {
        this.profile = new ArrayList<>(profile);
        this.network = network;
        this.players = players;
    }

    boolean openVideo(Activity activity) {
        for (String name : players.direct) {
            if (launch(activity, videoIntent(VIDEO_URL).setPackage(name))
                    || launch(activity, videoIntent(VIDEO_SCHEME_URL).setPackage(name))) {
                playerPackage = name;
                return true;
            }
        }
        return false;
    }

    boolean openBrowser(Activity activity) {
        for (String name : players.browsers) {
            if (launch(activity, videoIntent(VIDEO_URL).setPackage(name))) {
                playerPackage = name;
                browserPlayback = true;
                return true;
            }
        }
        return false;
    }

    boolean openContainer(Activity activity) {
        for (Intent launcher : players.launchers) {
            if (launch(activity, launcher)) {
                playerPackage = launcher.getComponent().getPackageName();
                return true;
            }
        }
        return false;
    }

    synchronized void finish(String status) {
        if (this.status == null) {
            this.status = status;
            done.countDown();
        }
    }
}
