package com.bolna.ai.service;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;

import com.bolna.ai.dto.CallPageDetails;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.qrcode.QRCodeWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.TOO_MANY_REQUESTS;

@Service
public class CallPageService {
    private final CallPageDetails details;
    private final byte[] qr;
    private final VoiceTurnService turns;
    private final Semaphore concurrentTurns;
    private final int turnsPerMinute;
    private long windowStart = System.nanoTime();
    private int turnsInWindow;

    CallPageService(VoiceTurnService turns, @Value("${bolna.call-page.public-origin}") URI origin,
            @Value("${bolna.call-page.phone-number}") String phoneNumber,
            @Value("${bolna.call-page.browser-voice-enabled}") boolean browserVoiceEnabled,
            @Value("${bolna.call-page.max-concurrent-turns}") int maxConcurrentTurns,
            @Value("${bolna.call-page.turns-per-minute}") int turnsPerMinute) throws IOException, WriterException {
        if (!validOrigin(origin) || (!phoneNumber.isEmpty() && !phoneNumber.matches("\\+[1-9][0-9]{1,14}"))
                || maxConcurrentTurns < 1 || turnsPerMinute < 1) {
            throw new IllegalArgumentException("Invalid call page origin, phone number, or voice limits");
        }
        this.turns = turns;
        this.details = new CallPageDetails(origin.resolve("/call").toString(), phoneNumber, browserVoiceEnabled);
        this.qr = qr(details.url());
        this.concurrentTurns = new Semaphore(maxConcurrentTurns);
        this.turnsPerMinute = turnsPerMinute;
    }

    public CallPageDetails details() {
        return details;
    }

    public byte[] qrImage() {
        return qr.clone();
    }

    public byte[] speak(Resource audio) throws IOException {
        if (!details.browserVoiceEnabled()) {
            throw new ResponseStatusException(NOT_FOUND);
        }
        if (!concurrentTurns.tryAcquire()) {
            throw new ResponseStatusException(TOO_MANY_REQUESTS, "Voice agent is busy");
        }
        try {
            reserveTurn();
            return turns.render(audio);
        } finally {
            concurrentTurns.release();
        }
    }

    private synchronized void reserveTurn() {
        long now = System.nanoTime();
        if (now - windowStart >= TimeUnit.MINUTES.toNanos(1)) {
            windowStart = now;
            turnsInWindow = 0;
        }
        if (turnsInWindow >= turnsPerMinute) {
            throw new ResponseStatusException(TOO_MANY_REQUESTS, "Voice agent is busy");
        }
        turnsInWindow++;
    }

    private static boolean validOrigin(URI origin) {
        String host = origin.getHost();
        boolean local = "localhost".equals(host) || "127.0.0.1".equals(host);
        return host != null && ("https".equals(origin.getScheme()) || (local && "http".equals(origin.getScheme())))
                && origin.getUserInfo() == null && origin.getQuery() == null && origin.getFragment() == null
                && (origin.getPath().isEmpty() || "/".equals(origin.getPath()));
    }

    private static byte[] qr(String url) throws WriterException, IOException {
        var bits = new QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 352, 352);
        var image = new BufferedImage(bits.getWidth(), bits.getHeight(), BufferedImage.TYPE_BYTE_BINARY);
        for (int y = 0; y < bits.getHeight(); y++) {
            for (int x = 0; x < bits.getWidth(); x++) {
                image.setRGB(x, y, bits.get(x, y) ? 0xff000000 : 0xffffffff);
            }
        }
        try (var output = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", output);
            return output.toByteArray();
        }
    }
}
