package org.zapretcap.tgproxy;

import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.concurrent.ThreadLocalRandom;

/** Временный слушающий сокет на loopback для пробных экземпляров. */
public final class LocalTestListener {
    private static final int ATTEMPTS = 8;

    private LocalTestListener() {
    }

    public static ServerSocket open(int backlog) throws IOException {
        return open(0, backlog);
    }

    static ServerSocket open(int preferredPort, int backlog) throws IOException {
        int port = preferredPort;
        for (int attempt = 1; ; attempt++) {
            ServerSocket socket = new ServerSocket();
            try {
                socket.bind(new InetSocketAddress("127.0.0.1", port), backlog);
                return socket;
            } catch (IOException | RuntimeException failure) {
                Dialer.closeQuietly(socket);
                if (!(failure instanceof BindException) || attempt == ATTEMPTS) {
                    throw failure;
                }
                port = ThreadLocalRandom.current().nextInt(20000, 61000);
            }
        }
    }
}
