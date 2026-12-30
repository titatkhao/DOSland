package com.dosland.emu;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

/** One UDP conversation between a guest port and a host address, relayed through a host socket. */
final class UdpFlow {

    final String key;
    final int guestPort;
    final int remoteIp;
    final int remotePort;
    final DatagramSocket sock;
    volatile boolean dead;

    UdpFlow(String key, int guestPort, int remoteIp, int remotePort) throws IOException {
        this.key = key;
        this.guestPort = guestPort;
        this.remoteIp = remoteIp;
        this.remotePort = remotePort;
        this.sock = new DatagramSocket();
    }

    /** Sends one datagram from the guest to the host. A failure is left for the guest to retry. */
    void send(byte[] data) {
        try {
            InetAddress to = InetAddress.getByAddress(NetStack.addr(remoteIp));
            sock.send(new DatagramPacket(data, data.length, to, remotePort));
        } catch (IOException ignored) {
            // the host refused it; UDP does not promise delivery
        }
    }

    void close() {
        dead = true;
        sock.close();
    }
}
