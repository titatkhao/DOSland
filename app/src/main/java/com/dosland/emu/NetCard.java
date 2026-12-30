package com.dosland.emu;

import java.util.ArrayDeque;

/**
 * The virtual network card: an Ethernet adapter on IRQ 3. Frames the guest sends go to the
 * host gateway (NetStack); frames the gateway sends wait here until the guest's packet driver
 * (NETDRV.COM) takes them, from its interrupt handler.
 *
 * The packet driver uses the private interrupt 7Eh:
 *   AH=02h receive: ES:DI = buffer, CX = its size. Returns CX = frame length, 0 if none waiting.
 *   AH=03h address: ES:DI = 6-byte buffer, which receives the card's MAC address.
 *   AH=04h send:    DS:SI = frame, CX = its length.
 */
public final class NetCard {

    /** The card's interrupt request line on the master PIC. */
    static final int IRQ = 3;
    /** Private interrupt the packet driver uses to reach the card. */
    static final int SERVICE = 0x7E;
    /** The card's address (the guest's side of the link). */
    static final byte[] MAC = {0x52, 0x54, 0x00, 0x12, 0x34, 0x56};
    /** Largest Ethernet frame the card carries (without FCS). */
    static final int MAX_FRAME = 1514;

    private static final int MAX_QUEUED = 512;

    private final ArrayDeque<byte[]> rx = new ArrayDeque<>();
    private final NetStack stack;
    /** Mirrors !rx.isEmpty(), so the emulator can poll it on every step without a lock. */
    private volatile boolean line;

    NetCard() {
        this.stack = new NetStack(this);
    }

    /** True while frames wait for the guest; the line stays high until they are all taken. */
    boolean irqLine() {
        return line;
    }

    /** Queues a frame for the guest. Called by the gateway, from any thread. */
    synchronized void deliver(byte[] frame) {
        if (rx.size() < MAX_QUEUED) rx.add(frame);
        line = true;
    }

    /** Takes the oldest waiting frame, or null. */
    synchronized byte[] take() {
        byte[] f = rx.poll();
        line = !rx.isEmpty();
        return f;
    }

    /** A frame the guest sent. Called on the emulator thread. */
    void transmit(byte[] frame) {
        stack.fromGuest(frame);
    }

    /** Cold boot: nothing is waiting and no connection survives. */
    void reset() {
        synchronized (this) {
            rx.clear();
            line = false;
        }
        stack.reset();
    }

    void close() {
        stack.close();
    }
}
