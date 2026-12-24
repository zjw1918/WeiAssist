package com.termux.terminal;

import android.os.Handler;
import android.os.Looper;

import java.util.UUID;

/**
 * A terminal whose program runs elsewhere: what it prints is given to {@link #receive}, what the user types goes to the
 * {@link Remote}. Changed from Termux's class of this name, which runs a process itself (see the module's README).
 * <p>
 * All terminal emulation and callback methods are performed on the main thread.
 */
public final class TerminalSession extends TerminalOutput {

    /** Where the program is. Called on the main thread: neither method may block. */
    public interface Remote {
        void write(byte[] data);

        void resize(int columns, int rows);
    }

    public final String mHandle = UUID.randomUUID().toString();

    TerminalEmulator mEmulator;

    /** What arrived and isn't drawn yet. {@link #receive} waits while it is full, so a flood of output can't fill the memory. */
    final ByteQueue mRemoteToTerminalQueue = new ByteQueue(64 * 1024);
    /** Buffer to write translate code points into utf8 before writing them. */
    private final byte[] mUtf8InputBuffer = new byte[5];

    /** Callback which gets notified when a session changes. */
    TerminalSessionClient mClient;

    private final Remote mRemote;
    private final Integer mTranscriptRows;
    private final Handler mMainThreadHandler = new Handler(Looper.getMainLooper());
    private final byte[] mReceiveBuffer = new byte[64 * 1024];
    private final Runnable mDraw = this::drawReceived;

    public TerminalSession(Remote remote, Integer transcriptRows, TerminalSessionClient client) {
        this.mRemote = remote;
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
    }

    /**
     * @param client The {@link TerminalSessionClient} interface implementation to allow
     *               for communication between {@link TerminalSession} and its client.
     */
    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;

        if (mEmulator != null)
            mEmulator.updateTerminalSessionClient(client);
    }

    /** Tell the program the new size, and reflow or initialize the emulator. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);
            mMainThreadHandler.post(mDraw); // what arrived before there was a size
        } else {
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        }
        mRemote.resize(columns, rows);
    }

    /** Output of the program, from any thread but the main one: it blocks while the terminal can't keep up. */
    public void receive(byte[] data, int offset, int count) {
        while (count > 0) {
            // In pieces: a full queue blocks, and only what is posted before that empties it.
            int n = Math.min(count, 16 * 1024);
            if (!mRemoteToTerminalQueue.write(data, offset, n)) return;
            mMainThreadHandler.post(mDraw);
            offset += n;
            count -= n;
        }
    }

    private void drawReceived() {
        if (mEmulator == null) return;
        int n = mRemoteToTerminalQueue.read(mReceiveBuffer, false);
        if (n <= 0) return;
        mEmulator.append(mReceiveBuffer, n);
        notifyScreenUpdate();
    }

    /** No more output is taken; a waiting {@link #receive} returns. */
    public void close() {
        mRemoteToTerminalQueue.close();
        mMainThreadHandler.removeCallbacks(mDraw);
    }

    /** The terminal title as set through escape sequences or null if none set. */
    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    @Override
    public void write(byte[] data, int offset, int count) {
        byte[] copy = new byte[count];
        System.arraycopy(data, offset, copy, 0, count);
        mRemote.write(copy);
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint > 1114111 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            // 1114111 (= 2**16 + 1024**2 - 1) is the highest code point, [0xD800,0xDFFF] is the surrogate range.
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }

        int bufferPosition = 0;
        if (prependEscape) mUtf8InputBuffer[bufferPosition++] = 27;

        if (codePoint <= /* 7 bits */0b1111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= /* 11 bits */0b11111111111) {
            /* 110xxxxx leading byte with leading 5 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= /* 16 bits */0b1111111111111111) {
            /* 1110xxxx leading byte with leading 4 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else { /* We have checked codePoint <= 1114111 above, so we have max 21 bits = 0b111111111111111111111 */
            /* 11110xxx leading byte with leading 3 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            /* 10xxxxxx continuation byte with following 6 bits */
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        write(mUtf8InputBuffer, 0, bufferPosition);
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    /** Notify the {@link #mClient} that the screen has changed. */
    protected void notifyScreenUpdate() {
        mClient.onTextChanged(this);
    }

    /** Reset state for terminal emulator state. */
    public void reset() {
        if (mEmulator == null) return;
        mEmulator.reset();
        notifyScreenUpdate();
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        mClient.onCopyTextToClipboard(this, text);
    }

    @Override
    public void onPasteTextFromClipboard() {
        mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        mClient.onBell(this);
    }

    @Override
    public void onColorsChanged() {
        mClient.onColorsChanged(this);
    }
}
