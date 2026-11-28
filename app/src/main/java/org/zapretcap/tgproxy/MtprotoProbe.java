package org.zapretcap.tgproxy;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.SecureRandom;
import java.util.Arrays;

/** Два запроса req_pq_multi на одном соединении с обычным или медиа-маршрутом Telegram. */
public final class MtprotoProbe implements Closeable {
    private static final int TIMEOUT_MS = 15_000;
    private static final int REQUEST = 0xbe7e8ef1;
    private static final int REPLY = 0x05162463;
    private static final SecureRandom RANDOM = new SecureRandom();

    private Socket active;
    private boolean closed;

    public void check(int port, byte[] secret, int dc) throws IOException {
        try (Socket socket = new Socket()) {
            synchronized (this) {
                if (closed) {
                    throw new IOException("Проверка отменена");
                }
                active = socket;
            }
            socket.connect(new InetSocketAddress("127.0.0.1", port), TIMEOUT_MS);
            socket.setSoTimeout(TIMEOUT_MS);
            byte[] init = Mtproto.generateInit(Mtproto.TAG_SECURE, dc, secret);
            byte[] keyAndIv = Arrays.copyOfRange(init, 8, 56);
            Mtproto.AesCtr send = cipher(keyAndIv, secret);
            Mtproto.AesCtr receive = cipher(Mtproto.reversed(keyAndIv), secret);
            send.update(init);
            socket.getOutputStream().write(init);

            DataInputStream input = new DataInputStream(socket.getInputStream());
            long msgId = 0;
            for (int i = 0; i < 2; i++) {
                long millis = System.currentTimeMillis();
                long timestamp = (millis / 1000 << 32) + (millis % 1000 << 32) / 1000;
                msgId = Math.max(timestamp & ~3L, msgId + 4);
                byte[] nonce = new byte[16];
                RANDOM.nextBytes(nonce);
                ByteBuffer frame = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
                frame.putInt(40).putLong(0).putLong(msgId).putInt(20).putInt(REQUEST).put(nonce);
                socket.getOutputStream().write(send.update(frame.array()));

                byte[] header = new byte[4];
                input.readFully(header);
                int length = ByteBuffer.wrap(receive.update(header)).order(ByteOrder.LITTLE_ENDIAN).getInt();
                if (length < 4 || length > 64 * 1024) {
                    throw new IOException("Некорректная длина ответа MTProto");
                }
                byte[] body = new byte[length];
                input.readFully(body);
                verify(receive.update(body), nonce);
            }
        } finally {
            synchronized (this) {
                active = null;
            }
        }
    }

    static void verify(byte[] body, byte[] nonce) throws IOException {
        ByteBuffer reply = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        if (body.length == 4) {
            throw new IOException("Код транспорта MTProto: " + reply.getInt());
        }
        if (body.length < 40 || reply.getLong(0) != 0
                || reply.getInt(16) < 36 || reply.getInt(16) > body.length - 20
                || reply.getInt(20) != REPLY || !Arrays.equals(nonce, Arrays.copyOfRange(body, 24, 40))) {
            throw new IOException("Telegram не вернул ожидаемый ответ resPQ");
        }
    }

    private static Mtproto.AesCtr cipher(byte[] keyAndIv, byte[] secret) {
        return new Mtproto.AesCtr(Mtproto.sha256(Arrays.copyOf(keyAndIv, 32), secret),
                Arrays.copyOfRange(keyAndIv, 32, 48));
    }

    @Override
    public synchronized void close() {
        closed = true;
        Dialer.closeQuietly(active);
    }
}
