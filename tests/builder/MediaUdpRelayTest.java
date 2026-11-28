package org.zapretcap.app;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;

public final class MediaUdpRelayTest {
    public static void main(String[] args) throws Exception {
        VpnQuicProbe.Initial request = VpnQuicProbe.makeInitial("www.youtube.com");
        try (MediaUdpRelay relay = new MediaUdpRelay(Integer.parseInt(args[2]), InetAddress.getByName(args[0]),
                Integer.parseInt(args[1])); DatagramSocket client = new DatagramSocket()) {
            client.connect(new InetSocketAddress("127.0.0.1", relay.localPort()));
            client.setSoTimeout(3000);
            client.send(new DatagramPacket(request.datagram, request.datagram.length));
            byte[] data = new byte[8192];
            DatagramPacket reply = new DatagramPacket(data, data.length);
            for (int i = 0; i < 2; i++) {
                reply.setLength(data.length);
                client.receive(reply);
                if (VpnQuicProbe.matchesInitial(data, 0, reply.getLength(), request.sourceId)
                        && relay.receivedBytes() >= reply.getLength()) {
                    System.out.println("MediaUdpRelayTest passed through ciadpi and aioquic");
                    return;
                }
            }
            throw new AssertionError("Missing QUIC reply through the media UDP relay");
        }
    }
}
