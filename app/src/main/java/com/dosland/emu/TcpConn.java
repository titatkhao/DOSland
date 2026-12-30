package com.dosland.emu;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * One TCP connection from the guest, carried over a real socket on the host. Sequence numbers
 * are kept as longs in the range 0..2^32-1. All fields except the queue and dead flag are
 * guarded by the NetStack lock.
 */
final class TcpConn {

    final String key;
    final int remoteIp;
    final int remotePort;
    final int guestPort;
    /** Next sequence number we send. */
    long snd;
    /** Oldest sequence number we sent that the guest has not acknowledged. */
    long sndUna;
    /** Next sequence number we expect from the guest. */
    long rcvNxt;
    /** The receive window the guest last advertised. */
    int guestWindow;
    /** True while the host connection is being opened. */
    boolean pending = true;
    /** The guest has closed its side. */
    boolean guestFin;
    /** We have closed our side. */
    boolean finSent;
    volatile boolean dead;
    Socket sock;
    InputStream in;
    OutputStream out;
    /** Data from the guest waiting to be written to the host; NetStack.EOF means close the output. */
    final LinkedBlockingQueue<byte[]> writes = new LinkedBlockingQueue<>();

    TcpConn(String key, int remoteIp, int remotePort, int guestPort, long guestIsn, int guestWindow) {
        this.key = key;
        this.remoteIp = remoteIp;
        this.remotePort = remotePort;
        this.guestPort = guestPort;
        this.rcvNxt = (guestIsn + 1) & 0xFFFFFFFFL;
        this.guestWindow = guestWindow;
    }

    /** Stops the connection and its socket. The threads using it end when their socket fails. */
    void close() {
        dead = true;
        Socket s = sock;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }
}
