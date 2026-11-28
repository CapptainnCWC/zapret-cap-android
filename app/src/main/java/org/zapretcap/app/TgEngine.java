package org.zapretcap.app;

import android.content.Context;
import android.util.Log;

import org.zapretcap.tgproxy.Dialer;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

final class TgEngine {
    private static final String TAG = "ZapretCapTg";
    static final String DIRECT = "";
    private static final long RESTART_DELAY_MS = 2000;

    private TgRouteProfile.Running running;

    synchronized void start(Context context) {
        stop();
        String strategy = TgProxySettings.strategy(context);
        if (DIRECT.equals(strategy)) {
            return;
        }
        try {
            Data.extract(context);
            Data.applyLists(context);
            TgRouteProfile profile = TgRouteProfile.load(context, NetKind.current(context), strategy);
            TgRouteProfile.Running next = profile.start(context);
            running = next;
            Dialer.setSocksPorts(next.fallback, next.ports);
            for (ConfigTester.Engine engine : next.engines.values()) {
                watch(context, next, engine);
            }
        } catch (IOException | RuntimeException failure) {
            Log.w(TAG, "Движок прокси не запустился: " + failure.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    synchronized void stop() {
        TgRouteProfile.Running old = running;
        running = null;
        Dialer.setSocksPort(0);
        if (old != null) {
            try {
                old.close();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void watch(Context context, TgRouteProfile.Running owner, ConfigTester.Engine engine) {
        Thread thread = new Thread(() -> {
            try {
                engine.process.waitFor();
                synchronized (this) {
                    if (running != owner) {
                        return;
                    }
                    Map<Integer, Integer> ports = new LinkedHashMap<>();
                    owner.ports.forEach((dc, port) -> ports.put(dc, active(owner, port)));
                    Dialer.setSocksPorts(active(owner, owner.fallback), ports);
                }
                Thread.sleep(RESTART_DELAY_MS);
                synchronized (this) {
                    if (running == owner) {
                        Log.w(TAG, "Движок прокси завершился, перезапуск");
                        start(context);
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "tg-engine-watch");
        thread.setDaemon(true);
        thread.start();
    }
    private static int active(TgRouteProfile.Running owner, int port) {
        for (ConfigTester.Engine engine : owner.engines.values()) {
            if (engine.port == port) {
                return Data.isAlive(engine.process) ? port : 0;
            }
        }
        return port;
    }

}
