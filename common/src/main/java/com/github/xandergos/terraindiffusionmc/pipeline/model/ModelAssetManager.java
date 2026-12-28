package com.github.xandergos.terraindiffusionmc.pipeline.model;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import java.nio.file.LinkOption;
import java.util.Set;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Type;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ensures model assets exist locally and match the expected SHA-256 hashes.
 *
 * One content-addressed cache per OS account. A completed file is validated
 * even if it came from an older game directory or a parallel JVM.
 */
public final class ModelAssetManager {
    private static final Logger LOG = LoggerFactory.getLogger(ModelAssetManager.class);
    private static final String MANIFEST_RESOURCE_PATH = "/model-assets-manifest.json";
    private static final long PROGRESS_LOG_THRESHOLD_BYTES = 100L * 1024L * 1024L;
    private static final Gson GSON = new Gson();
    private static final Type MANIFEST_TYPE = new TypeToken<ModelAssetManifest>() {}.getType();
    private static final ModelAssetManifest MANIFEST = loadManifest();
    private static final AtomicBoolean READY = new AtomicBoolean(false);
    private static final String OVERRIDE = System.getProperty("terrainDiffusion.modelDir",
            System.getenv().getOrDefault("TERRAIN_DIFFUSION_MODEL_DIR", ""));
    private static final Path HOME = Path.of(System.getProperty("user.home"));

    private ModelAssetManager() {}

    public static String revision() { return MANIFEST.revision; }

    static Path location(Path home, String override, String name, String hash) {
        if (!override.isBlank()) return Path.of(override).toAbsolutePath().normalize().resolve(name);
        return home.resolve(".terrain-diffusion/models/sha256").resolve(hash).resolve(name);
    }

    public static Path resolveAssetPath(String name) {
        ManifestAsset asset = MANIFEST.assets.get(name);
        if (asset == null) throw new IllegalArgumentException("Unlisted model file: " + name);
        return location(HOME, OVERRIDE, name, asset.sha256);
    }

    public static synchronized void ensureAssetsReady() {
        if (READY.get()) return;
        try {
            for (var entry : MANIFEST.assets.entrySet()) {
                ManifestAsset asset = entry.getValue();
                String file = entry.getKey();
                URI uri = URI.create(asset.url);
                if (!asset.url.equals("https://huggingface.co/" + MANIFEST.repositorySlug +
                        "/resolve/" + revision() + "/" + file + "?download=true")) {
                    throw new IOException("Unexpected model host or revision");
                }
                List<Path> existing = List.of(
                        TerrainDiffusionConfig.gameDirectory().resolve("terrain-diffusion-models").resolve(file),
                        HOME.resolve(".minecraft/terrain-diffusion-models").resolve(file));
                install(resolveAssetPath(file), asset.sizeBytes, asset.sha256, uri, existing,
                        Boolean.getBoolean("terrainDiffusion.offline"));
            }
            READY.set(true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Model installation interrupted", interrupted);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not verify terrain models. Offline files: "
                    + buildOfflineHelpUrl(MANIFEST), failure);
        }
    }

    private static boolean verified(Path file, long size, String hash) throws IOException {
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) == size
                && sha256Hex(file).equalsIgnoreCase(hash);
    }

    private static void commit(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static synchronized void install(Path target, long size, String hash, URI source, List<Path> legacy,
                                     boolean offline) throws IOException, InterruptedException {
        if (verified(target, size, hash)) return; // permits a read-only offline folder
        Files.createDirectories(target.getParent());
        Path partial = target.resolveSibling(target.getFileName() + ".part");
        Path lock = target.resolveSibling(target.getFileName() + ".lock");
        try (FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS); var held = channel.lock()) {
            if (verified(target, size, hash)) return;
            if (Files.isSymbolicLink(partial) || Files.isSymbolicLink(target)) {
                throw new IOException("Refusing symbolic links in model cache: " + target);
            }
            for (Path old : legacy) {
                if (old.toAbsolutePath().normalize().equals(target.toAbsolutePath().normalize())) continue;
                if (!verified(old, size, hash)) continue;
                Files.copy(old, partial, StandardCopyOption.REPLACE_EXISTING);
                if (!verified(partial, size, hash)) throw new IOException("Invalid local copy: " + old);
                commit(partial, target);
                LOG.info("Imported existing model {}", old);
                return;
            }
            if (offline) throw new IOException("Missing or invalid model in offline mode: " + target);
            IOException last = null;
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    download(source, partial, size, hash);
                    commit(partial, target);
                    LOG.info("Verified {}", target);
                    return;
                } catch (IOException failure) {
                    last = failure;
                    LOG.warn("Model {} (attempt {}/3): {}", target.getFileName(), attempt, failure.getMessage());
                    if (attempt < 3) Thread.sleep(1000L * attempt);
                }
            }
            throw new IOException("Could not install " + target, last);
        }
    }

    // The pinned SHA-256 is mandatory for every download, including resumed transfers.
    static void download(URI uri, Path partial, long size, String expectedHash) throws IOException {
        long offset = Files.isRegularFile(partial) ? Files.size(partial) : 0;
        if (offset > size) {
            Files.delete(partial);
            offset = 0;
        }
        if (offset < size) {
            HttpURLConnection connection = connection(uri, offset);
            try {
                int status = connection.getResponseCode();
                if (status == HttpURLConnection.HTTP_OK) {
                    offset = 0; // Some hosts ignore Range. Never append a full response.
                } else if (status == HttpURLConnection.HTTP_PARTIAL) {
                    String range = connection.getHeaderField("Content-Range");
                    if (range == null || !range.startsWith("bytes " + offset + "-") || !range.endsWith("/" + size))
                        throw new IOException("Invalid Content-Range: " + range);
                } else {
                    if (status == 416) Files.deleteIfExists(partial);
                    throw new IOException("HTTP " + status + " from " + uri.getHost());
                }
                LOG.info("Downloading {} from {} of {}", partial.getFileName(), humanReadableBytes(offset), humanReadableBytes(size));
                try (InputStream input = connection.getInputStream();
                     OutputStream output = Files.newOutputStream(partial, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS,
                             offset == 0 ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.APPEND)) {
                    copyWithProgress(input, output, partial.getFileName().toString(), size, offset);
                }
            } finally {
                connection.disconnect();
            }
        }
        if (Files.size(partial) != size) throw new IOException("Incomplete transfer, will resume");
        if (!sha256Hex(partial).equalsIgnoreCase(expectedHash)) {
            Files.deleteIfExists(partial);
            throw new IOException("SHA-256 mismatch for " + partial.getFileName());
        }
    }

    static boolean allowedRedirect(URI uri) {
        String host = uri.getHost();
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo() == null
                && (uri.getPort() == -1 || uri.getPort() == 443) && host != null
                && (host.equals("huggingface.co") || host.endsWith(".huggingface.co") || host.endsWith(".hf.co"));
    }

    private static HttpURLConnection connection(URI uri, long offset) throws IOException {
        for (int redirect = 0; redirect <= 5; redirect++) {
            var http = (HttpURLConnection) uri.toURL().openConnection();
            http.setInstanceFollowRedirects(false);
            http.setConnectTimeout(20_000);
            http.setReadTimeout(90_000);
            http.setRequestProperty("Accept-Encoding", "identity");
            if (offset > 0) http.setRequestProperty("Range", "bytes=" + offset + "-");
            try {
                int status = http.getResponseCode();
                if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) return http;
                String destination = http.getHeaderField("Location");
                if (destination == null) throw new IOException("Missing model redirect");
                uri = uri.resolve(destination);
                if (!allowedRedirect(uri)) throw new IOException("Untrusted model redirect");
            } catch (IOException | RuntimeException error) {
                http.disconnect();
                throw error;
            }
            http.disconnect();
        }
        throw new IOException("Too many model redirects");
    }

    private static ModelAssetManifest loadManifest() {
        try (InputStream manifestStream = ModelAssetManager.class.getResourceAsStream(MANIFEST_RESOURCE_PATH);
             InputStreamReader manifestReader = new InputStreamReader(Objects.requireNonNull(manifestStream), StandardCharsets.UTF_8)) {
            ModelAssetManifest modelAssetManifest = GSON.fromJson(manifestReader, MANIFEST_TYPE);
            if (modelAssetManifest == null || modelAssetManifest.assets == null || modelAssetManifest.assets.isEmpty()) {
                throw new IllegalStateException("Model asset manifest is empty: " + MANIFEST_RESOURCE_PATH);
            }
            if (!"xandergos/terrain-diffusion-30m-onnx".equals(modelAssetManifest.repositorySlug)
                    || !modelAssetManifest.revision.matches("[0-9a-f]{40}")
                    || !modelAssetManifest.assets.keySet().equals(Set.of("base_model.onnx", "decoder_model.onnx",
                            "coarse_model.onnx", "world_pipeline_config.json", "pipeline_data.json"))) {
                throw new IllegalStateException("Unexpected model manifest");
            }
            for (var model : modelAssetManifest.assets.values()) {
                if (!model.sha256.matches("[0-9a-f]{64}") || model.sizeBytes < 1 || model.sizeBytes > 2147483647L) {
                    throw new IllegalStateException("Invalid model metadata");
                }
            }
            return modelAssetManifest;
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to load model asset manifest from " + MANIFEST_RESOURCE_PATH, exception);
        }
    }

    private static String buildOfflineHelpUrl(ModelAssetManifest manifest) {
        return "https://huggingface.co/" + manifest.repositorySlug + "/tree/" + manifest.revision;
    }

    private static void copyWithProgress(
            InputStream responseStream,
            OutputStream fileOutputStream,
            String fileName,
            long expectedSizeBytes, long downloadedBytes
    ) throws IOException {
        boolean shouldLogProgress = expectedSizeBytes >= PROGRESS_LOG_THRESHOLD_BYTES;
        byte[] copyBuffer = new byte[256 * 1024];
        int nextProgressPercent = (int) (downloadedBytes * 10 / expectedSizeBytes + 1) * 10;
        int readCount;
        while ((readCount = responseStream.read(copyBuffer)) != -1) {
            if (readCount > expectedSizeBytes - downloadedBytes) throw new IOException("Response exceeds manifest size");
            fileOutputStream.write(copyBuffer, 0, readCount);
            downloadedBytes += readCount;
            if (shouldLogProgress && expectedSizeBytes > 0) {
                int completedPercent = (int) ((downloadedBytes * 100L) / expectedSizeBytes);
                while (completedPercent >= nextProgressPercent && nextProgressPercent <= 100) {
                    LOG.info("Downloading '{}'... {}% ({}/{})",
                            fileName,
                            nextProgressPercent,
                            humanReadableBytes(downloadedBytes),
                            humanReadableBytes(expectedSizeBytes));
                    nextProgressPercent += 10;
                }
            }
        }
        if (expectedSizeBytes <= 0 || !shouldLogProgress) {
            LOG.info("Downloading '{}'... {} downloaded",
                    fileName, humanReadableBytes(downloadedBytes));
        }
    }

    private static String sha256Hex(Path localFilePath) throws IOException {
        MessageDigest messageDigest = createSha256Digest();
        try (InputStream fileStream = Files.newInputStream(localFilePath);
             DigestInputStream digestInputStream = new DigestInputStream(fileStream, messageDigest)) {
            byte[] readBuffer = new byte[64 * 1024];
            while (digestInputStream.read(readBuffer) != -1) {
                // Streaming digest update happens inside DigestInputStream.
            }
        }
        return toHex(messageDigest.digest());
    }

    private static MessageDigest createSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException noSuchAlgorithmException) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", noSuchAlgorithmException);
        }
    }

    private static String toHex(byte[] digestBytes) {
        StringBuilder hexBuilder = new StringBuilder(digestBytes.length * 2);
        for (byte digestByte : digestBytes) {
            hexBuilder.append(String.format("%02x", digestByte));
        }
        return hexBuilder.toString();
    }

    private static String humanReadableBytes(long byteCount) {
        if (byteCount < 1024L) {
            return byteCount + " B";
        }
        double kibibytes = byteCount / 1024.0;
        if (kibibytes < 1024.0) {
            return String.format("%.1f KiB", kibibytes);
        }
        double mebibytes = kibibytes / 1024.0;
        if (mebibytes < 1024.0) {
            return String.format("%.1f MiB", mebibytes);
        }
        double gibibytes = mebibytes / 1024.0;
        return String.format("%.2f GiB", gibibytes);
    }

    private static final class ModelAssetManifest {
        String repositorySlug;
        String revision;
        Map<String, ManifestAsset> assets;
    }

    private static final class ManifestAsset {
        String sha256;
        long sizeBytes;
        String url;
    }
}
