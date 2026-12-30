package com.dosland;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import com.dosland.emu.SoundBlaster;

/**
 * Plays the Sound Blaster's output through Android's audio. A thread takes blocks of stereo
 * samples from the emulated card and writes them to an AudioTrack. When the card is idle the
 * blocks are silence. If the device has no usable audio output, nothing plays and DOS still runs.
 */
final class SoundOutput {

    private static final int FRAMES = 512;   // stereo frames per write, about 12 ms

    private final SoundBlaster sb;
    private AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private volatile String error;

    /** Why audio could not start, or null if it is playing (or has not been tried yet). */
    String error() {
        return error;
    }

    SoundOutput(SoundBlaster sb) {
        this.sb = sb;
    }

    synchronized void start() {
        if (running) return;
        error = null;
        try {
            int min = AudioTrack.getMinBufferSize(SoundBlaster.OUT_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) {
                error = "This device reports no audio output buffer size.";
                return;
            }
            AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, SoundBlaster.OUT_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(min, FRAMES * 2 * 2 * 4), AudioTrack.MODE_STREAM);
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                t.release();
                error = "The audio output could not be opened.";
                return;
            }
            t.play();
            track = t;
        } catch (RuntimeException e) {
            track = null;
            error = "Audio output failed: " + e.getMessage();
            return;                       // no usable audio output: stay silent
        }
        running = true;
        thread = new Thread(this::loop, "dos-sound");
        thread.start();
    }

    private void loop() {
        short[] block = new short[FRAMES * 2];
        AudioTrack t = track;                  // stop() clears the field; keep our own reference
        while (running && t != null) {
            sb.fill(block, FRAMES);
            if (t.write(block, 0, block.length) < 0) break;
        }
    }

    synchronized void stop() {
        running = false;
        AudioTrack t = track;
        track = null;
        if (t != null) t.stop();          // unblocks a write() in the audio thread
        Thread th = thread;
        thread = null;
        if (th != null) {
            try {
                th.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (t != null) t.release();
    }
}
