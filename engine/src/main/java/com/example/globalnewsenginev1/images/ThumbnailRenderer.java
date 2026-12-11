package com.example.globalnewsenginev1.images;

import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

@Component
public class ThumbnailRenderer {
    static final int WIDTH = 152;
    static final int HEIGHT = 88;
    static final long MAX_PIXELS = 20_000_000;

    public byte[] render(byte[] original) throws IOException {
        // Memory-backed streams prevent ImageIO from retaining original files on disk.
        try (var input = new javax.imageio.stream.MemoryCacheImageInputStream(new ByteArrayInputStream(original))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("Unsupported image");
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS) {
                    throw new IOException("Image dimensions exceed limit");
                }
                double scale = Math.min(1, Math.max((double) WIDTH / width, (double) HEIGHT / height));
                int targetWidth = Math.min(WIDTH, Math.max(1, (int) Math.round(width * scale)));
                int targetHeight = Math.min(HEIGHT, Math.max(1, (int) Math.round(height * scale)));
                var source = reader.read(0);
                var thumbnail = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
                var graphics = thumbnail.createGraphics();
                try {
                    graphics.setColor(Color.WHITE);
                    graphics.fillRect(0, 0, targetWidth, targetHeight);
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    int drawnWidth = Math.max(1, (int) Math.round(width * scale));
                    int drawnHeight = Math.max(1, (int) Math.round(height * scale));
                    graphics.drawImage(source, (targetWidth - drawnWidth) / 2, (targetHeight - drawnHeight) / 2,
                            drawnWidth, drawnHeight, null);
                } finally {
                    graphics.dispose();
                    source.flush();
                }
                var bytes = new ByteArrayOutputStream();
                var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
                try (var output = new javax.imageio.stream.MemoryCacheImageOutputStream(bytes)) {
                    writer.setOutput(output);
                    var parameters = writer.getDefaultWriteParam();
                    parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                    parameters.setCompressionQuality(.8f);
                    writer.write(null, new javax.imageio.IIOImage(thumbnail, null, null), parameters);
                } finally {
                    writer.dispose();
                    thumbnail.flush();
                }
                return bytes.toByteArray();
            } catch (IllegalArgumentException ex) {
                throw new IOException("Invalid image", ex);
            } finally {
                reader.dispose();
            }
        }
    }
}
