import com.example.globalnewsenginev1.images.ThumbnailRenderer;
import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/** Measures the production renderer against unchanged, already downloaded source files. */
public class ThumbnailProbe {
    public static void main(String[] args) throws Exception {
        var renderer = new ThumbnailRenderer();
        Path originals = Path.of(args[0]);
        Path output = Path.of(args[1]);
        Files.createDirectories(output);
        try (var files = Files.list(originals)) {
            for (Path original : files.filter(Files::isRegularFile).sorted().toList()) {
                byte[] source = Files.readAllBytes(original);
                long firstStarted = System.nanoTime();
                try {
                    byte[] image = renderer.render(source);
                    long firstNs = System.nanoTime() - firstStarted;
                    long[] repeated = new long[5];
                    for (int i = 0; i < repeated.length; i++) {
                        long started = System.nanoTime();
                        renderer.render(source);
                        repeated[i] = System.nanoTime() - started;
                    }
                    Arrays.sort(repeated);
                    var decoded = ImageIO.read(new ByteArrayInputStream(image));
                    String filename = original.getFileName() + ".jpg";
                    Files.write(output.resolve(filename), image);
                    System.out.printf("%s\tok\t%d\t%d\t%d\t%d\t%d\t%d\t%s%n",
                            original.getFileName(), source.length, image.length, firstNs,
                            repeated[2], decoded.getWidth(), decoded.getHeight(), filename);
                } catch (java.io.IOException ex) {
                    System.out.printf("%s\tfallback\t%d\t0\t%d\t0\t0\t0\t%s%n",
                            original.getFileName(), source.length, System.nanoTime() - firstStarted,
                            ex.getMessage().replace('\t', ' ').replace('\n', ' '));
                }
            }
        }
    }
}
