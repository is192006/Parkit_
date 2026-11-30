package com.parkit.service;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.parkit.domain.entity.Booking;
import com.parkit.domain.enums.BookingStatus;
import com.parkit.exception.InvalidStateTransitionException;
import com.parkit.exception.ResourceNotFoundException;
import com.parkit.repository.BookingRepository;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * QR code for a CONFIRMED booking (FR-47). The payload is ONLY the opaque random booking
 * reference: no name, vehicle, time, price or any other customer data (BR-29). Holding the
 * reference alone reveals nothing; admins look the booking up through authenticated endpoints.
 */
@Service
public class QrCodeService {

    static final int SIZE = 300;

    private final BookingRepository bookingRepository;

    public QrCodeService(BookingRepository bookingRepository) {
        this.bookingRepository = bookingRepository;
    }

    /** PNG of the customer's own CONFIRMED booking; other customers' bookings are "not found". */
    @Transactional(readOnly = true)
    public byte[] pngFor(Long customerId, String reference) {
        Booking booking = bookingRepository.findByBookingReference(reference)
                .filter(b -> b.getCustomer().getId().equals(customerId))
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found."));
        if (booking.getStatus() != BookingStatus.CONFIRMED) {
            throw new InvalidStateTransitionException(
                    "A QR code is available only for a confirmed booking; this booking is %s."
                            .formatted(booking.getStatus()));
        }
        return png(booking.getBookingReference());
    }

    static byte[] png(String payload) {
        try {
            BitMatrix matrix = new QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, SIZE, SIZE,
                    Map.of(EncodeHintType.MARGIN, 4)); // ISO/IEC 18004 quiet zone: 4 modules
            BufferedImage image = new BufferedImage(matrix.getWidth(), matrix.getHeight(),
                    BufferedImage.TYPE_INT_RGB);
            for (int x = 0; x < matrix.getWidth(); x++) {
                for (int y = 0; y < matrix.getHeight(); y++) {
                    image.setRGB(x, y, matrix.get(x, y) ? 0x000000 : 0xFFFFFF);
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(image, "png", out);
            return out.toByteArray();
        } catch (WriterException | IOException e) {
            throw new IllegalStateException("QR code generation failed", e);
        }
    }
}
