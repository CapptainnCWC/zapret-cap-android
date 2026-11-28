package org.zapretcap.app;

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Base64;

public final class VpnQuicProbeTest {
    public static void main(String[] args) throws Exception {
        if (args.length == 3) {
            require(VpnQuicProbe.probe("www.youtube.com", InetAddress.getByName(args[0]),
                    Integer.parseInt(args[1]), Integer.parseInt(args[2])),
                    "The SOCKS5 UDP probe did not receive the local test server's Initial");
            System.out.println("SOCKS5 QUIC probe passed");
            return;
        }
        VpnQuicProbe.Initial first = VpnQuicProbe.makeInitial("www.youtube.com");
        VpnQuicProbe.Initial second = VpnQuicProbe.makeInitial("www.youtube.com");
        if (args.length != 0 && args[0].equals("fixture")) {
            System.out.println(Base64.getEncoder().encodeToString(first.datagram));
            return;
        }
        require(first.datagram.length == 1200, "Wrong Initial datagram size");
        require(!Arrays.equals(first.sourceId, second.sourceId), "Connections reused an ID");
        byte[] response = ByteBuffer.allocate(48).put((byte) 0xc3).putInt(1)
                .put((byte) first.sourceId.length).put(first.sourceId).array();
        require(VpnQuicProbe.matchesInitial(response, 0, response.length, first.sourceId), "Rejected matching response");
        require(!VpnQuicProbe.matchesInitial(response, 0, response.length, second.sourceId), "Accepted unrelated response");
        response[0] = (byte) 0xf0;
        require(!VpnQuicProbe.matchesInitial(response, 0, response.length, first.sourceId), "Accepted a Retry packet");
        System.out.println("VpnQuicProbeTest passed");
    }

    private static void require(boolean predicate, String message) {
        if (!predicate) {
            throw new AssertionError(message);
        }
    }
}
