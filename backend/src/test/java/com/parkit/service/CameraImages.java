package com.parkit.service;

import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.awt.image.ConvolveOp;
import java.awt.image.Kernel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/**
 * Test-only "camera" images of the server's real QR code ({@link QrCodeService#png}): the code as a
 * phone screen or printout seen by a tablet camera, with rotation, perspective-like shear, scale,
 * uneven lighting, lens blur, sensor noise, reduced contrast and JPEG compression. Seeded, so every
 * run produces the same frames for the same reference.
 */
public final class CameraImages {

    private CameraImages() {
    }

    /** The exact PNG the server serves for a booking reference. */
    public static BufferedImage serverQr(String reference) {
        try {
            return ImageIO.read(new ByteArrayInputStream(QrCodeService.png(reference)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** One distorted camera frame of {@code qr}, {@code width} x {@code height}. */
    public static BufferedImage frame(BufferedImage qr, Random rnd, int width, int height) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        // Desk surface with uneven lighting (a lamp on one side).
        int dark = 70 + rnd.nextInt(40);
        int light = 150 + rnd.nextInt(50);
        g.setPaint(new GradientPaint(0, 0, new Color(light, light, light - 10), width, height, new Color(dark, dark, dark + 5)));
        g.fillRect(0, 0, width, height);

        // The code fills 40-60 % of the frame height, rotated up to +/-15 degrees, sheared (tilted phone).
        double side = height * (0.40 + rnd.nextDouble() * 0.20);
        double scale = side / qr.getWidth();
        AffineTransform t = new AffineTransform();
        t.translate(width / 2.0 + (rnd.nextDouble() - 0.5) * width * 0.15, height / 2.0 + (rnd.nextDouble() - 0.5) * height * 0.12);
        t.rotate(Math.toRadians((rnd.nextDouble() - 0.5) * 30));
        t.shear((rnd.nextDouble() - 0.5) * 0.16, (rnd.nextDouble() - 0.5) * 0.16);
        t.scale(scale, scale);
        t.translate(-qr.getWidth() / 2.0, -qr.getHeight() / 2.0);
        g.drawImage(qr, t, null);
        // A soft glare band across the screen.
        g.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 0), width, height / 2f, new Color(255, 255, 255, 40 + rnd.nextInt(30)), true));
        g.fillRect(0, 0, width, height);
        g.dispose();

        // Lens blur.
        float[] k = new float[9];
        java.util.Arrays.fill(k, 1f / 9f);
        BufferedImage blurred = new ConvolveOp(new Kernel(3, 3, k), ConvolveOp.EDGE_NO_OP, null).filter(img, null);

        // Lower contrast and sensor noise.
        double contrast = 0.75 + rnd.nextDouble() * 0.15;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int rgb = blurred.getRGB(x, y);
                int noise = (int) Math.round(rnd.nextGaussian() * 7);
                int r = clamp((int) (((rgb >> 16) & 255) * contrast + 20) + noise);
                int gr = clamp((int) (((rgb >> 8) & 255) * contrast + 20) + noise);
                int b = clamp((int) ((rgb & 255) * contrast + 20) + noise);
                blurred.setRGB(x, y, (r << 16) | (gr << 8) | b);
            }
        }
        // Camera JPEG compression.
        try {
            return ImageIO.read(new ByteArrayInputStream(jpeg(blurred, 0.7f)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }

    public static byte[] jpeg(BufferedImage img, float quality) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             MemoryCacheImageOutputStream ios = new MemoryCacheImageOutputStream(out)) {
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.setOutput(ios);
            writer.write(null, new IIOImage(img, null, null), param);
            writer.dispose();
            ios.flush();
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Frames as a Y4M (YUV4MPEG2, 4:2:0) video, the format Chromium's fake camera
     * ({@code --use-file-for-fake-video-capture}) plays in a loop.
     */
    public static byte[] y4m(List<BufferedImage> frames, int fps) {
        int w = frames.get(0).getWidth();
        int h = frames.get(0).getHeight();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("YUV4MPEG2 W%d H%d F%d:1 Ip A1:1 C420jpeg\n".formatted(w, h, fps).getBytes(StandardCharsets.US_ASCII));
        for (BufferedImage f : frames) {
            out.writeBytes("FRAME\n".getBytes(StandardCharsets.US_ASCII));
            byte[] yPlane = new byte[w * h];
            byte[] u = new byte[(w / 2) * (h / 2)];
            byte[] v = new byte[(w / 2) * (h / 2)];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int rgb = f.getRGB(x, y);
                    int r = (rgb >> 16) & 255;
                    int g = (rgb >> 8) & 255;
                    int b = rgb & 255;
                    yPlane[y * w + x] = (byte) clamp((int) Math.round(0.299 * r + 0.587 * g + 0.114 * b));
                    if (x % 2 == 0 && y % 2 == 0) {
                        int i = (y / 2) * (w / 2) + x / 2;
                        u[i] = (byte) clamp((int) Math.round(-0.169 * r - 0.331 * g + 0.5 * b + 128));
                        v[i] = (byte) clamp((int) Math.round(0.5 * r - 0.419 * g - 0.081 * b + 128));
                    }
                }
            }
            out.writeBytes(yPlane);
            out.writeBytes(u);
            out.writeBytes(v);
        }
        return out.toByteArray();
    }
}
