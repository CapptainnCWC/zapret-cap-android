package org.zapretcap.app;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/** Forwards one local Cronet connection through the candidate's SOCKS5 UDP association. */
final class MediaUdpRelay implements AutoCloseable {
    private static final int TIMEOUT_MS = 3000;
    private final Socket control;
    private final DatagramSocket client;
    private final DatagramSocket upstream;
    private final InetAddress destination;
    private final int destinationPort;
    private final byte[] prefix;
    private final AtomicLong received = new AtomicLong();
    private volatile InetSocketAddress caller;

    MediaUdpRelay(int socksPort, InetAddress destination) throws IOException {
        this(socksPort, destination, 443);
    }

    MediaUdpRelay(int socksPort, InetAddress destination, int destinationPort) throws IOException {
        this.destination = destination;
        this.destinationPort = destinationPort;
        byte[] ip = destination.getAddress();
        prefix = ByteBuffer.allocate(6 + ip.length)
                .put(new byte[]{0, 0, 0, (byte) (ip.length == 4 ? 1 : 4)})
                .put(ip).putShort((short) destinationPort).array();
        control = new Socket();
        DatagramSocket local = null;
        DatagramSocket remote = null;
        try {
            control.connect(new InetSocketAddress("127.0.0.1", socksPort), TIMEOUT_MS);
            control.setSoTimeout(TIMEOUT_MS);
            DataInputStream status = new DataInputStream(control.getInputStream());
            control.getOutputStream().write(new byte[]{5, 1, 0});
            if (status.readUnsignedShort() != 0x0500) {
                throw new IOException("SOCKS5 authentication refused");
            }
            control.getOutputStream().write(new byte[]{5, 3, 0, 1, 0, 0, 0, 0, 0, 0});
            if (status.readUnsignedShort() != 0x0500 || status.readUnsignedByte() != 0) {
                throw new IOException("SOCKS5 UDP association refused");
            }
            int type = status.readUnsignedByte();
            if (type != 1 && type != 4) {
                throw new IOException("Unsupported SOCKS5 relay address");
            }
            byte[] relayIp = new byte[type == 1 ? 4 : 16];
            status.readFully(relayIp);
            InetAddress relay = InetAddress.getByAddress(relayIp);
            int port = status.readUnsignedShort();
            remote = new DatagramSocket();
            remote.connect(relay.isAnyLocalAddress() ? control.getInetAddress() : relay, port);
            local = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        } catch (IOException | RuntimeException e) {
            if (local != null) {
                local.close();
            }
            if (remote != null) {
                remote.close();
            }
            try {
                control.close();
            } catch (IOException ignored) {
                // Keep the association error.
            }
            throw e;
        }
        client = local;
        upstream = remote;
        start("h3-to-socks", this::forward);
        start("h3-from-socks", this::receive);
    }

    private static void start(String name, Runnable work) {
        Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        thread.start();
    }

    int localPort() {
        return client.getLocalPort();
    }

    long receivedBytes() {
        return received.get();
    }

    private void forward() {
        byte[] input = new byte[65507 - prefix.length];
        DatagramPacket packet = new DatagramPacket(input, input.length);
        byte[] wire = new byte[65507];
        System.arraycopy(prefix, 0, wire, 0, prefix.length);
        DatagramPacket request = new DatagramPacket(wire, wire.length);
        try {
            while (!client.isClosed()) {
                packet.setLength(input.length);
                client.receive(packet);
                InetSocketAddress source = (InetSocketAddress) packet.getSocketAddress();
                if (caller == null) {
                    caller = source;
                }
                if (!caller.equals(source)) {
                    continue;
                }
                System.arraycopy(input, 0, wire, prefix.length, packet.getLength());
                request.setLength(prefix.length + packet.getLength());
                upstream.send(request);
            }
        } catch (IOException ignored) {
            // The HTTP probe observes a timeout if the relay stops.
        }
    }

    private void receive() {
        byte[] data = new byte[65535];
        DatagramPacket packet = new DatagramPacket(data, data.length);
        try {
            while (!upstream.isClosed()) {
                packet.setLength(data.length);
                upstream.receive(packet);
                InetSocketAddress target = caller;
                if (target == null || packet.getLength() < 10 || data[0] != 0 || data[1] != 0 || data[2] != 0
                        || (data[3] != 1 && data[3] != 4)) {
                    continue;
                }
                int size = data[3] == 1 ? 4 : 16;
                int offset = 6 + size;
                if (packet.getLength() <= offset || (ByteBuffer.wrap(data).getShort(4 + size) & 0xffff) != destinationPort
                        || !InetAddress.getByAddress(Arrays.copyOfRange(data, 4, 4 + size)).equals(destination)) {
                    continue;
                }
                int length = packet.getLength() - offset;
                received.addAndGet(length);
                client.send(new DatagramPacket(data, offset, length, target));
            }
        } catch (IOException ignored) {
            // The HTTP probe observes a timeout if the relay stops.
        }
    }

    @Override
    public void close() throws IOException {
        client.close();
        upstream.close();
        control.close();
    }
}
