package com.dosland.emu;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/**
 * Tests the network: the gateway's protocols (ARP, ping, DNS, UDP, TCP) driven frame by frame
 * through NetCard, then a DOS program that uses the packet driver (NETDRV.COM) end to end.
 *
 * Usage: NetTest <MS-DOS floppy image> <C: image with MS-DOS>
 * Needs NETTEST.COM and NETDRV.COM in the working directory (assemble from tools/).
 */
public final class NetTest {

    private static int passes;
    private static int failures;

    static void check(String name, boolean ok) {
        if (ok) passes++;
        else failures++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + name);
    }

    // ---- frame builders (independent of the gateway's own code) ---------------------

    static final byte[] GUEST_MAC = NetCard.MAC;
    static final byte[] GW_MAC = NetStack.GATEWAY_MAC;
    static final int GUEST_IP = NetStack.ip(10, 0, 2, 15);
    static final int GW_IP = NetStack.ip(10, 0, 2, 2);
    static final int DNS_IP = NetStack.ip(10, 0, 2, 3);

    static byte[] frame(byte[] dst, int type, byte[] payload) {
        byte[] f = new byte[14 + payload.length];
        System.arraycopy(dst, 0, f, 0, 6);
        System.arraycopy(GUEST_MAC, 0, f, 6, 6);
        f[12] = (byte) (type >> 8);
        f[13] = (byte) type;
        System.arraycopy(payload, 0, f, 14, payload.length);
        return f;
    }

    static void put16(byte[] b, int o, int v) {
        b[o] = (byte) (v >> 8);
        b[o + 1] = (byte) v;
    }

    static void put32(byte[] b, int o, long v) {
        put16(b, o, (int) (v >> 16));
        put16(b, o + 2, (int) v);
    }

    static int get16(byte[] b, int o) {
        return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF);
    }

    static long get32(byte[] b, int o) {
        return ((long) get16(b, o) << 16 | get16(b, o + 2)) & 0xFFFFFFFFL;
    }

    static byte[] ipv4(int src, int dst, int proto, byte[] payload) {
        byte[] p = new byte[20 + payload.length];
        p[0] = 0x45;
        put16(p, 2, p.length);
        put16(p, 4, 0x4242);
        put16(p, 6, 0x4000);
        p[8] = 64;
        p[9] = (byte) proto;
        put32(p, 12, src);
        put32(p, 16, dst);
        put16(p, 10, onesComplement(sum(p, 0, 20, 0)));
        System.arraycopy(payload, 0, p, 20, payload.length);
        return p;
    }

    /** TCP or UDP segment with a correct checksum over the pseudo-header. */
    static byte[] segment(int src, int dst, int proto, byte[] seg) {
        int check = onesComplement(sum(seg, 0, seg.length, pseudo(src, dst, proto, seg.length)));
        int off = proto == 6 ? 16 : 6;
        put16(seg, off, check == 0 && proto == 17 ? 0xFFFF : check);
        return seg;
    }

    static byte[] tcp(int sport, int dport, long seq, long ack, int flags, byte[] data) {
        byte[] d = data == null ? new byte[0] : data;
        byte[] s = new byte[20 + d.length];
        put16(s, 0, sport);
        put16(s, 2, dport);
        put32(s, 4, seq);
        put32(s, 8, ack);
        s[12] = 0x50;
        s[13] = (byte) flags;
        put16(s, 14, 65535);
        System.arraycopy(d, 0, s, 20, d.length);
        return s;
    }

    static byte[] udp(int sport, int dport, byte[] data) {
        byte[] s = new byte[8 + data.length];
        put16(s, 0, sport);
        put16(s, 2, dport);
        put16(s, 4, s.length);
        System.arraycopy(data, 0, s, 8, data.length);
        return s;
    }

    static byte[] arpRequest(int target) {
        byte[] a = new byte[28];
        put16(a, 0, 1);
        put16(a, 2, 0x0800);
        a[4] = 6;
        a[5] = 4;
        put16(a, 6, 1);
        System.arraycopy(GUEST_MAC, 0, a, 8, 6);
        put32(a, 14, GUEST_IP);
        put32(a, 24, target);
        return frame(new byte[] {-1, -1, -1, -1, -1, -1}, 0x0806, a);
    }

    static byte[] dnsQuery(int id, String name) {
        String[] labels = name.split("\\.");
        int n = 12;
        for (String l : labels) n += 1 + l.length();
        n += 1 + 4;                                 // root label, type, class
        byte[] q = new byte[n];
        put16(q, 0, id);
        put16(q, 2, 0x0100);
        put16(q, 4, 1);
        int p = 12;
        for (String l : labels) {
            q[p++] = (byte) l.length();
            byte[] lb = l.getBytes(StandardCharsets.ISO_8859_1);
            System.arraycopy(lb, 0, q, p, lb.length);
            p += lb.length;
        }
        q[p++] = 0;
        put16(q, p, 1);
        put16(q, p + 2, 1);
        return q;
    }

    static int sum(byte[] b, int off, int len, long acc) {
        long s = acc;
        int i = off;
        int end = off + len;
        for (; i + 1 < end; i += 2) s += ((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF);
        if (i < end) s += (b[i] & 0xFF) << 8;
        return (int) s;
    }

    static long pseudo(int src, int dst, int proto, int len) {
        return (src >>> 16) + (src & 0xFFFF) + (dst >>> 16) + (dst & 0xFFFF) + proto + len;
    }

    static int onesComplement(long acc) {
        long s = acc;
        while ((s >>> 16) != 0) s = (s & 0xFFFF) + (s >>> 16);
        return (int) (~s) & 0xFFFF;
    }

    /** True if the checksum fields of a received IPv4 packet are right. */
    static boolean ipChecksumOk(byte[] f) {
        return onesComplement(sum(f, 14, 20, 0)) == 0;
    }

    static boolean segmentChecksumOk(byte[] f, int proto) {
        int src = (int) get32(f, 26);
        int dst = (int) get32(f, 30);
        int len = get16(f, 16) - 20;
        return onesComplement(sum(f, 34, len, pseudo(src, dst, proto, len))) == 0;
    }

    // ---- waiting for what the gateway sends back ----------------------------------

    /** The next frame the gateway queued, or null after ms milliseconds. */
    static byte[] next(NetCard card, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            byte[] f = card.take();
            if (f != null) return f;
            Thread.sleep(5);
        }
        return null;
    }

    /** The next TCP frame carrying exactly these flags, skipping others. */
    static byte[] nextTcp(NetCard card, int flags, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            byte[] f = next(card, end - System.currentTimeMillis());
            if (f == null) return null;
            if (f.length >= 54 && get16(f, 12) == 0x0800 && (f[23] & 0xFF) == 6 && (f[47] & 0xFF) == flags) {
                return f;
            }
        }
        return null;
    }

    /** The next UDP frame, skipping others. */
    static byte[] nextUdp(NetCard card, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            byte[] f = next(card, end - System.currentTimeMillis());
            if (f == null) return null;
            if (f.length >= 42 && get16(f, 12) == 0x0800 && (f[23] & 0xFF) == 17) return f;
        }
        return null;
    }

    // ---- protocol tests --------------------------------------------------------------

    static void protocolTests() throws Exception {
        NetCard card = new NetCard();
        try {
            // ARP for the gateway
            card.transmit(arpRequest(GW_IP));
            byte[] arp = next(card, 2000);
            check("ARP: the gateway answers for 10.0.2.2",
                    arp != null && get16(arp, 12) == 0x0806 && get16(arp, 20) == 2
                            && Arrays.equals(Arrays.copyOfRange(arp, 22, 28), GW_MAC)
                            && get32(arp, 28) == GW_IP);

            // ARP for somebody else gets no answer
            card.transmit(arpRequest(NetStack.ip(10, 0, 2, 99)));
            check("ARP: other addresses are not answered", next(card, 300) == null);

            // ping the gateway
            byte[] echo = {8, 0, 0, 0, 0x12, 0x34, 0, 7, 'a', 'b', 'c', 'd'};
            put16(echo, 2, onesComplement(sum(echo, 0, echo.length, 0)));
            card.transmit(frame(GW_MAC, 0x0800, ipv4(GUEST_IP, GW_IP, 1, echo)));
            byte[] pong = next(card, 2000);
            check("ICMP: the gateway answers ping with the same id and data",
                    pong != null && get16(pong, 12) == 0x0800 && (pong[34] & 0xFF) == 0
                            && pong[38] == 0x12 && pong[39] == 0x34 && pong[41] == 7
                            && pong[44] == 'c' && ipChecksumOk(pong)
                            && onesComplement(sum(pong, 34, pong.length - 34, 0)) == 0);

            // DNS through the phone's resolver
            card.transmit(frame(GW_MAC, 0x0800, ipv4(GUEST_IP, DNS_IP, 17,
                    segment(GUEST_IP, DNS_IP, 17, udp(4000, 53, dnsQuery(0x1234, "localhost"))))));
            byte[] dns = nextUdp(card, 5000);
            check("DNS: localhost resolves to 127.0.0.1",
                    dns != null && get16(dns, 34) == 53 && get16(dns, 36) == 4000
                            && get16(dns, 42) == 0x1234 && get16(dns, 48) == 1
                            && dns[dns.length - 4] == 127 && dns[dns.length - 1] == 1
                            && segmentChecksumOk(dns, 17));

            // DNS for a name that does not exist
            card.transmit(frame(GW_MAC, 0x0800, ipv4(GUEST_IP, DNS_IP, 17,
                    segment(GUEST_IP, DNS_IP, 17, udp(4001, 53, dnsQuery(0x4321, "no-such-host.invalid"))))));
            byte[] nx = nextUdp(card, 5000);
            check("DNS: an unknown name gets NXDOMAIN",
                    nx != null && (nx[45] & 0x0F) == 3 && get16(nx, 48) == 0);

            // UDP to a host socket and back
            DatagramSocket server = new DatagramSocket(0, InetAddress.getLoopbackAddress());
            Thread echoThread = new Thread(() -> {
                try {
                    byte[] buf = new byte[512];
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    server.receive(p);
                    server.send(new DatagramPacket(p.getData(), p.getLength(), p.getSocketAddress()));
                } catch (Exception ignored) {
                    // the test reports the missing reply
                }
            });
            echoThread.start();
            byte[] hello = "udp-hello".getBytes(StandardCharsets.ISO_8859_1);
            card.transmit(frame(GW_MAC, 0x0800, ipv4(GUEST_IP, NetStack.ip(127, 0, 0, 1), 17,
                    segment(GUEST_IP, NetStack.ip(127, 0, 0, 1), 17, udp(6000, server.getLocalPort(), hello)))));
            byte[] back = nextUdp(card, 5000);
            check("UDP: the host's reply comes back to the guest's port",
                    back != null && get16(back, 34) == server.getLocalPort() && get16(back, 36) == 6000
                            && Arrays.equals(Arrays.copyOfRange(back, 42, back.length), hello)
                            && segmentChecksumOk(back, 17));
            server.close();

            // TCP: a connection to a host server, then data both ways and a close
            ServerSocket listen = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
            int port = listen.getLocalPort();
            long guestSeq = 1000;
            card.transmit(frame(GW_MAC, 0x0800, ipv4(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6,
                    segment(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6, tcp(5000, port, guestSeq, 0, 0x02, null)))));
            byte[] synack = nextTcp(card, 0x12, 5000);
            check("TCP: the gateway answers SYN with SYN-ACK acknowledging it",
                    synack != null && get32(synack, 42) == guestSeq + 1 && segmentChecksumOk(synack, 6));
            long isn = synack == null ? 0 : get32(synack, 38);
            Socket accepted = null;
            try {
                listen.setSoTimeout(5000);
                accepted = listen.accept();
            } catch (Exception e) {
                accepted = null;
            }
            check("TCP: the host server accepts the connection", accepted != null);

            if (synack != null && accepted != null) {
                long ourNext = isn + 1;
                card.transmit(frame(GW_MAC, 0x0800, ipv4(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6,
                        segment(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6, tcp(5000, port, guestSeq + 1, ourNext, 0x10, null)))));
                byte[] hi = "hello".getBytes(StandardCharsets.ISO_8859_1);
                card.transmit(frame(GW_MAC, 0x0800, ipv4(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6,
                        segment(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6, tcp(5000, port, guestSeq + 1, ourNext, 0x18, hi)))));
                byte[] got = new byte[5];
                accepted.setSoTimeout(5000);
                InputStream in = accepted.getInputStream();
                int read = 0;
                while (read < got.length) {
                    int n = in.read(got, read, got.length - read);
                    if (n < 0) break;
                    read += n;
                }
                check("TCP: guest data reaches the host", Arrays.equals(got, hi));

                byte[] ackHi = nextTcp(card, 0x10, 5000);
                check("TCP: the gateway acknowledges the guest's data",
                        ackHi != null && get32(ackHi, 42) == guestSeq + 1 + hi.length);

                OutputStream out = accepted.getOutputStream();
                out.write("world".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                byte[] toGuest = nextTcp(card, 0x18, 5000);
                check("TCP: host data reaches the guest in order",
                        toGuest != null && get32(toGuest, 38) == ourNext
                                && Arrays.equals(Arrays.copyOfRange(toGuest, 54, toGuest.length),
                                        "world".getBytes(StandardCharsets.ISO_8859_1))
                                && segmentChecksumOk(toGuest, 6));
                long afterWorld = ourNext + 5;
                long guestNext = guestSeq + 1 + hi.length;
                card.transmit(frame(GW_MAC, 0x0800, ipv4(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6,
                        segment(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6, tcp(5000, port, guestNext, afterWorld, 0x10, null)))));

                // the guest closes; the host sees end of file
                card.transmit(frame(GW_MAC, 0x0800, ipv4(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6,
                        segment(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6, tcp(5000, port, guestNext, afterWorld, 0x11, null)))));
                check("TCP: the guest's close reaches the host as end of file", in.read() == -1);
                byte[] finAck = nextTcp(card, 0x10, 5000);
                check("TCP: the gateway acknowledges the guest's FIN",
                        finAck != null && get32(finAck, 42) == guestNext + 1);

                // the host closes: the guest gets FIN
                accepted.close();
                byte[] fin = nextTcp(card, 0x11, 5000);
                check("TCP: the host's close reaches the guest as FIN", fin != null);
            }
            listen.close();

            // TCP to a port nobody listens on is refused with a reset
            card.transmit(frame(GW_MAC, 0x0800, ipv4(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6,
                    segment(GUEST_IP, NetStack.ip(127, 0, 0, 1), 6, tcp(5001, 1, 500, 0, 0x02, null)))));
            byte[] rst = nextTcp(card, 0x14, 5000);
            check("TCP: a refused connection gets a reset", rst != null);
        } finally {
            card.close();
        }
    }

    // ---- the DOS program ----------------------------------------------------------------

    static String screen(Machine m) {
        StringBuilder sb = new StringBuilder();
        int cols = m.columns(), rows = m.rows();
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) sb.append((char) m.textChar(r * cols + c));
            sb.append('\n');
        }
        return sb.toString();
    }

    static void dosTest(String floppyPath, String cPath) throws Exception {
        File hard = new File("nettest-c.img");
        Files.copy(new File(cPath).toPath(), hard.toPath(), StandardCopyOption.REPLACE_EXISTING);
        DiskImage h = DiskImage.ofFile(hard);
        byte[] netdrv = Files.readAllBytes(new File("NETDRV.COM").toPath());
        NetDriver.install(h, netdrv);
        Fat16Volume v = Fat16Volume.open(h);
        v.write("DOS", "NETTEST.COM", Files.readAllBytes(new File("NETTEST.COM").toPath()));
        String auto = new String(v.read("AUTOEXEC.BAT"), StandardCharsets.ISO_8859_1);
        v.write("", "AUTOEXEC.BAT", (auto + "NETTEST\r\n").getBytes(StandardCharsets.ISO_8859_1));
        h.close();

        Machine dm = new Machine(DiskImage.ofFile(new File(floppyPath)), DiskImage.ofFile(hard));
        boolean done = false;
        for (long spent = 0; spent < 1_500_000_000L && dm.fatalError() == null; spent += 100_000) {
            dm.run(100_000);
            String s = screen(dm);
            if (s.contains("DNS OK") || s.contains("DNS FAIL") || s.contains("ARP FAIL")
                    || s.contains("No packet driver") || s.contains("refused access")) {
                done = true;
                break;
            }
        }
        String s = screen(dm);
        check("DOS: NETDRV installs at INT 60h", s.contains("packet driver installed"));
        check("DOS: the packet driver answers ARP for the gateway (ARP OK)", s.contains("ARP OK"));
        check("DOS: a DNS query through the driver gets an answer (DNS OK)", s.contains("DNS OK"));
        if (!done || !s.contains("OK")) System.out.println(s);
        dm.close();
        hard.delete();
    }

    public static void main(String[] args) throws Exception {
        protocolTests();
        if (args.length >= 2) {
            dosTest(args[0], args[1]);
        } else {
            System.out.println("SKIP  DOS tests (give the floppy and C: images)");
        }
        System.out.println(failures == 0 ? "ALL PASSED (" + passes + ")" : failures + " FAILED, " + passes + " passed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
