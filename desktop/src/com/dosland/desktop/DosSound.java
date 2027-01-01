package com.dosland.desktop;

import com.dosland.emu.SoundBlaster;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;

/**
 * Plays the Sound Blaster's output through the computer's audio. A thread takes blocks of
 * stereo samples from the emulated card and writes them to the audio line. If the computer has
 * no usable audio output, nothing plays and DOS still runs.
 */
final class DosSound {

    private static final int FRAMES = 512;   // stereo frames per write, about 12 ms

    private final SoundBlaster sb;
    private SourceDataLine line;
    private Thread thread;
    private volatile boolean running;
    private volatile String error;

    DosSound(SoundBlaster sb) {
        this.sb = sb;
    }

    /** Why audio could not start, or null if it is playing (or has not been tried yet). */
    String error() {
        return error;
    }

    synchronized void start() {
        if (running) return;
        error = null;
        AudioFormat format = new AudioFormat(SoundBlaster.OUT_RATE, 16, 2, true, false);
        try {
            SourceDataLine l = AudioSystem.getSourceDataLine(format);
            l.open(format, FRAMES * 4 * 4);
            l.start();
            line = l;
        } catch (LineUnavailableException | RuntimeException e) {
            line = null;
            error = "Audio output failed: " + e.getMessage();
            return;                       // no usable audio output: stay silent
        }
        running = true;
        thread = new Thread(this::loop, "dos-sound");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        short[] block = new short[FRAMES * 2];
        byte[] bytes = new byte[FRAMES * 4];
        SourceDataLine l = line;               // stop() clears the field; keep our own reference
        while (running && l != null) {
            sb.fill(block, FRAMES);
            for (int i = 0; i < block.length; i++) {
                bytes[2 * i] = (byte) block[i];              // little-endian 16-bit samples
                bytes[2 * i + 1] = (byte) (block[i] >> 8);
            }
            l.write(bytes, 0, bytes.length);                 // blocks while the line is full
        }
    }

    synchronized void stop() {
        running = false;
        SourceDataLine l = line;
        line = null;
        if (l != null) {
            l.stop();
            l.flush();
            l.close();                    // unblocks a write() in the audio thread
        }
        Thread th = thread;
        thread = null;
        if (th != null) {
            try {
                th.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
