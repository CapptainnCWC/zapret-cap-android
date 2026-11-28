"""Exercise the Java UDP probe against aioquic through the bundled ciadpi built for Linux."""
import socket
import subprocess
import sys
import threading
import time
from datetime import datetime, timedelta, timezone

from aioquic.buffer import Buffer
from aioquic.quic.configuration import QuicConfiguration
from aioquic.quic.connection import QuicConnection
from aioquic.quic.packet import pull_quic_header
from cryptography import x509
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID


def test(java, classes, ciadpi, test_class="VpnQuicProbeTest"):
    address = "127.19.86.199"
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "www.youtube.com")])
    key = ec.generate_private_key(ec.SECP256R1())
    now = datetime.now(timezone.utc)
    certificate = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
                   .serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(days=1))
                   .not_valid_after(now + timedelta(days=1)).sign(key, hashes.SHA256()))
    config = QuicConfiguration(is_client=False, alpn_protocols=["h3"], certificate=certificate, private_key=key)

    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        udp.bind((address, 0))
        destination_port = udp.getsockname()[1]
        udp.settimeout(4)
        errors = []

        def respond():
            try:
                data, peer = udp.recvfrom(8192)
                header = pull_quic_header(Buffer(data=data), host_cid_length=8)
                server = QuicConnection(configuration=config, original_destination_connection_id=header.destination_cid)
                server.receive_datagram(data, peer, now=1.0)
                responses = server.datagrams_to_send(now=1.0)
                assert server.tls.alpn_negotiated == "h3" and responses
                unrelated = bytearray(responses[0][0])
                unrelated[6] ^= 1
                udp.sendto(unrelated, peer)
                for reply, destination in responses:
                    udp.sendto(reply, destination)
            except Exception as error:
                errors.append(error)

        with socket.socket() as reservation:
            reservation.bind(("127.0.0.1", 0))
            port = reservation.getsockname()[1]
        engine = subprocess.Popen([ciadpi, "-i", "127.0.0.1", "-p", str(port), "-K", "u", "-V", str(destination_port)])
        try:
            for _ in range(30):
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=0.1):
                        break
                except OSError:
                    time.sleep(0.05)
            thread = threading.Thread(target=respond)
            thread.start()
            subprocess.run([java, "-cp", classes, f"org.zapretcap.app.{test_class}", address, str(destination_port), str(port)],
                           check=True, timeout=8)
            thread.join(timeout=5)
            assert not thread.is_alive() and not errors, errors
        finally:
            engine.terminate()
            engine.wait(timeout=3)


if __name__ == "__main__":
    test(*sys.argv[1:])
