package com.github.xandergos.terraindiffusionmc.pipeline.onnx;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * Builds a small ONNX graph referencing offsets in the original verified ONNX file.
 * No weight is copied to another file or materialized as a Java byte array.
 * Only the three fixed model schemas are accepted. Tensor shapes and graph nodes
 * are copied verbatim. See ONNX IR ModelProto.graph / GraphProto.initializer /
 * TensorProto.raw_data, external_data and data_location.
 */
final class ExternalWeights {
    private static final Logger LOG = LoggerFactory.getLogger(ExternalWeights.class);
    private static final int LIMIT = 2 * 1024 * 1024;
    private static final Map<String, String> EXPECTED = Map.of(
            "coarse_model.onnx", "5ec9fc8a927eec5762e461274ee25118bc80b9f084286f2881172869133444dd",
            "base_model.onnx", "361a4575f173a6ada7a23d951c40c36716974c0fcc91908e0a6e5682b88efabb",
            "decoder_model.onnx", "113326b4625066919444d6ce66480e33725be18748b9c2586bf8d7672b5eff3e");

    private ExternalWeights() {}

    static Path graph(Path weights) {
        String name = weights.getFileName().toString();
        String expected = EXPECTED.get(name);
        if (expected == null) return weights;
        Path graph = weights.resolveSibling(name + ".weights-v1.onnx");
        try {
            if (Files.isRegularFile(graph, LinkOption.NOFOLLOW_LINKS) && Files.size(graph) <= LIMIT
                    && expected.equals(digest(Files.readAllBytes(graph)))) return graph;
            byte[] data;
            try (RandomAccessFile file = new RandomAccessFile(weights.toFile(), "r")) {
                data = rewrite(file, file.length(), 7, name);
            }
            if (!expected.equals(digest(data))) throw new IOException("Unexpected derived graph");
            Path scratch = Files.createTempFile(weights.getParent(), "td-graph-", ".part");
            try {
                Files.write(scratch, data);
                Files.move(scratch, graph, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return graph;
            } finally {
                Files.deleteIfExists(scratch);
            }
        } catch (IOException e) {
            LOG.warn("Cannot create graph index for {}. Loading the verified original: {}", name, e.getMessage());
            return weights;
        }
    }

    private static String digest(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static byte[] rewrite(RandomAccessFile file, long end, int target, String name) throws IOException {
        var out = new ByteArrayOutputStream();
        while (file.getFilePointer() < end) {
            long start = file.getFilePointer();
            int key = readInt(file);
            int field = key >>> 3;
            int width = switch (key & 7) {
                case 0 -> { readInt(file); yield 0; }
                case 1 -> 8;
                case 2 -> readInt(file);
                case 5 -> 4;
                default -> throw new IOException("Unexpected ONNX wire type");
            };
            long position = file.getFilePointer();
            long next = position + width;
            if (width < 0 || next > end || out.size() > LIMIT) throw new IOException("Invalid ONNX bounds");
            if (field == target && (key & 7) == 2 && target != 9) {
                bytes(out, field, rewrite(file, next, target == 7 ? 5 : 9, name));
            } else if (target == 9 && field == 9 && (key & 7) == 2 && width >= 16384) {
                metadata(out, "location", name);
                metadata(out, "offset", Long.toString(position));
                metadata(out, "length", Integer.toString(width));
                writeInt(out, 14 << 3);
                writeInt(out, 1); // TensorProto.DataLocation.EXTERNAL
                file.seek(next);
            } else {
                if (next - start > LIMIT - out.size()) throw new IOException("Unexpected large ONNX field");
                byte[] original = new byte[(int) (next - start)];
                file.seek(start);
                file.readFully(original);
                out.writeBytes(original);
            }
        }
        return out.toByteArray();
    }

    private static void metadata(ByteArrayOutputStream out, String key, String value) {
        var entry = new ByteArrayOutputStream();
        bytes(entry, 1, key.getBytes(StandardCharsets.US_ASCII));
        bytes(entry, 2, value.getBytes(StandardCharsets.US_ASCII));
        bytes(out, 13, entry.toByteArray());
    }

    private static void bytes(ByteArrayOutputStream out, int field, byte[] value) {
        writeInt(out, (field << 3) | 2);
        writeInt(out, value.length);
        out.writeBytes(value);
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        while (value >= 128) {
            out.write((value & 127) | 128);
            value >>>= 7;
        }
        out.write(value);
    }

    private static int readInt(RandomAccessFile file) throws IOException {
        int value = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int b = file.readUnsignedByte();
            if (shift == 28 && b > 7) throw new IOException("Oversized protobuf value");
            value |= (b & 127) << shift;
            if ((b & 128) == 0) return value;
        }
        throw new IOException("Unterminated protobuf value");
    }
}
