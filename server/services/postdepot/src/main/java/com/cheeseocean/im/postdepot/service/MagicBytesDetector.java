package com.cheeseocean.im.postdepot.service;

import com.cheeseocean.im.common.api.media.MediaType;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;

/**
 * 基于对象头部字节（Magic Bytes）的真实文件格式探测器。
 *
 * <p>用于 {@code VERIFYING} 阶段防范“伪造扩展名 / 伪造 Content-Type”（如将 HTML/SVG 脚本伪装成 JPEG/PNG），
 * 无需拉取完整文件本体。</p>
 *
 * @author xxxcrel
 */
public class MagicBytesDetector {

    public static final int PROBE_LENGTH_BYTES = 16 * 1024;

    /**
     * 从文件头部字节推断真实 MIME 类型；无法识别时返回空。
     */
    public Optional<String> detectMimeType(byte[] header) {
        if (header == null || header.length == 0) {
            return Optional.empty();
        }
        if (startsWith(header, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) {
            return Optional.of("image/png");
        }
        if (startsWith(header, 0xFF, 0xD8, 0xFF)) {
            return Optional.of("image/jpeg");
        }
        if (startsWithAscii(header, "GIF87a") || startsWithAscii(header, "GIF89a")) {
            return Optional.of("image/gif");
        }
        if (header.length >= 12 && startsWithAscii(header, "RIFF") && matchesAsciiAt(header, 8, "WEBP")) {
            return Optional.of("image/webp");
        }
        if (startsWith(header, 0x42, 0x4D)) {
            return Optional.of("image/bmp");
        }
        if (startsWithAscii(header, "%PDF-")) {
            return Optional.of("application/pdf");
        }
        if (header.length >= 12 && matchesAsciiAt(header, 4, "ftyp")) {
            String brand = new String(header, 8, 4, StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
            if (brand.startsWith("m4a")) {
                return Optional.of("audio/mp4");
            }
            if (brand.startsWith("heic") || brand.startsWith("heix") || brand.startsWith("avif")) {
                return Optional.of(brand.startsWith("avif") ? "image/avif" : "image/heic");
            }
            return Optional.of("video/mp4");
        }
        if (startsWithAscii(header, "OggS")) {
            return Optional.of("audio/ogg");
        }
        if (startsWithAscii(header, "ID3") || (header.length >= 2 && (header[0] & 0xFF) == 0xFF && (header[1] & 0xE0) == 0xE0)) {
            return Optional.of("audio/mpeg");
        }
        if (header.length >= 12 && startsWithAscii(header, "RIFF") && matchesAsciiAt(header, 8, "WAVE")) {
            return Optional.of("audio/wav");
        }
        if (startsWithAscii(header, "fLaC")) {
            return Optional.of("audio/flac");
        }
        if (startsWith(header, 0x1A, 0x45, 0xDF, 0xA3)) {
            return Optional.of("video/webm");
        }
        if (startsWith(header, 0x50, 0x4B, 0x03, 0x04)
                || startsWith(header, 0x50, 0x4B, 0x05, 0x06)
                || startsWith(header, 0x50, 0x4B, 0x07, 0x08)) {
            return Optional.of("application/zip");
        }
        if (startsWith(header, 0x1F, 0x8B)) {
            return Optional.of("application/gzip");
        }
        if (looksLikeActiveMarkup(header)) {
            return Optional.of("text/html");
        }
        return Optional.empty();
    }

    /**
     * 校验探测结果是否符合目标 {@link MediaType} 的安全策略，并返回最终落库 MIME。
     */
    public Optional<String> validateAndResolveMime(MediaType mediaType, String declaredMime, byte[] header) {
        Optional<String> detected = detectMimeType(header);
        if (mediaType == MediaType.IMAGE || mediaType == MediaType.AVATAR) {
            if (detected.isEmpty() || !detected.get().startsWith("image/")) {
                return Optional.empty();
            }
            return detected;
        }
        if (mediaType == MediaType.VOICE) {
            if (detected.isEmpty()) {
                return Optional.empty();
            }
            String detectedMime = detected.get();
            String normalizedDeclared = declaredMime == null ? "" : declaredMime.trim().toLowerCase(Locale.ROOT);
            if (detectedMime.startsWith("audio/")) {
                return detected;
            }
            if ("video/webm".equals(detectedMime)) {
                return Optional.of(normalizedDeclared.startsWith("audio/webm") ? "audio/webm" : detectedMime);
            }
            if ("video/mp4".equals(detectedMime) && normalizedDeclared.startsWith("audio/")) {
                return Optional.of("audio/mp4");
            }
            return Optional.empty();
        }
        if (mediaType == MediaType.VIDEO) {
            if (detected.isEmpty() || !detected.get().startsWith("video/")) {
                return Optional.empty();
            }
            return detected;
        }
        // 普通 FILE 类型允许任意合法文档/二进制，但禁止将探测到的可执行 HTML 伪装为安全 MIME；下载端强制 attachment。
        if (detected.isPresent()) {
            return detected;
        }
        String fallback = (declaredMime == null || declaredMime.isBlank())
                ? "application/octet-stream"
                : declaredMime.trim().toLowerCase(Locale.ROOT);
        return Optional.of(fallback);
    }

    private static boolean looksLikeActiveMarkup(byte[] header) {
        int inspectLen = Math.min(header.length, 512);
        String prefix = new String(header, 0, inspectLen, StandardCharsets.UTF_8)
                .trim()
                .toLowerCase(Locale.ROOT);
        return prefix.startsWith("<!doctype html")
                || prefix.startsWith("<html")
                || prefix.startsWith("<svg")
                || prefix.startsWith("<script")
                || (prefix.startsWith("<?xml") && prefix.contains("<svg"));
    }

    private static boolean startsWith(byte[] data, int... bytes) {
        if (data.length < bytes.length) {
            return false;
        }
        for (int i = 0; i < bytes.length; i++) {
            if ((data[i] & 0xFF) != bytes[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean startsWithAscii(byte[] data, String ascii) {
        return matchesAsciiAt(data, 0, ascii);
    }

    private static boolean matchesAsciiAt(byte[] data, int offset, String ascii) {
        if (data.length < offset + ascii.length()) {
            return false;
        }
        for (int i = 0; i < ascii.length(); i++) {
            if ((data[offset + i] & 0xFF) != ascii.charAt(i)) {
                return false;
            }
        }
        return true;
    }
}
