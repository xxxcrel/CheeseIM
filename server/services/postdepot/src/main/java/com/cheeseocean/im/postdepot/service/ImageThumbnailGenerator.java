package com.cheeseocean.im.postdepot.service;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;

/**
 * 纯 JDK 无头图片缩略图生成器：在解码前先检查图像尺寸上限以防解压炸弹，
 * 按比例缩放至目标边长内并保留透明通道。
 *
 * @author xxxcrel
 */
public class ImageThumbnailGenerator {

    static {
        System.setProperty("java.awt.headless", "true");
    }

    /**
     * 基于原始图片字节生成缩略图。
     *
     * @param sourceBytes  原始图片字节
     * @param maxDimension 缩略图最长边上限（像素）
     * @param maxPixels    允许解码的最大像素总数（width * height），防图片炸弹
     * @return 缩略图字节与原图/缩略图尺寸信息
     */
    public ThumbnailResult generate(byte[] sourceBytes, int maxDimension, long maxPixels) {
        if (sourceBytes == null || sourceBytes.length == 0) {
            throw new IllegalArgumentException("Source image bytes must not be empty");
        }
        int boundedMaxDim = Math.max(32, maxDimension);
        long boundedMaxPixels = Math.max(1_000_000L, maxPixels);

        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(sourceBytes))) {
            if (iis == null) {
                throw new IllegalArgumentException("Unsupported image stream");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw new IllegalArgumentException("No ImageReader available for source image");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int origWidth = reader.getWidth(0);
                int origHeight = reader.getHeight(0);
                if (origWidth <= 0 || origHeight <= 0) {
                    throw new IllegalArgumentException("Invalid image dimensions: " + origWidth + "x" + origHeight);
                }
                long pixels = (long) origWidth * (long) origHeight;
                if (pixels > boundedMaxPixels) {
                    throw new IllegalArgumentException(
                            "Image pixel count " + pixels + " exceeds limit " + boundedMaxPixels);
                }
                BufferedImage original = reader.read(0);
                if (original == null) {
                    throw new IllegalArgumentException("Failed to decode image");
                }
                return scaleAndEncode(original, origWidth, origHeight, boundedMaxDim);
            } finally {
                reader.dispose();
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to generate image thumbnail", ex);
        }
    }

    private static ThumbnailResult scaleAndEncode(
            BufferedImage original,
            int origWidth,
            int origHeight,
            int maxDimension) throws IOException {
        int targetWidth = origWidth;
        int targetHeight = origHeight;
        int longest = Math.max(origWidth, origHeight);
        if (longest > maxDimension) {
            double ratio = (double) maxDimension / (double) longest;
            targetWidth = Math.max(1, (int) Math.round(origWidth * ratio));
            targetHeight = Math.max(1, (int) Math.round(origHeight * ratio));
        }

        boolean hasAlpha = original.getColorModel().hasAlpha();
        int imageType = hasAlpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB;
        BufferedImage scaled = new BufferedImage(targetWidth, targetHeight, imageType);
        Graphics2D g2d = scaled.createGraphics();
        try {
            g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2d.drawImage(original, 0, 0, targetWidth, targetHeight, null);
        } finally {
            g2d.dispose();
        }

        String format = hasAlpha ? "png" : "jpg";
        String mimeType = hasAlpha ? "image/png" : "image/jpeg";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(scaled, format, out)) {
            throw new IOException("ImageIO writer unavailable for format " + format);
        }
        return new ThumbnailResult(
                out.toByteArray(),
                mimeType,
                format,
                origWidth,
                origHeight,
                targetWidth,
                targetHeight);
    }

    /**
     * 缩略图生成结果。
     */
    public record ThumbnailResult(
            byte[] bytes,
            String mimeType,
            String fileExtension,
            int originalWidth,
            int originalHeight,
            int thumbWidth,
            int thumbHeight
    ) {
    }
}
