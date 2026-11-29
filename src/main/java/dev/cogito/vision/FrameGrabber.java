package dev.cogito.vision;

import com.mojang.blaze3d.platform.NativeImage;
import dev.cogito.bot.ApiError;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Captures what is on the game's framebuffer, including shaders, resource packs and the overlay. */
public final class FrameGrabber {
    /** An encoded image and the pixel size it was encoded at. */
    public record Frame(byte[] bytes, int width, int height, String mimeType) {
        /** The bytes, for the PNG frames that the two-argument grab returns. */
        public byte[] png() {
            return bytes;
        }
    }

    private FrameGrabber() {}

    /** Size a full screenshot has for a given maximum edge. Coordinates the model sends use this space. */
    public static int[] shotSize(int maxEdge) {
        Minecraft mc = Minecraft.getInstance();
        int w = mc.getWindow().getWidth();
        int h = mc.getWindow().getHeight();
        double scale = Math.min(1.0, (double) maxEdge / Math.max(w, h));
        return new int[] {Math.max(1, (int) Math.round(w * scale)), Math.max(1, (int) Math.round(h * scale))};
    }

    /** Worker thread. Grabs the whole frame, or a region given as fractions (x0, y0, x1, y1) of it, as PNG. */
    public static Frame grab(int maxEdge, double[] region) {
        return grab(maxEdge, region, "png", 0);
    }

    /**
     * Worker thread. The same as a PNG or a JPEG. A JPEG of a game frame is a quarter of the PNG or less, measured at
     * 854x480: what a picture sent over a network should be.
     *
     * @param quality JPEG quality from 0 to 1; ignored for PNG
     */
    public static Frame grab(int maxEdge, double[] region, String format, float quality) {
        CompletableFuture<NativeImage> pending = new CompletableFuture<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            try {
                Screenshot.takeScreenshot(mc.getMainRenderTarget(), image -> {
                    // Arriving after the caller gave up: nobody will close it, and it is native memory.
                    if (!pending.complete(image)) {
                        image.close();
                    }
                });
            } catch (RuntimeException e) {
                pending.completeExceptionally(e);
            }
        });
        try (NativeImage full = pending.get(10, TimeUnit.SECONDS)) {
            return encode(full, maxEdge, region, format, quality);
        } catch (InterruptedException e) {
            // The readback is queued on the render thread already. Waiting for it, within the same limit, keeps it
            // inside this call: a caller that gives up and asks again cannot pile readbacks up on that thread.
            settle(pending, deadline);
            Thread.currentThread().interrupt();
            throw new ApiError("interrupted", "stopped while capturing the screen");
        } catch (TimeoutException e) {
            dropLate(pending);
            throw new ApiError("capture_failed", "could not capture the screen: " + e, "the window may be minimized");
        } catch (ExecutionException | IOException e) {
            throw new ApiError("capture_failed", "could not capture the screen: " + e,
                    "the window may be minimized");
        }
    }

    /** Waits, ignoring interrupts, until the capture arrives or the deadline passes, then frees it either way. */
    private static void settle(CompletableFuture<NativeImage> pending, long deadline) {
        boolean interrupted = false;
        long left;
        while (!pending.isDone() && (left = deadline - System.nanoTime()) > 0) {
            try {
                pending.get(left, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            } catch (ExecutionException | TimeoutException | CancellationException e) {
                break;
            }
        }
        dropLate(pending);
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** The caller stopped waiting: the capture is closed whether it arrives later or arrived just now. */
    private static void dropLate(CompletableFuture<NativeImage> pending) {
        if (!pending.cancel(false) && pending.state() == Future.State.SUCCESS) {
            pending.resultNow().close();
        }
    }

    private static Frame encode(NativeImage full, int maxEdge, double[] region, String format, float quality) throws IOException {
        int x0 = 0;
        int y0 = 0;
        int cw = full.getWidth();
        int ch = full.getHeight();
        if (region != null) {
            x0 = clamp((int) (region[0] * full.getWidth()), 0, full.getWidth() - 1);
            y0 = clamp((int) (region[1] * full.getHeight()), 0, full.getHeight() - 1);
            cw = clamp((int) (region[2] * full.getWidth()) - x0, 1, full.getWidth() - x0);
            ch = clamp((int) (region[3] * full.getHeight()) - y0, 1, full.getHeight() - y0);
        }
        double scale = Math.min(1.0, (double) maxEdge / Math.max(cw, ch));
        int w = Math.max(1, (int) Math.round(cw * scale));
        int h = Math.max(1, (int) Math.round(ch * scale));
        // Box filter, into plain 0xRRGGBB: readable GUI text survives the downscale.
        int[] rgb = new int[w * h];
        for (int y = 0; y < h; y++) {
            int sy0 = y0 + y * ch / h;
            int sy1 = Math.max(sy0 + 1, y0 + (y + 1) * ch / h);
            for (int x = 0; x < w; x++) {
                int sx0 = x0 + x * cw / w;
                int sx1 = Math.max(sx0 + 1, x0 + (x + 1) * cw / w);
                long r = 0;
                long g = 0;
                long b = 0;
                int n = 0;
                for (int sy = sy0; sy < sy1; sy++) {
                    for (int sx = sx0; sx < sx1; sx++) {
                        // NativeImage.getPixel is ARGB here (26.1), red in the third byte.
                        int argb = full.getPixel(sx, sy);
                        r += (argb >> 16) & 0xFF;
                        g += (argb >> 8) & 0xFF;
                        b += argb & 0xFF;
                        n++;
                    }
                }
                rgb[y * w + x] = (int) (r / n) << 16 | (int) (g / n) << 8 | (int) (b / n);
            }
        }
        if ("jpeg".equals(format)) {
            return new Frame(jpeg(rgb, w, h, quality), w, h, "image/jpeg");
        }
        try (NativeImage out = new NativeImage(w, h, false)) {
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int p = rgb[y * w + x];
                    out.setPixel(x, y, 0xFF000000 | p);
                }
            }
            Path temp = Files.createTempFile("cogito-frame", ".png");
            try {
                out.writeToFile(temp);
                return new Frame(Files.readAllBytes(temp), w, h, "image/png");
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    /** With the JDK's own encoder, from the pixels alone: no AWT drawing, which the game's window would not like. */
    private static byte[] jpeg(int[] rgb, int w, int h, float quality) throws IOException {
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, w, h, rgb, 0, w);
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ImageOutputStream out = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(out);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(Math.max(0.05f, Math.min(1f, quality)));
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    private static int clamp(int value, int low, int high) {
        return Math.max(low, Math.min(high, value));
    }
}
