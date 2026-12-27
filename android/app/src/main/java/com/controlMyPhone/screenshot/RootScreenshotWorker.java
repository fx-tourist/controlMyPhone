package com.controlMyPhone.screenshot;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.graphics.Rect;
import android.annotation.SuppressLint;
import android.hardware.HardwareBuffer;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.IBinder;
import android.os.Process;
import android.system.Os;
import androidx.annotation.Keep;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * One-shot app_process entry point. Platform classes only: it does not start Application/Compose.
 * Connects while root, then optionally drops ONLY this process to AID_SYSTEM for older SF versions.
 * A private Unix socket carries JPEG bytes; no screenshots or helpers are written to shared storage.
 * Hidden capture APIs are feature-detected. References: AOSP SurfaceControl/ScreenCapture and
 * https://github.com/rayworks/DroidCast (API layout); no Xposed hooks or global policy changes.
 */
@Keep
// These APIs are used only by the standalone Root/system app_process, never the App process.
@SuppressLint({"PrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi", "NewApi"})
public final class RootScreenshotWorker {
    private RootScreenshotWorker() {}

    public static void main(String[] args) {
        if (args.length != 7 || Process.myUid() != 0) return;
        LocalSocket socket = new LocalSocket();
        try {
            long remaining = Long.parseLong(args[6]) - System.currentTimeMillis();
            if (remaining <= 0 || remaining > 20_000) return;
            Thread deadline = new Thread(() -> {
                try { Thread.sleep(Math.min(remaining, 8000)); } catch (InterruptedException ignored) { }
                Runtime.getRuntime().halt(124);
            }, "RootScreenshot-deadline");
            deadline.setDaemon(true);
            deadline.start();
            socket.connect(new LocalSocketAddress(args[0], LocalSocketAddress.Namespace.ABSTRACT));
            if (socket.getPeerCredentials().getUid() != Integer.parseInt(args[2])) return;
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            ScreenshotWire.hello(out, args[1], Process.myPid());
            // Closing the App side (timeout/disconnect/cancellation) stops this process even if a
            // native capture is blocked. The absolute deadline also bounds late su permission grants.
            Thread disconnect = new Thread(() -> {
                try { socket.getInputStream().read(); } catch (Exception ignored) { }
                Runtime.getRuntime().halt(130);
            }, "RootScreenshot-disconnect");
            disconnect.setDaemon(true);
            disconnect.start();
            try {
                String mode = args[3];
                if ("system".equals(mode)) {
                    Os.setgid(1000);
                    Os.setuid(1000);
                }
                ScreenshotWire.success(out, capture(mode, Integer.parseInt(args[4]), Integer.parseInt(args[5])));
            } catch (Throwable error) {
                Throwable cause = error;
                while (cause instanceof InvocationTargetException && cause.getCause() != null) cause = cause.getCause();
                String code = cause instanceof ClassNotFoundException || cause instanceof NoSuchMethodException
                        ? "ROOT_CAPTURE_UNSUPPORTED" : "ROOT_CAPTURE_FAILED";
                ScreenshotWire.failure(out, code, cause.getClass().getSimpleName() + ": " + String.valueOf(cause.getMessage()));
            }
        } catch (Throwable ignored) {
            // Parent handles handshake failure; never print image data or credentials to Shell logs.
        } finally {
            try { socket.close(); } catch (Exception ignored) { }
        }
        Runtime.getRuntime().halt(0);
    }

    private static ScreenshotWire.Frame capture(String mode, int maxWidth, int quality) throws Exception {
        Bitmap raw = null, scaled = null;
        boolean secureLayers = false;
        AutoCloseable bufferResource = null;
        try {
            if ("screencap".equals(mode)) {
                java.lang.Process command = new ProcessBuilder("/system/bin/screencap", "-p").start();
                try {
                    raw = BitmapFactory.decodeStream(command.getInputStream());
                    if (raw == null) throw new IllegalStateException("screencap returned no decodable image");
                } finally { command.destroy(); }
            } else {
                Object result = captureSecureBuffer();
                if (result == null) throw new IllegalStateException("Secure-layer capture was rejected by the system");
                secureLayers = (Boolean) result.getClass().getMethod("containsSecureLayers").invoke(result);
                if (Build.VERSION.SDK_INT >= 31) {
                    HardwareBuffer buffer = (HardwareBuffer) result.getClass().getMethod("getHardwareBuffer").invoke(result);
                    bufferResource = buffer;
                    raw = Bitmap.wrapHardwareBuffer(buffer, (ColorSpace) result.getClass().getMethod("getColorSpace").invoke(result));
                } else {
                    Object graphicBuffer = result.getClass().getMethod("getGraphicBuffer").invoke(result);
                    for (Method method : Bitmap.class.getDeclaredMethods()) {
                        if (method.getName().equals("wrapHardwareBuffer") && method.getParameterTypes().length == 2
                                && method.getParameterTypes()[0].isInstance(graphicBuffer)) {
                            method.setAccessible(true);
                            raw = (Bitmap) method.invoke(null, graphicBuffer,
                                    result.getClass().getMethod("getColorSpace").invoke(result));
                            break;
                        }
                    }
                }
            }
            if (raw == null) throw new IllegalStateException("Cannot read captured screen buffer");
            int ow = raw.getWidth(), oh = raw.getHeight();
            if ((long) ow * oh > 64_000_000L) throw new IllegalStateException("Screen buffer is too large");
            // Convert out of HARDWARE before compression; protected DRM buffers may reject readback.
            if (Build.VERSION.SDK_INT >= 26 && raw.getConfig() == Bitmap.Config.HARDWARE) {
                Bitmap software = raw.copy(Bitmap.Config.ARGB_8888, false);
                raw.recycle();
                raw = software;
                if (raw == null) throw new IllegalStateException("Screen buffer is not CPU-readable (possibly DRM protected)");
            }
            int width = maxWidth > 0 ? Math.min(ow, maxWidth) : ow;
            int height = Math.max(1, (int) ((long) oh * width / ow));
            scaled = width == ow ? raw : Bitmap.createScaledBitmap(raw, width, height, true);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, Math.max(10, Math.min(100, quality)), bytes))
                throw new IllegalStateException("JPEG compression failed");
            if (bytes.size() > ScreenshotWire.MAX_IMAGE_BYTES)
                throw new IllegalStateException("Screenshot exceeds 8 MiB; reduce JPEG quality or requested width");
            return new ScreenshotWire.Frame("root-" + mode, secureLayers, width, height, ow, oh, bytes.toByteArray());
        } finally {
            if (scaled != null && scaled != raw) scaled.recycle();
            if (raw != null) raw.recycle();
            if (bufferResource != null) bufferResource.close();
        }
    }

    private static Object captureSecureBuffer() throws Exception {
        Class<?> surface = Class.forName("android.view.SurfaceControl");
        Object token = displayToken(surface);
        if (Build.VERSION.SDK_INT <= 30) {
            // Match SurfaceControl.screenshot's logical-to-SurfaceFlinger rotation conversion.
            // Width/height alone are insufficient: rotation=0 can return a landscape-sized image
            // containing sideways, stretched portrait pixels, breaking Agent coordinates.
            int rotation = displayRotation();
            int nativeRotation = rotation == 1 ? 3 : rotation == 3 ? 1 : rotation;
            return surface.getMethod("screenshotToBufferWithSecureLayersUnsafe", IBinder.class,
                    Rect.class, int.class, int.class, boolean.class, int.class)
                    .invoke(null, token, new Rect(), 0, 0, false, nativeRotation);
        }
        // API31-33: SurfaceControl; API34+: ScreenCapture; newer releases may move the
        // system implementation to ScreenCaptureInternal. Resolve by capability, not SDK alone.
        ReflectiveOperationException last = null;
        for (String name : new String[]{"android.window.ScreenCaptureInternal", "android.window.ScreenCapture", "android.view.SurfaceControl"}) {
            try {
                Class<?> capture = Class.forName(name);
                Class<?> builderClass = Class.forName(name + "$DisplayCaptureArgs$Builder");
                Object builder = builderClass.getConstructor(IBinder.class).newInstance(token);
                try {
                    builderClass.getMethod("setCaptureSecureLayers", boolean.class).invoke(builder, true);
                } catch (NoSuchMethodException changedPolicy) {
                    // New CaptureArgs encodes secure capture as a policy rather than a boolean.
                    builderClass.getMethod("setSecureContentPolicy", int.class).invoke(builder, 1);
                }
                try { builderClass.getMethod("setAllowProtected", boolean.class).invoke(builder, false); }
                catch (NoSuchMethodException ignored) { /* Default excludes hardware-protected buffers. */ }
                Object args = builderClass.getMethod("build").invoke(builder);
                return capture.getMethod("captureDisplay", Class.forName(name + "$DisplayCaptureArgs")).invoke(null, args);
            } catch (ClassNotFoundException | NoSuchMethodException missing) { last = missing; }
        }
        throw last != null ? last : new NoSuchMethodException("No supported secure capture API");
    }

    private static int displayRotation() throws Exception {
        Class<?> global = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object instance = global.getMethod("getInstance").invoke(null);
        Object info = global.getMethod("getDisplayInfo", int.class).invoke(instance, 0);
        if (info == null) throw new IllegalStateException("Default display is unavailable");
        return info.getClass().getField("rotation").getInt(info);
    }

    private static Object displayToken(Class<?> surface) throws Exception {
        try { return surface.getMethod("getInternalDisplayToken").invoke(null); }
        catch (NoSuchMethodException removed) {
            ReflectiveOperationException last = removed;
            for (String name : new String[]{"com.android.server.display.DisplayControl", "android.view.SurfaceControl"}) {
                try {
                    Class<?> control = name.startsWith("com.android.server.") ? systemDisplayControl() : Class.forName(name);
                    long[] ids = (long[]) control.getMethod("getPhysicalDisplayIds").invoke(null);
                    if (ids == null || ids.length == 0) throw new IllegalStateException("No physical display");
                    return control.getMethod("getPhysicalDisplayToken", long.class).invoke(null, ids[0]);
                } catch (ClassNotFoundException | NoSuchMethodException missing) { last = missing; }
            }
            throw last;
        }
    }

    /** Android14 moved physical-display access into the system-server class path/native library.
     * API-loading reference: Genymobile/scrcpy wrappers/DisplayControl.java (Apache-2.0).
     */
    private static Class<?> systemDisplayControl() throws Exception {
        String classpath = Os.getenv("SYSTEMSERVERCLASSPATH");
        if (classpath == null || classpath.isEmpty()) classpath = "/system/framework/services.jar";
        Class<?> factory = Class.forName("com.android.internal.os.ClassLoaderFactory");
        Object loader = factory.getDeclaredMethod("createClassLoader", String.class, String.class,
                String.class, ClassLoader.class, int.class, boolean.class, String.class)
                .invoke(null, classpath, null, null, ClassLoader.getSystemClassLoader(), 0, true, null);
        Class<?> control = ((ClassLoader) loader).loadClass("com.android.server.display.DisplayControl");
        Method load = Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class);
        load.setAccessible(true);
        load.invoke(Runtime.getRuntime(), control, "android_servers");
        return control;
    }
}
