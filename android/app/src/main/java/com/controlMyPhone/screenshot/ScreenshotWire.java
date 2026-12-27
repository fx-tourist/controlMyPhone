package com.controlMyPhone.screenshot;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Length-delimited binary IPC. Never send image bytes through the text Shell API. */
public final class ScreenshotWire {
    // Base64 adds one third; leave room below OkHttp's 16MiB outgoing queue and JSON overhead.
    public static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final int MAGIC = 0x434D5053;
    private static final int VERSION = 1;

    private ScreenshotWire() {}

    public static void hello(DataOutputStream out, String nonce, int pid) throws IOException {
        out.writeInt(MAGIC);
        out.writeInt(VERSION);
        out.writeUTF(nonce);
        out.writeInt(pid);
        out.flush();
    }

    public static int readHello(DataInputStream in, String expectedNonce) throws IOException {
        if (in.readInt() != MAGIC || in.readInt() != VERSION
                || !expectedNonce.equals(in.readUTF())) throw new IOException("Invalid screenshot worker handshake");
        int pid = in.readInt();
        if (pid <= 1) throw new IOException("Invalid screenshot worker PID");
        return pid;
    }

    public static void failure(DataOutputStream out, String code, String message) throws IOException {
        out.writeBoolean(false);
        out.writeUTF(code);
        out.writeUTF(message.substring(0, Math.min(message.length(), 700)));
        out.flush();
    }

    public static void success(DataOutputStream out, Frame frame) throws IOException {
        validate(frame);
        out.writeBoolean(true);
        out.writeUTF(frame.backend);
        out.writeBoolean(frame.secureLayers);
        out.writeInt(frame.width);
        out.writeInt(frame.height);
        out.writeInt(frame.originalWidth);
        out.writeInt(frame.originalHeight);
        out.writeInt(frame.jpeg.length);
        out.write(frame.jpeg);
        out.flush();
    }

    public static Frame read(DataInputStream in) throws IOException {
        if (!in.readBoolean()) throw new CaptureFailure(in.readUTF(), in.readUTF());
        String backend = in.readUTF();
        boolean secure = in.readBoolean();
        int w = in.readInt(), h = in.readInt(), ow = in.readInt(), oh = in.readInt();
        int length = in.readInt();
        validateSize(w, h, ow, oh, length);
        byte[] jpeg = new byte[length];
        in.readFully(jpeg);
        Frame frame = new Frame(backend, secure, w, h, ow, oh, jpeg);
        validate(frame);
        return frame;
    }

    private static void validateSize(int w, int h, int ow, int oh, int length) throws IOException {
        if (w <= 0 || h <= 0 || ow <= 0 || oh <= 0 || w > ow || h > oh
                || ow > 32768 || oh > 32768 || (long) ow * oh > 64_000_000L
                || length < 4 || length > MAX_IMAGE_BYTES) throw new IOException("Invalid screenshot dimensions or byte length");
    }

    private static void validate(Frame f) throws IOException {
        validateSize(f.width, f.height, f.originalWidth, f.originalHeight, f.jpeg.length);
        if ((f.jpeg[0] & 255) != 255 || (f.jpeg[1] & 255) != 216
                || (f.jpeg[f.jpeg.length - 2] & 255) != 255 || (f.jpeg[f.jpeg.length - 1] & 255) != 217)
            throw new IOException("Screenshot is not a complete JPEG");
    }

    public static final class CaptureFailure extends IOException {
        public final String code;
        public CaptureFailure(String code, String message) { super(message); this.code = code; }
    }

    public static final class Frame {
        public final String backend;
        public final boolean secureLayers;
        public final int width, height, originalWidth, originalHeight;
        public final byte[] jpeg;
        public Frame(String backend, boolean secureLayers, int w, int h, int ow, int oh, byte[] jpeg) {
            this.backend = backend;
            this.secureLayers = secureLayers;
            this.width = w; this.height = h; this.originalWidth = ow; this.originalHeight = oh;
            this.jpeg = jpeg;
        }
    }
}
