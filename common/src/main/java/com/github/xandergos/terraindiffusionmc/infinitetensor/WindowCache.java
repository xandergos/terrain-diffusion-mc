package com.github.xandergos.terraindiffusionmc.infinitetensor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.LinkedHashMap;
import java.util.zip.CRC32C;
import static java.nio.file.StandardOpenOption.*;

/**
 * Second level cache for overlapping inference windows. One writer, on the
 * inference thread. No decoded Minecraft blocks or preview seeds live here.
 * Shapes come from the pipeline, never from untrusted sizes on disk.
 */
public final class WindowCache {
    private static final int MAGIC = 0x54445701;
    private static final int HEADER = 36;
    private final Path folder;
    private final long seed, limit;
    private final int revision;
    private final LinkedHashMap<String,Long> sizes = new LinkedHashMap<>(128,0.75f,true);
    private final ByteBuffer buffer = ByteBuffer.allocate(HEADER + 2*256*256*4);
    private final CRC32C crc = new CRC32C();
    private long used;
    private boolean disabled;

    public WindowCache(Path world, long seed, String revision, int limitMiB) {
        this.seed=seed;
        this.limit=limitMiB*1024L*1024L;
        this.revision=revision.hashCode();
        folder=world.resolve("terrain-diffusion-cache").resolve("windows");
        disabled=limit<=0 || !safeDirectory();
        if (disabled) return;
        try {
            Files.createDirectories(folder);
            try (var entries=Files.newDirectoryStream(folder,"*.tdw")) {
                for (Path path:entries) {
                    if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) continue;
                    String name=path.getFileName().toString();
                    if (!name.matches("w-?[0-9]+_-?[0-9]+_-?[0-9]+[.]tdw")) continue;
                    long size=Files.size(path);
                    sizes.put(name,size);
                    used+=size;
                    if (sizes.size()>8192 || used>limit) trim();
                }
            }
        } catch (IOException e) { disabled=true; }
    }

    private boolean safeDirectory() {
        return !Files.isSymbolicLink(folder.getParent()) && !Files.isSymbolicLink(folder);
    }
    private void trim() throws IOException {
        while (!sizes.isEmpty() && (used>limit || sizes.size()>8192)) {
            var entry=sizes.pollFirstEntry();
            Files.deleteIfExists(folder.resolve(entry.getKey()));
            used-=entry.getValue();
        }
    }

    private static String key(String id,int[] wi) {
        return "w"+id.hashCode()+"_"+wi[1]+"_"+wi[2]+".tdw";
    }

    private int checksum(int length) {
        crc.reset();
        crc.update(buffer.array(),4,length-4);
        return (int)crc.getValue();
    }

    public FloatTensor read(String id,int[] wi,int[] shape) {
        if (disabled || wi.length!=3 || wi[0]!=0) return null;
        String name=key(id,wi);
        Long size=sizes.get(name);
        if (size==null || !safeDirectory()) return null;
        int length=HEADER+4*shape[0]*shape[1]*shape[2];
        if (length>buffer.capacity() || size!=length) return null;
        try (FileChannel in=FileChannel.open(folder.resolve(name),READ,LinkOption.NOFOLLOW_LINKS)) {
            buffer.clear().limit(length);
            while (buffer.hasRemaining()) if (in.read(buffer)<=0) return null;
            buffer.flip();
            if (buffer.getInt()!=checksum(length) || buffer.getInt()!=MAGIC ||
                    buffer.getLong()!=seed || buffer.getInt()!=revision ||
                    buffer.getInt()!=id.hashCode() || buffer.getInt()!=wi[1] ||
                    buffer.getInt()!=wi[2] || buffer.getInt()!=java.util.Arrays.hashCode(shape)) return null;
            var result=new FloatTensor(shape);
            buffer.asFloatBuffer().get(result.data);
            return result;
        } catch (IOException e) { return null; }
    }

    public void write(String id,int[] wi,FloatTensor output) {
        if (disabled || wi.length!=3 || wi[0]!=0 || !safeDirectory()) return;
        int length=HEADER+4*output.data.length;
        if (length>buffer.capacity() || length>limit) return;
        String name=key(id,wi);
        buffer.clear().limit(length);
        buffer.putInt(0).putInt(MAGIC).putLong(seed).putInt(revision).putInt(id.hashCode());
        buffer.putInt(wi[1]).putInt(wi[2]).putInt(java.util.Arrays.hashCode(output.shape));
        buffer.asFloatBuffer().put(output.data);
        buffer.putInt(0,checksum(length)).rewind();
        try {
            Path tmp=Files.createTempFile(folder,"window_",".part");
            try {
                try (var out=FileChannel.open(tmp,WRITE,LinkOption.NOFOLLOW_LINKS)) {
                    while (buffer.hasRemaining()) out.write(buffer);
                }
                Files.move(tmp,folder.resolve(name),StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(tmp); }
            Long old=sizes.put(name,(long)length);
            used+=length-(old==null?0:old);
            trim();
        } catch (IOException e) { disabled=true; }
    }
}
