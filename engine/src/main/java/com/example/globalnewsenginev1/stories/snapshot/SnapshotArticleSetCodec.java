package com.example.globalnewsenginev1.stories.snapshot;

import org.roaringbitmap.longlong.Roaring64NavigableMap;
import org.springframework.dao.DataIntegrityViolationException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.zip.CRC32C;

/** Versioned, checksummed portable Roaring64 data; no JVM-global serialization settings. */
@org.springframework.modulith.NamedInterface("article-sets")
public final class SnapshotArticleSetCodec {
    private static final int FORMAT = 0x53415301;

    private SnapshotArticleSetCodec() {}

    public static byte[] encode(Roaring64NavigableMap articles) {
        try {
            // The portable format orders high buckets unsigned, regardless of the caller's comparator.
            var portable = new Roaring64NavigableMap(false);
            portable.or(articles);
            portable.runOptimize();
            var bytes = new ByteArrayOutputStream();
            var output = new DataOutputStream(bytes);
            output.writeInt(FORMAT);
            portable.serializePortable(output);
            byte[] data = bytes.toByteArray();
            var checksum = new CRC32C();
            checksum.update(data);
            output.writeInt((int) checksum.getValue());
            return bytes.toByteArray();
        } catch (IOException exception) {
            throw new DataIntegrityViolationException("Cannot encode snapshot article set", exception);
        }
    }

    public static Roaring64NavigableMap decode(byte[] data) {
        if (data == null || data.length < 16) throw corrupt(null);
        try {
            var input = new DataInputStream(new ByteArrayInputStream(data));
            if (input.readInt() != FORMAT) throw corrupt(null);
            var checksum = new CRC32C();
            checksum.update(data, 0, data.length - Integer.BYTES);
            var expected = new DataInputStream(new ByteArrayInputStream(data, data.length - 4, 4));
            if ((int) checksum.getValue() != expected.readInt()) throw corrupt(null);
            var payload = new DataInputStream(new ByteArrayInputStream(data, 4, data.length - 8));
            var articles = new Roaring64NavigableMap(false);
            articles.deserializePortable(payload);
            if (payload.available() != 0 || !articles.validate()) throw corrupt(null);
            return articles;
        } catch (IOException | RuntimeException exception) {
            throw corrupt(exception);
        }
    }

    private static DataIntegrityViolationException corrupt(Exception cause) {
        return new DataIntegrityViolationException("Invalid snapshot article set", cause);
    }
}
