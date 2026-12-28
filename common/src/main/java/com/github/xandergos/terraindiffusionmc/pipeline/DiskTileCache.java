package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.world.HeightConverter;
import it.unimi.dsi.fastutil.ints.Int2ShortMap.Entry;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class DiskTileCache {
    private static final Logger LOG = LoggerFactory.getLogger(DiskTileCache.class);
    private static final int MAGIC = 0x54444313;
    private final Path directory;
    private final long limit;
    private final long seed;
    private final int scale;
    private final String revision;
    private long used = -1L;
    private volatile boolean disabled;

    DiskTileCache(Path world, long seed, int scale, String revision, int limitMiB) {
        this.directory = world.resolve("terrain-diffusion-cache");
        this.limit = limitMiB * 1024L * 1024L;
        this.disabled = limitMiB <= 0;
        this.seed = seed;
        this.scale = scale;
        this.revision = revision;
    }

    private Path file(int z, int x, int size) {
        return this.directory.resolve("tile_" + z + "_" + x + "_" + size + ".tdz");
    }

    LocalTerrainProvider.HeightmapData read(int z, int x, int size) {
        if (!this.disabled && !Files.isSymbolicLink(this.directory)) {
            Path file = this.file(z, x, size);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            } else {
                try {
                    LocalTerrainProvider.HeightmapData var21;
                    try (DataInputStream in = new DataInputStream(
                            new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)))
                        )) {
                        if (in.readInt() != MAGIC
                            || in.readLong() != this.seed
                            || in.readInt() != this.scale
                            || in.readInt() != size
                            || in.readInt() != z
                            || in.readInt() != x
                            || !this.revision.equals(in.readUTF())) {
                            return null;
                        }

                        short[][] heights = new short[size][size];
                        short[][] biomes = new short[size][size];
                        LocalTerrainProvider.HeightmapData tile = new LocalTerrainProvider.HeightmapData(heights, biomes, size, size);

                        for (int i = 0; i < size; i++) {
                            for (int j = 0; j < size; j++) {
                                heights[i][j] = in.readShort();
                                biomes[i][j] = in.readShort();
                                tile.water[i][j] = in.readShort();
                                tile.temperature[i][j] = in.readShort();
                                int cut = in.readUnsignedByte();
                                if (cut>0) {
                                    int floor=HeightConverter.convertAtResolution(heights[i][j],30.0F/scale);
                                    int surface=tile.water[i][j];
                                    if (heights[i][j]<0) return null;
                                    if (cut==255) {
                                        if (surface!=floor) return null;
                                        tile.port(i,j);
                                    } else {
                                        int lip=floor-1-surface;
                                        if (cut>6 || lip<0 || lip>2 || cut<=lip) return null;
                                        tile.channel[i][j]=(byte)cut;
                                    }
                                }

                                if (tile.water[i][j] != 0 && (tile.water[i][j] < 62 || tile.water[i][j] > 63 + this.scale * 335)) {
                                    return null;
                                }
                            }
                        }

                        int count = in.readInt();
                        if (count < 0 || count > size * size) {
                            return null;
                        }

                        int i = 0;

                        while (i < count) {
                            int k = in.readInt();
                            short y = in.readShort();
                            if (k >= 0 && k < size * size && !tile.falls.containsKey(k)) {
                                int surface = heights[k / size][k % size] < 0 ? 62 : tile.water[k / size][k % size];
                                if (surface >= 62 && y > surface + 1 && y <= 63 + this.scale * 335) {
                                    tile.falls.put(k, y);
                                    i++;
                                    continue;
                                }

                                return null;
                            }

                            return null;
                        }

                        if (in.read() != -1) {
                            return null;
                        }

                        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
                        var21 = tile;
                    }

                    return var21;
                } catch (IOException var17) {
                    LOG.warn("Ignoring unreadable terrain tile {}: {}", file, var17.getMessage());
                    return null;
                }
            }
        } else {
            return null;
        }
    }

    void write(int z, int x, LocalTerrainProvider.HeightmapData data) {
        if (!this.disabled && !Files.isSymbolicLink(this.directory) && data.width == data.height) {
            Path file = this.file(z, x, data.width);

            try {
                Files.createDirectories(this.directory);
                if (this.used < 0L) {
                    this.trim();
                }

                long previous = Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? Files.size(file) : 0L;
                Path tmp = Files.createTempFile(this.directory, "tile_", ".part");

                try {
                    try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(tmp))))) {
                        out.writeInt(MAGIC);
                        out.writeLong(this.seed);
                        out.writeInt(this.scale);
                        out.writeInt(data.width);
                        out.writeInt(z);
                        out.writeInt(x);
                        out.writeUTF(this.revision);

                        for (int i = 0; i < data.height; i++) {
                            for (int j = 0; j < data.width; j++) {
                                out.writeShort(data.heightmap[i][j]);
                                out.writeShort(data.biomeIds[i][j]);
                                out.writeShort(data.water[i][j]);
                                out.writeShort(data.temperature[i][j]);
                                int depth=data.channel[i][j];
                                out.writeByte(data.isPort(i,j) ? 255 : depth);
                            }
                        }

                        out.writeInt(data.falls.size());
                        ObjectIterator var22 = data.falls.int2ShortEntrySet().iterator();

                        while (var22.hasNext()) {
                            Entry entry = (Entry)var22.next();
                            out.writeInt(entry.getIntKey());
                            out.writeShort(entry.getShortValue());
                        }
                    }

                    try {
                        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException var18) {
                        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(tmp);
                }

                this.used = this.used + (Files.size(file) - previous);
                if (this.used > this.limit) {
                    this.trim();
                }
            } catch (IOException var21) {
                this.disabled = true;
                LOG.warn("Disabling disk cache for this session: {}", var21.getMessage());
            }
        }
    }

    private void trim() throws IOException {
        record Tile(Path path, long size, FileTime time) {
        }

        ArrayList<Tile> entries = new ArrayList<>();
        this.used = 0L;

        try (DirectoryStream<Path> files = Files.newDirectoryStream(this.directory, "tile_*.tdz")) {
            for (Path file : files) {
                if (file.getFileName().toString().matches("tile_-?[0-9]+_-?[0-9]+_[0-9]+[.]tdz") && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    long bytes = Files.size(file);
                    this.used += bytes;
                    entries.add(new Tile(file, bytes, Files.getLastModifiedTime(file)));
                }
            }
        }

        if (this.used > this.limit) {
            entries.sort(Comparator.comparing(Tile::time));

            for (Tile old : entries) {
                Files.deleteIfExists(old.path);
                this.used = this.used - old.size;
                if (this.used <= this.limit * 9L / 10L) {
                    break;
                }
            }
        }
    }
}
