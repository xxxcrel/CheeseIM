package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.media.MediaType;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class MagicBytesDetectorTest {

    private final MagicBytesDetector detector = new MagicBytesDetector();

    @Test
    void shouldDetectRealImageAudioVideoAndDocumentMagicBytes() {
        byte[] png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00};
        byte[] jpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};
        byte[] pdf = "%PDF-1.7\n...".getBytes(StandardCharsets.US_ASCII);
        byte[] mp4 = new byte[]{0x00, 0x00, 0x00, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        byte[] ogg = "OggS\u0000\u0002".getBytes(StandardCharsets.US_ASCII);

        assertThat(detector.validateAndResolveMime(MediaType.IMAGE, "application/octet-stream", png))
                .contains("image/png");
        assertThat(detector.validateAndResolveMime(MediaType.AVATAR, "image/png", jpeg))
                .contains("image/jpeg");
        assertThat(detector.validateAndResolveMime(MediaType.FILE, "application/octet-stream", pdf))
                .contains("application/pdf");
        assertThat(detector.validateAndResolveMime(MediaType.VIDEO, "video/mp4", mp4))
                .contains("video/mp4");
        assertThat(detector.validateAndResolveMime(MediaType.VOICE, "audio/ogg", ogg))
                .contains("audio/ogg");
    }

    @Test
    void shouldRejectSpoofedHtmlOrSvgDisguisedAsImage() {
        byte[] html = "<!DOCTYPE html><html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8);
        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" onload=\"alert(1)\"/>".getBytes(StandardCharsets.UTF_8);
        byte[] plain = "just plain text".getBytes(StandardCharsets.UTF_8);

        assertThat(detector.validateAndResolveMime(MediaType.IMAGE, "image/jpeg", html)).isEmpty();
        assertThat(detector.validateAndResolveMime(MediaType.AVATAR, "image/png", svg)).isEmpty();
        assertThat(detector.validateAndResolveMime(MediaType.IMAGE, "image/jpeg", plain)).isEmpty();
        assertThat(detector.validateAndResolveMime(MediaType.FILE, "text/plain", plain)).contains("text/plain");
    }
}
