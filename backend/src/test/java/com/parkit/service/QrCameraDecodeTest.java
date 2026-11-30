package com.parkit.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The server's QR codes stay readable in realistic camera conditions (F5 arrival desk). Frames are
 * distorted like a tablet camera sees a phone screen (see {@link CameraImages}) and decoded with
 * ZXing's camera-oriented detector, NOT the pure-barcode mode. Like a real scanner, a code may take
 * a few frames; every code must be read within {@value #FRAMES_PER_CODE} frames. Seeded, so the
 * result is the same on every run.
 */
class QrCameraDecodeTest {

    private static final int CODES = 150;
    private static final int FRAMES_PER_CODE = 8;

    private static String decode(BufferedImage img) {
        int[] px = img.getRGB(0, 0, img.getWidth(), img.getHeight(), null, 0, img.getWidth());
        try {
            return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
                            new RGBLuminanceSource(img.getWidth(), img.getHeight(), px))),
                    Map.of(DecodeHintType.TRY_HARDER, Boolean.TRUE)).getText();
        } catch (ReaderException e) {
            return null;
        }
    }

    @Test
    void everyBookingReferenceIsReadFromDistortedCameraFramesWithinAFewFrames() {
        Random rnd = new Random(20_261_120L);
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        int firstFrameHits = 0;
        int totalFrames = 0;
        List<String> unread = new ArrayList<>();
        for (int i = 0; i < CODES; i++) {
            byte[] bytes = new byte[16];
            rnd.nextBytes(bytes);
            String ref = enc.encodeToString(bytes); // same shape as BookingReferenceGenerator
            BufferedImage qr = CameraImages.serverQr(ref);
            boolean read = false;
            for (int f = 0; f < FRAMES_PER_CODE && !read; f++) {
                totalFrames++;
                String text = decode(CameraImages.frame(qr, rnd, 640, 480));
                if (text != null) {
                    assertThat(text).as("decoded payload").isEqualTo(ref);
                    read = true;
                    if (f == 0) {
                        firstFrameHits++;
                    }
                }
            }
            if (!read) {
                unread.add(ref);
            }
        }
        assertThat(unread).as("codes not read within %d frames", FRAMES_PER_CODE).isEmpty();
        // Most single frames read on their own; retries cover the rest.
        assertThat(firstFrameHits).as("first-frame reads of %d (%d frames tried)", CODES, totalFrames)
                .isGreaterThanOrEqualTo(CODES * 80 / 100);
    }

    @Test
    void anUndistortedServerImageIsReadByTheCameraDetectorToo() {
        String ref = "dxLob7q65Xg2DvstYkRpkY";
        assertThat(decode(CameraImages.serverQr(ref))).isEqualTo(ref);
    }
}
