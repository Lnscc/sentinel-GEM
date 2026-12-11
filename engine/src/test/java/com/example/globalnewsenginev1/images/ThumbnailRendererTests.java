package com.example.globalnewsenginev1.images;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32;
import java.util.Base64;

import static org.assertj.core.api.Assertions.*;

class ThumbnailRendererTests {
    private final ThumbnailRenderer renderer = new ThumbnailRenderer();

    @Test
    void producesSmallJpegWithCenteredCoverCrop() throws Exception {
        var image = new BufferedImage(600, 600, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(Color.RED);
        graphics.fillRect(0, 0, 600, 600);
        graphics.setColor(Color.GREEN);
        graphics.fillRect(0, 150, 600, 300);
        graphics.dispose();
        var original = png(image);
        byte[] result = renderer.render(original);
        var thumbnail = ImageIO.read(new ByteArrayInputStream(result));
        assertThat(thumbnail.getWidth()).isEqualTo(152);
        assertThat(thumbnail.getHeight()).isEqualTo(88);
        assertThat(new Color(thumbnail.getRGB(76, 44)).getGreen()).isGreaterThan(240);
        assertThat(new Color(thumbnail.getRGB(76, 0)).getRed()).isGreaterThan(220);
        assertThat(result[0] & 255).isEqualTo(0xff);
        assertThat(result[1] & 255).isEqualTo(0xd8);
    }

    @Test
    void doesNotUpscaleSmallImagesAndFlattensAlphaOntoWhite() throws Exception {
        var source = new BufferedImage(20, 10, BufferedImage.TYPE_INT_ARGB);
        var result = ImageIO.read(new ByteArrayInputStream(renderer.render(png(source))));
        assertThat(result.getWidth()).isEqualTo(20);
        assertThat(result.getHeight()).isEqualTo(10);
        assertThat(new Color(result.getRGB(0, 0)).getRed()).isGreaterThan(245);
    }

    @Test
    void decodesWebpSourcesWithoutNativeLibraries() throws Exception {
        // A 4x4 red square encoded with the browser's WebP encoder; no external image fixture.
        byte[] source = Base64.getDecoder().decode(
                "UklGRjwAAABXRUJQVlA4IDAAAADQAQCdASoEAAQAAUAmJaACdLoB+AADsAD+8ut//NgVzXPv9//S4P0uD9Lg/9KQAAA=");
        var result = ImageIO.read(new ByteArrayInputStream(renderer.render(source)));
        assertThat(result.getWidth()).isEqualTo(4);
        assertThat(result.getHeight()).isEqualTo(4);
        assertThat(new Color(result.getRGB(1, 1)).getRed()).isGreaterThan(240);
    }

    @Test
    void rejectsUnsupportedContentAndOversizedDimensionsBeforeDecode() throws Exception {
        assertThatThrownBy(() -> renderer.render("not an image".getBytes())).isInstanceOf(IOException.class);
        byte[] header = png(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB));
        ByteBuffer.wrap(header).putInt(16, 10_000).putInt(20, 10_000);
        var crc = new CRC32();
        crc.update(header, 12, 17);
        ByteBuffer.wrap(header).putInt(29, (int) crc.getValue());
        assertThatThrownBy(() -> renderer.render(header)).isInstanceOf(IOException.class)
                .hasMessageContaining("dimensions");
    }

    private byte[] png(BufferedImage image) throws IOException {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }
}
