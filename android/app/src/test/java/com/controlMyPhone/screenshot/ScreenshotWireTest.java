package com.controlMyPhone.screenshot;

import org.junit.Test;
import java.io.*;
import java.util.Arrays;
import static org.junit.Assert.*;

public class ScreenshotWireTest {
    private final byte[] jpeg = {(byte) 255, (byte) 216, 0, (byte) 255, (byte) 217};

    @Test public void binaryBytesAndDimensionsSurviveFraming() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        ScreenshotWire.hello(out, "private-nonce", 42);
        ScreenshotWire.success(out, new ScreenshotWire.Frame("root-system", true, 540, 1200, 1080, 2400, jpeg));
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(42, ScreenshotWire.readHello(in, "private-nonce"));
        ScreenshotWire.Frame frame = ScreenshotWire.read(in);
        assertArrayEquals(jpeg, frame.jpeg);
        assertEquals(1080, frame.originalWidth);
        assertEquals(1200, frame.height);
        assertTrue(frame.secureLayers);
    }

    @Test public void unrelatedWorkerIsRejected() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ScreenshotWire.hello(new DataOutputStream(bytes), "another-request", 42);
        assertThrows(IOException.class, () -> ScreenshotWire.readHello(
                new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())), "expected-request"));
    }

    @Test public void truncatedImageCannotBecomeSuccess() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ScreenshotWire.success(new DataOutputStream(bytes), new ScreenshotWire.Frame("root", false, 1, 1, 1, 1, jpeg));
        byte[] truncated = Arrays.copyOf(bytes.toByteArray(), bytes.size() - 1);
        assertThrows(EOFException.class, () -> ScreenshotWire.read(new DataInputStream(new ByteArrayInputStream(truncated))));
    }

    @Test public void oversizedLengthIsRejectedBeforeAllocation() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeBoolean(true); out.writeUTF("root"); out.writeBoolean(false);
        out.writeInt(1080); out.writeInt(2400); out.writeInt(1080); out.writeInt(2400);
        out.writeInt(Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> ScreenshotWire.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))));
    }

    @Test public void emptyCorruptAndImpossibleImagesAreRejected() {
        for (ScreenshotWire.Frame frame : new ScreenshotWire.Frame[]{
                new ScreenshotWire.Frame("root", false, 1, 1, 1, 1, new byte[0]),
                new ScreenshotWire.Frame("root", false, 1, 1, 1, 1, new byte[6]),
                new ScreenshotWire.Frame("root", false, 540, 1200, 10, 20, jpeg),
                new ScreenshotWire.Frame("root", false, 1, 1, 32768, 32768, jpeg)}) {
            assertThrows(IOException.class, () -> ScreenshotWire.success(new DataOutputStream(new ByteArrayOutputStream()), frame));
        }
    }

    @Test public void captureFailureKeepsItsActualReason() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ScreenshotWire.failure(new DataOutputStream(bytes), "ROOT_CAPTURE_UNSUPPORTED", "安全图层 API 不可用");
        ScreenshotWire.CaptureFailure error = assertThrows(ScreenshotWire.CaptureFailure.class,
                () -> ScreenshotWire.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))));
        assertEquals("ROOT_CAPTURE_UNSUPPORTED", error.code);
        assertEquals("安全图层 API 不可用", error.getMessage());
    }
}
