package org.zapretcap.app;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** A QUIC v1 Initial round trip over the same SOCKS5 UDP interface as the tunnel. */
final class VpnQuicProbe {
    private static final int TIMEOUT = 3000;
    private static final int DATAGRAM_SIZE = 1200;
    private static final byte[] INITIAL_SALT = {
            0x38, 0x76, 0x2c, (byte) 0xf7, (byte) 0xf5, 0x59, 0x34, (byte) 0xb3, 0x4d, 0x17,
            (byte) 0x9a, (byte) 0xe6, (byte) 0xa4, (byte) 0xc8, 0x0c, (byte) 0xad, (byte) 0xcc, (byte) 0xbb, 0x7f, 0x0a
    };
    private static final byte[] SOCKS_GREETING = {5, 1, 0};
    private static final byte[] UDP_ASSOCIATE = {5, 3, 0, 1, 0, 0, 0, 0, 0, 0};
    private static final SecureRandom RANDOM = new SecureRandom();

    static final class Initial {
        final byte[] datagram;
        final byte[] sourceId;

        Initial(byte[] datagram, byte[] sourceId) {
            this.datagram = datagram;
            this.sourceId = sourceId;
        }
    }

    private VpnQuicProbe() {
    }

    static boolean probe(String host, InetAddress address, int socksPort) throws IOException, GeneralSecurityException {
        return probe(host, address, 443, socksPort);
    }

    static boolean probe(String host, InetAddress address, int port, int socksPort)
            throws IOException, GeneralSecurityException {
        Initial initial = makeInitial(host);
        try (Socket control = new Socket(); DatagramSocket udp = new DatagramSocket()) {
            InetAddress relayAddress = address;
            int relayPort = port;
            byte[] datagram = initial.datagram;
            if (socksPort != 0) {
                control.connect(new InetSocketAddress("127.0.0.1", socksPort), TIMEOUT);
                control.setSoTimeout(TIMEOUT);
                DataInputStream input = new DataInputStream(control.getInputStream());
                control.getOutputStream().write(SOCKS_GREETING);
                if (input.readUnsignedShort() != 0x0500) {
                    throw new IOException("SOCKS5 authentication refused");
                }
                control.getOutputStream().write(UDP_ASSOCIATE);
                if (input.readUnsignedShort() != 0x0500 || input.readUnsignedByte() != 0) {
                    throw new IOException("SOCKS5 UDP association refused");
                }
                int size = addressSize(input.readUnsignedByte());
                byte[] relay = new byte[size];
                input.readFully(relay);
                relayAddress = InetAddress.getByAddress(relay);
                if (relayAddress.isAnyLocalAddress()) {
                    relayAddress = control.getInetAddress();
                }
                relayPort = input.readUnsignedShort();
                byte[] destination = address.getAddress();
                ByteBuffer framed = ByteBuffer.allocate(6 + destination.length + datagram.length);
                framed.put(new byte[]{0, 0, 0, (byte) (destination.length == 4 ? 1 : 4)})
                        .put(destination).putShort((short) port).put(datagram);
                datagram = framed.array();
            }
            udp.connect(relayAddress, relayPort);
            udp.send(new DatagramPacket(datagram, datagram.length));
            long deadline = System.nanoTime() + TIMEOUT * 1_000_000L;
            byte[] reply = new byte[8192];
            DatagramPacket packet = new DatagramPacket(reply, reply.length);
            while (System.nanoTime() < deadline) {
                udp.setSoTimeout((int) Math.max(1, (deadline - System.nanoTime()) / 1_000_000L));
                packet.setLength(reply.length);
                udp.receive(packet);
                int offset = socksPort == 0 ? 0 : responseOffset(packet, address, port);
                if (offset >= 0 && matchesInitial(reply, offset, packet.getLength(), initial.sourceId)) {
                    return true;
                }
            }
            return false;
        }
    }

    private static int responseOffset(DatagramPacket packet, InetAddress address, int port) throws IOException {
        byte[] reply = packet.getData();
        if (packet.getLength() < 10 || reply[0] != 0 || reply[1] != 0 || reply[2] != 0
                || (reply[3] != 1 && reply[3] != 4)) {
            return -1;
        }
        int size = addressSize(reply[3]);
        int offset = 6 + size;
        if (packet.getLength() < offset || (ByteBuffer.wrap(reply).getShort(4 + size) & 0xffff) != port) {
            return -1;
        }
        InetAddress origin = InetAddress.getByAddress(Arrays.copyOfRange(reply, 4, 4 + size));
        return origin.equals(address) ? offset : -1;
    }

    private static int addressSize(int type) throws IOException {
        if (type == 1) {
            return 4;
        }
        if (type == 4) {
            return 16;
        }
        throw new IOException("Unexpected SOCKS5 address type " + type);
    }

    static boolean matchesInitial(byte[] packet, int offset, int length, byte[] sourceId) {
        if (offset < 0 || length > packet.length || length - offset < 7 + sourceId.length
                || (packet[offset] & 0xf0) != 0xc0 || ByteBuffer.wrap(packet).getInt(offset + 1) != 1
                || (packet[offset + 5] & 0xff) != sourceId.length) {
            return false;
        }
        for (int i = 0; i < sourceId.length; i++) {
            if (packet[offset + 6 + i] != sourceId[i]) {
                return false;
            }
        }
        return true;
    }

    static Initial makeInitial(String host) throws GeneralSecurityException {
        byte[] destinationId = randomBytes(8);
        byte[] sourceId = randomBytes(8);
        byte[] hello = clientHello(host, sourceId);
        ByteBuffer header = ByteBuffer.allocate(64);
        header.put((byte) 0xc1).putInt(1)
                .put((byte) destinationId.length).put(destinationId)
                .put((byte) sourceId.length).put(sourceId).put((byte) 0);
        int pnOffset = header.position() + 2;
        int headerLength = pnOffset + 2;
        int payloadLength = DATAGRAM_SIZE - headerLength - 16;
        header.putShort((short) (0x4000 | (2 + payloadLength + 16))).putShort((short) 0);
        byte[] associatedData = Arrays.copyOf(header.array(), headerLength);
        ByteBuffer plaintext = ByteBuffer.allocate(payloadLength);
        plaintext.put((byte) 6).put((byte) 0).putShort((short) (0x4000 | hello.length)).put(hello);

        byte[] initialSecret = hmac(INITIAL_SALT, destinationId);
        byte[] clientSecret = expand(initialSecret, "client in", 32);
        Cipher aead = Cipher.getInstance("AES/GCM/NoPadding");
        aead.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(expand(clientSecret, "quic key", 16), "AES"),
                new GCMParameterSpec(128, expand(clientSecret, "quic iv", 12)));
        aead.updateAAD(associatedData);
        byte[] encrypted = aead.doFinal(plaintext.array());
        byte[] datagram = ByteBuffer.allocate(DATAGRAM_SIZE).put(associatedData).put(encrypted).array();
        Cipher headerCipher = Cipher.getInstance("AES/ECB/NoPadding");
        headerCipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(expand(clientSecret, "quic hp", 16), "AES"));
        byte[] mask = headerCipher.doFinal(datagram, pnOffset + 4, 16);
        datagram[0] ^= (byte) (mask[0] & 0x0f);
        datagram[pnOffset] ^= mask[1];
        datagram[pnOffset + 1] ^= mask[2];
        return new Initial(datagram, sourceId);
    }

    private static byte[] clientHello(String host, byte[] sourceId) throws GeneralSecurityException {
        byte[] name = host.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream extensions = new ByteArrayOutputStream();
        extension(extensions, 0, ByteBuffer.allocate(5 + name.length).putShort((short) (3 + name.length))
                .put((byte) 0).putShort((short) name.length).put(name).array());
        extension(extensions, 10, new byte[]{0, 2, 0, 23}); // secp256r1
        extension(extensions, 13, new byte[]{0, 6, 4, 3, 8, 4, 8, 7});
        extension(extensions, 16, new byte[]{0, 3, 2, 'h', '3'});
        extension(extensions, 43, new byte[]{2, 3, 4});  // TLS 1.3
        extension(extensions, 51, keyShare());
        extension(extensions, 57, ByteBuffer.allocate(2 + sourceId.length)
                .put((byte) 0x0f).put((byte) sourceId.length).put(sourceId).array());
        byte[] fields = extensions.toByteArray();
        ByteBuffer body = ByteBuffer.allocate(43 + fields.length);
        body.putShort((short) 0x0303).put(randomBytes(32)).put((byte) 0)
                .putShort((short) 2).putShort((short) 0x1301)
                .put((byte) 1).put((byte) 0).putShort((short) fields.length).put(fields);
        return ByteBuffer.allocate(4 + body.position()).putInt(0x01000000 | body.position())
                .put(body.array(), 0, body.position()).array();
    }

    private static byte[] keyShare() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        ECPublicKey key = (ECPublicKey) generator.generateKeyPair().getPublic();
        return ByteBuffer.allocate(71).putShort((short) 69).putShort((short) 23).putShort((short) 65).put((byte) 4)
                .put(coordinate(key.getW().getAffineX())).put(coordinate(key.getW().getAffineY())).array();
    }

    private static byte[] coordinate(BigInteger value) {
        byte[] encoded = value.toByteArray();
        byte[] padded = new byte[32];
        int size = Math.min(encoded.length, padded.length);
        System.arraycopy(encoded, encoded.length - size, padded, padded.length - size, size);
        return padded;
    }

    private static void extension(ByteArrayOutputStream out, int type, byte[] data) {
        byte[] header = ByteBuffer.allocate(4).putShort((short) type).putShort((short) data.length).array();
        out.write(header, 0, header.length);
        out.write(data, 0, data.length);
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static byte[] expand(byte[] secret, String label, int size) throws GeneralSecurityException {
        byte[] fullLabel = ("tls13 " + label).getBytes(StandardCharsets.US_ASCII);
        byte[] info = ByteBuffer.allocate(5 + fullLabel.length).putShort((short) size)
                .put((byte) fullLabel.length).put(fullLabel).put((byte) 0).put((byte) 1).array();
        return Arrays.copyOf(hmac(secret, info), size);
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }
}
