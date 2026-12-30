package com.dosland.emu;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * The host side of the guest's network, a gateway at 10.0.2.2 with a DNS proxy at 10.0.2.3
 * (the same layout as QEMU's user networking). It answers ARP and ping, relays UDP, resolves
 * names with the phone's own resolver, and carries each TCP connection over a real socket.
 *
 * The link between the guest and this gateway is in memory and never loses frames, so TCP
 * needs no retransmission here. Sequence numbers, acknowledgements and the guest's receive
 * window are still kept exactly, so the guest's own TCP stack sees a normal peer.
 *
 * Locking: every method that touches connection state runs under this object's lock. Socket
 * reads and writes run on their own threads and take the lock only to hand data across.
 */
final class NetStack {

    static final int GATEWAY_IP = ip(10, 0, 2, 2);
    static final int DNS_IP = ip(10, 0, 2, 3);
    static final byte[] GATEWAY_MAC = {0x52, 0x55, 0x0A, 0x00, 0x02, 0x02};

    /** Marks the end of the guest's data: the host output is closed. Compared by identity. */
    static final byte[] EOF = new byte[0];

    private static final int MSS = 1460;
    private static final int MAX_UDP_PAYLOAD = 1472;
    private static final long SEQ_MASK = 0xFFFFFFFFL;
    private static final int WINDOW = 65535;
    private static final int MAX_TCP = 128;
    private static final int MAX_UDP = 64;
    private static final byte[] MSS_OPTION = {2, 4, 0x05, (byte) 0xB4};

    private final NetCard card;
    private byte[] guestMac = {-1, -1, -1, -1, -1, -1};
    private int guestIp = ip(10, 0, 2, 15);
    private int ipId = 1;
    /** Bumped on reset, so threads started before it do nothing afterwards. */
    private int epoch;
    private boolean closed;
    private final Map<String, TcpConn> tcp = new HashMap<>();
    private final Map<String, UdpFlow> udp = new HashMap<>();

    NetStack(NetCard card) {
        this.card = card;
    }

    // ---- entry point from the guest --------------------------------------------

    /** A frame the guest sent. */
    synchronized void fromGuest(byte[] f) {
        if (closed || f.length < 14) return;
        System.arraycopy(f, 6, guestMac, 0, 6);
        int type = u16(f, 12);
        if (type == 0x0806) {
            arp(f);
        } else if (type == 0x0800) {
            ipv4(f);
        }
    }

    // ---- ARP ---------------------------------------------------------------------

    private void arp(byte[] f) {
        if (f.length < 42 || u16(f, 20) != 1) return;          // requests only
        int target = i32(f, 38);
        if (target != GATEWAY_IP && target != DNS_IP) return;
        byte[] r = new byte[42];
        System.arraycopy(f, 6, r, 0, 6);                       // to the asker
        System.arraycopy(GATEWAY_MAC, 0, r, 6, 6);
        put16(r, 12, 0x0806);
        put16(r, 14, 1);                                       // Ethernet
        put16(r, 16, 0x0800);                                  // IPv4
        r[18] = 6;
        r[19] = 4;
        put16(r, 20, 2);                                       // reply
        System.arraycopy(GATEWAY_MAC, 0, r, 22, 6);
        put32(r, 28, target);
        System.arraycopy(f, 22, r, 32, 6);
        put32(r, 38, i32(f, 28));
        card.deliver(r);
    }

    // ---- IPv4 ----------------------------------------------------------------------

    private void ipv4(byte[] f) {
        if (f.length < 34 || (f[14] & 0xF0) != 0x40) return;
        int ihl = (f[14] & 0xF) * 4;
        if (ihl < 20 || 14 + ihl > f.length) return;
        int end = Math.min(f.length, 14 + u16(f, 16));
        if ((u16(f, 20) & 0x3FFF) != 0) return;                // fragments are not reassembled
        int proto = f[23] & 0xFF;
        int src = i32(f, 26);
        int dst = i32(f, 30);
        if (src != 0) guestIp = src;
        int p = 14 + ihl;
        if (end < p) return;
        switch (proto) {
            case 1:
                icmp(dst, f, p, end);
                break;
            case 6:
                tcpSegment(src, dst, f, p, end);
                break;
            case 17:
                udp(dst, f, p, end);
                break;
            default:
                break;
        }
    }

    /** Sends an IPv4 packet to the guest. */
    private void sendIp(int srcIp, int dstIp, int proto, byte[] payload) {
        byte[] f = new byte[34 + payload.length];
        System.arraycopy(guestMac, 0, f, 0, 6);
        System.arraycopy(GATEWAY_MAC, 0, f, 6, 6);
        put16(f, 12, 0x0800);
        f[14] = 0x45;
        put16(f, 16, 20 + payload.length);
        put16(f, 18, ipId++ & 0xFFFF);
        put16(f, 20, 0x4000);                                  // don't fragment
        f[22] = 64;                                            // time to live
        f[23] = (byte) proto;
        put32(f, 26, srcIp);
        put32(f, 30, dstIp);
        put16(f, 24, fold(sum(f, 14, 20, 0)));
        System.arraycopy(payload, 0, f, 34, payload.length);
        card.deliver(f);
    }

    // ---- ICMP: echo (ping) -------------------------------------------------------

    private void icmp(int dst, byte[] f, int p, int end) {
        if (end - p < 8 || (f[p] & 0xFF) != 8) return;         // echo requests only
        byte[] req = Arrays.copyOfRange(f, p, end);
        if (dst == GATEWAY_IP || dst == DNS_IP) {
            echoReply(dst, req);
            return;
        }
        int ep = epoch;
        new Thread(() -> pingHost(dst, req, ep), "ping").start();
    }

    private void pingHost(int dst, byte[] req, int ep) {
        boolean up;
        try {
            up = InetAddress.getByAddress(addr(dst)).isReachable(3000);
        } catch (IOException e) {
            up = false;
        }
        if (!up) return;
        synchronized (this) {
            if (!closed && ep == epoch) echoReply(dst, req);
        }
    }

    private void echoReply(int from, byte[] req) {
        byte[] r = req.clone();
        r[0] = 0;                                              // echo reply
        r[2] = 0;
        r[3] = 0;
        put16(r, 2, fold(sum(r, 0, r.length, 0)));
        sendIp(from, guestIp, 1, r);
    }

    // ---- UDP ---------------------------------------------------------------------

    private void udp(int dst, byte[] f, int p, int end) {
        if (end - p < 8) return;
        int sport = u16(f, p);
        int dport = u16(f, p + 2);
        int dataEnd = Math.min(end, p + u16(f, p + 4));
        if (dataEnd < p + 8) return;
        byte[] data = Arrays.copyOfRange(f, p + 8, dataEnd);
        if (dst == DNS_IP && dport == 53) {
            dnsQuery(sport, data);
            return;
        }
        udpForward(sport, dst, dport, data);
    }

    private void udpForward(int guestPort, int dst, int dport, byte[] data) {
        String key = "u" + guestPort + ">" + dst + ":" + dport;
        UdpFlow flow = udp.get(key);
        if (flow == null) {
            if (udp.size() >= MAX_UDP) {
                Iterator<UdpFlow> it = udp.values().iterator();
                it.next().close();
                it.remove();
            }
            try {
                flow = new UdpFlow(key, guestPort, dst, dport);
            } catch (IOException e) {
                return;
            }
            udp.put(key, flow);
            UdpFlow started = flow;
            int ep = epoch;
            new Thread(() -> udpReceive(started, ep), "udp-recv").start();
        }
        flow.send(data);
    }

    /** Copies datagrams from a host socket back to the guest until the flow closes. */
    private void udpReceive(UdpFlow flow, int ep) {
        while (!flow.dead) {
            byte[] buf = new byte[MAX_UDP_PAYLOAD];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                flow.sock.receive(p);
            } catch (IOException e) {
                return;
            }
            byte[] data = Arrays.copyOf(p.getData(), p.getLength());
            synchronized (this) {
                if (closed || flow.dead || ep != epoch) return;
                sendUdp(flow.remoteIp, guestIp, flow.remotePort, flow.guestPort, data);
            }
        }
    }

    private void sendUdp(int srcIp, int dstIp, int srcPort, int dstPort, byte[] data) {
        if (data.length > MAX_UDP_PAYLOAD) return;
        byte[] seg = new byte[8 + data.length];
        put16(seg, 0, srcPort);
        put16(seg, 2, dstPort);
        put16(seg, 4, seg.length);
        System.arraycopy(data, 0, seg, 8, data.length);
        int sum = segmentChecksum(srcIp, dstIp, 17, seg);
        put16(seg, 6, sum == 0 ? 0xFFFF : sum);
        sendIp(srcIp, dstIp, 17, seg);
    }

    // ---- DNS: the guest asks 10.0.2.3, the phone's resolver answers -------------

    private void dnsQuery(int guestPort, byte[] q) {
        if (q.length < 17) return;
        int id = u16(q, 0);
        int[] pos = {12};
        String name = readName(q, pos);
        if (name == null || pos[0] + 4 > q.length) return;
        int qtype = u16(q, pos[0]);
        byte[] question = Arrays.copyOfRange(q, 12, pos[0] + 4);
        int ep = epoch;
        new Thread(() -> dnsAnswer(ep, guestPort, id, name, qtype, question), "dns").start();
    }

    private void dnsAnswer(int ep, int guestPort, int id, String name, int qtype, byte[] question) {
        int rcode = 0;
        int addr = 0;
        boolean hasAnswer = false;
        if (qtype == 1) {                                      // A records only
            rcode = 3;                                         // NXDOMAIN unless found
            try {
                for (InetAddress a : InetAddress.getAllByName(name)) {
                    if (a instanceof Inet4Address) {
                        addr = i32(a.getAddress(), 0);
                        rcode = 0;
                        hasAnswer = true;
                        break;
                    }
                }
            } catch (IOException e) {
                rcode = 3;
            }
        }
        byte[] resp = dnsResponse(id, question, rcode, hasAnswer, addr);
        synchronized (this) {
            if (closed || ep != epoch) return;
            sendUdp(DNS_IP, guestIp, 53, guestPort, resp);
        }
    }

    private static String readName(byte[] q, int[] pos) {
        StringBuilder sb = new StringBuilder();
        int p = pos[0];
        while (true) {
            if (p >= q.length) return null;
            int len = q[p] & 0xFF;
            if (len == 0) {
                p++;
                break;
            }
            if ((len & 0xC0) != 0 || p + 1 + len > q.length) return null;
            if (sb.length() > 0) sb.append('.');
            sb.append(new String(q, p + 1, len, StandardCharsets.ISO_8859_1));
            p += 1 + len;
        }
        pos[0] = p;
        return sb.length() == 0 ? null : sb.toString();
    }

    private static byte[] dnsResponse(int id, byte[] question, int rcode, boolean hasAnswer, int addr) {
        byte[] r = new byte[12 + question.length + (hasAnswer ? 16 : 0)];
        put16(r, 0, id);
        put16(r, 2, 0x8180 | rcode);                           // response, recursion available
        put16(r, 4, 1);
        put16(r, 6, hasAnswer ? 1 : 0);
        System.arraycopy(question, 0, r, 12, question.length);
        if (hasAnswer) {
            int a = 12 + question.length;
            put16(r, a, 0xC00C);                               // name: the question's name
            put16(r, a + 2, 1);                                // type A
            put16(r, a + 4, 1);                                // class IN
            put32(r, a + 6, 60);                               // time to live
            put16(r, a + 10, 4);
            put32(r, a + 12, addr & SEQ_MASK);
        }
        return r;
    }

    // ---- TCP -----------------------------------------------------------------------

    private static String tcpKey(int remoteIp, int remotePort, int guestPort) {
        return remoteIp + ":" + remotePort + ":" + guestPort;
    }

    private void tcpSegment(int src, int dst, byte[] f, int p, int end) {
        if (end - p < 20) return;
        int sport = u16(f, p);
        int dport = u16(f, p + 2);
        long seq = u32(f, p + 4);
        long ack = u32(f, p + 8);
        int hl = ((f[p + 12] & 0xF0) >> 4) * 4;
        if (hl < 20 || p + hl > end) return;
        int flags = f[p + 13] & 0xFF;
        int win = u16(f, p + 14);
        long payloadLen = end - (p + hl);
        String key = tcpKey(dst, dport, sport);
        TcpConn c = tcp.get(key);
        if ((flags & 0x04) != 0) {                             // RST: the guest gives up
            if (c != null) teardown(c);
            return;
        }
        if (c == null) {
            if ((flags & 0x12) == 0x02) {                      // SYN: open the host side
                openConnection(dst, dport, sport, seq, win, flags);
            } else {
                resetUnknown(dst, dport, sport, seq, ack, flags, payloadLen);
            }
            return;
        }
        if (c.pending) return;                                  // still connecting; ignore SYN repeats
        c.guestWindow = win;
        if ((flags & 0x10) != 0) {
            long diff = (ack - c.sndUna) & SEQ_MASK;
            long outstanding = (c.snd - c.sndUna) & SEQ_MASK;
            if (diff > 0 && diff <= outstanding) {
                c.sndUna = ack;
                notifyAll();                                    // the reader may send more
            }
        }
        if (payloadLen > 0) {
            if (seq == c.rcvNxt) {
                c.writes.add(Arrays.copyOfRange(f, p + hl, end));
                c.rcvNxt = (c.rcvNxt + payloadLen) & SEQ_MASK;
            }
            ackNow(c);
        }
        if ((flags & 0x01) != 0) {                              // FIN
            long finSeq = (seq + payloadLen) & SEQ_MASK;
            if (finSeq == c.rcvNxt && !c.guestFin) {
                c.rcvNxt = (c.rcvNxt + 1) & SEQ_MASK;
                c.guestFin = true;
                c.writes.add(EOF);
            }
            ackNow(c);
        }
        if (c.guestFin && c.finSent) teardown(c);
    }

    /** A segment for a connection we do not have: reset it, as a host with nothing listening would. */
    private void resetUnknown(int remoteIp, int remotePort, int guestPort, long seq, long ack, int flags, long len) {
        if ((flags & 0x10) != 0) {
            tcpOut(remoteIp, guestIp, remotePort, guestPort, ack, 0, 0x04, 0, null, null);
        } else {
            long ackNo = (seq + len + ((flags & 0x03) != 0 ? 1 : 0)) & SEQ_MASK;
            tcpOut(remoteIp, guestIp, remotePort, guestPort, 0, ackNo, 0x14, 0, null, null);
        }
    }

    private void openConnection(int remoteIp, int remotePort, int guestPort, long seq, int win, int flags) {
        String key = tcpKey(remoteIp, remotePort, guestPort);
        if (tcp.size() >= MAX_TCP) {
            resetUnknown(remoteIp, remotePort, guestPort, seq, 0, flags, 0);
            return;
        }
        TcpConn c = new TcpConn(key, remoteIp, remotePort, guestPort, seq, win);
        tcp.put(key, c);
        int ep = epoch;
        new Thread(() -> connect(c, ep), "tcp-connect").start();
    }

    /** Opens the host socket for a guest SYN, then answers the SYN with a SYN-ACK. */
    private void connect(TcpConn c, int ep) {
        Socket s = new Socket();
        boolean ok;
        try {
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(InetAddress.getByAddress(addr(c.remoteIp)), c.remotePort), 15000);
            c.in = s.getInputStream();
            c.out = s.getOutputStream();
            ok = true;
        } catch (IOException e) {
            ok = false;
        }
        synchronized (this) {
            if (c.dead || closed || ep != epoch) {              // the guest gave up meanwhile
                closeQuietly(s);
                return;
            }
            if (!ok) {
                sendRst(c);
                teardown(c);
                closeQuietly(s);
                return;
            }
            c.sock = s;
            c.pending = false;
            long isn = (long) (Math.random() * SEQ_MASK);
            c.snd = isn;
            c.sndUna = isn;
            tcpOut(c.remoteIp, guestIp, c.remotePort, c.guestPort, isn, c.rcvNxt, 0x12, WINDOW, MSS_OPTION, null);
            c.snd = (isn + 1) & SEQ_MASK;
            c.sndUna = isn;
            new Thread(() -> readLoop(c), "tcp-read").start();
            new Thread(() -> writeLoop(c), "tcp-write").start();
        }
    }

    /** Copies what the host sends to the guest, in segments that fit its receive window. */
    private void readLoop(TcpConn c) {
        byte[] buf = new byte[MSS];
        try {
            while (true) {
                int n = c.in.read(buf);
                if (n < 0) {                                    // the host closed its side
                    synchronized (this) {
                        if (!c.dead) sendFin(c);
                    }
                    return;
                }
                byte[] d = Arrays.copyOf(buf, n);
                synchronized (this) {
                    while (!c.dead && inFlight(c) > 0 && inFlight(c) + n > c.guestWindow) {
                        wait(500);
                    }
                    if (c.dead) return;
                    tcpOut(c.remoteIp, guestIp, c.remotePort, c.guestPort, c.snd, c.rcvNxt, 0x18, WINDOW, null, d);
                    c.snd = (c.snd + n) & SEQ_MASK;
                }
            }
        } catch (IOException e) {
            synchronized (this) {
                if (!c.dead) {
                    sendRst(c);
                    teardown(c);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Passes the guest's data to the host socket, in order. */
    private void writeLoop(TcpConn c) {
        try {
            while (true) {
                byte[] d = c.writes.take();
                if (d == EOF) {
                    c.sock.shutdownOutput();
                    return;
                }
                c.out.write(d);
            }
        } catch (IOException e) {
            synchronized (this) {
                if (!c.dead) {
                    sendRst(c);
                    teardown(c);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long inFlight(TcpConn c) {
        return (c.snd - c.sndUna) & SEQ_MASK;
    }

    private void ackNow(TcpConn c) {
        tcpOut(c.remoteIp, guestIp, c.remotePort, c.guestPort, c.snd, c.rcvNxt, 0x10, WINDOW, null, null);
    }

    private void sendRst(TcpConn c) {
        tcpOut(c.remoteIp, guestIp, c.remotePort, c.guestPort, c.snd, c.rcvNxt, 0x14, 0, null, null);
    }

    private void sendFin(TcpConn c) {
        tcpOut(c.remoteIp, guestIp, c.remotePort, c.guestPort, c.snd, c.rcvNxt, 0x11, WINDOW, null, null);
        c.snd = (c.snd + 1) & SEQ_MASK;
        c.finSent = true;
        if (c.guestFin) teardown(c);
    }

    /** Ends a connection: removes it, closes its socket and wakes anything waiting on it. */
    private void teardown(TcpConn c) {
        c.dead = true;
        if (tcp.get(c.key) == c) tcp.remove(c.key);
        c.writes.add(EOF);
        c.close();
        notifyAll();
    }

    private void tcpOut(int srcIp, int dstIp, int srcPort, int dstPort, long seq, long ack,
                        int flags, int window, byte[] opts, byte[] data) {
        byte[] o = opts == null ? new byte[0] : opts;
        byte[] d = data == null ? new byte[0] : data;
        int hl = 20 + o.length;
        byte[] seg = new byte[hl + d.length];
        put16(seg, 0, srcPort);
        put16(seg, 2, dstPort);
        put32(seg, 4, seq);
        put32(seg, 8, ack);
        seg[12] = (byte) ((hl / 4) << 4);
        seg[13] = (byte) flags;
        put16(seg, 14, window);
        System.arraycopy(o, 0, seg, 20, o.length);
        System.arraycopy(d, 0, seg, hl, d.length);
        put16(seg, 16, segmentChecksum(srcIp, dstIp, 6, seg));
        sendIp(srcIp, dstIp, 6, seg);
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    // ---- lifecycle -----------------------------------------------------------------

    /** Cold boot of the guest: forget every connection. */
    synchronized void reset() {
        shutdown();
    }

    /** The phone is done with networking: close everything for good. */
    synchronized void close() {
        closed = true;
        shutdown();
    }

    private void shutdown() {
        epoch++;
        for (TcpConn c : new ArrayList<>(tcp.values())) teardown(c);
        for (UdpFlow f : udp.values()) f.close();
        udp.clear();
        notifyAll();
    }

    // ---- helpers -------------------------------------------------------------------

    static int ip(int a, int b, int c, int d) {
        return (a << 24) | (b << 16) | (c << 8) | d;
    }

    static byte[] addr(int ip) {
        return new byte[] {(byte) (ip >>> 24), (byte) (ip >>> 16), (byte) (ip >>> 8), (byte) ip};
    }

    private static int u16(byte[] b, int o) {
        return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF);
    }

    private static int i32(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }

    private static long u32(byte[] b, int o) {
        return i32(b, o) & SEQ_MASK;
    }

    private static void put16(byte[] b, int o, int v) {
        b[o] = (byte) (v >> 8);
        b[o + 1] = (byte) v;
    }

    private static void put32(byte[] b, int o, long v) {
        b[o] = (byte) (v >> 24);
        b[o + 1] = (byte) (v >> 16);
        b[o + 2] = (byte) (v >> 8);
        b[o + 3] = (byte) v;
    }

    /** Ones'-complement sum of 16-bit words, starting from acc. */
    private static long sum(byte[] b, int off, int len, long acc) {
        int i = off;
        int end = off + len;
        for (; i + 1 < end; i += 2) {
            acc += ((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF);
        }
        if (i < end) acc += (b[i] & 0xFF) << 8;
        return acc;
    }

    private static int fold(long acc) {
        while ((acc >>> 16) != 0) {
            acc = (acc & 0xFFFF) + (acc >>> 16);
        }
        return (int) (~acc) & 0xFFFF;
    }

    /** TCP or UDP checksum: the pseudo-header plus the whole segment (its checksum field zero). */
    private static int segmentChecksum(int src, int dst, int proto, byte[] seg) {
        long pseudo = (src >>> 16) + (src & 0xFFFF) + (dst >>> 16) + (dst & 0xFFFF) + proto + seg.length;
        return fold(sum(seg, 0, seg.length, pseudo));
    }
}
