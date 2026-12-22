/*
 * Copyright 2015 - 2026 Anton Tananaev (anton@traccar.org)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.traccar.offlinemap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Read-only reader for the PMTiles v3 archive format.
 *
 * <p>The format is documented at https://protomaps.github.io/PMTiles/spec/v3.
 * This implementation only needs the subset required to serve single vector
 * tiles from an existing archive: the 127-byte header, the serialized
 * directory pages (root and leaf, gzip or uncompressed) and the tile data
 * section. Directory pages are decompressed once and kept in a small
 * byte-budgeted LRU cache because the same pages are hit for every tile in
 * the same area, which makes tile lookups effectively a single positional
 * read on the archive file.</p>
 */
public final class PMTilesArchive {

    private static final int HEADER_SIZE = 127;
    private static final short MAGIC = 0x4D50; // "PM" little endian

    private static final int COMPRESSION_UNKNOWN = 0;
    private static final int COMPRESSION_NONE = 1;
    private static final int COMPRESSION_GZIP = 2;

    private static final int MAX_DIRECTORY_DEPTH = 4;
    private static final long DIRECTORY_CACHE_BYTES = 16 * 1024 * 1024;
    private static final long MAX_TILE_CHUNK_BYTES = 64 * 1024 * 1024;

    public record Header(
            long rootDirectoryOffset, long rootDirectoryLength,
            long leafDirectoryOffset,
            long tileDataOffset,
            byte internalCompression, byte tileCompression, byte tileType,
            byte minZoom, byte maxZoom,
            double minLon, double minLat, double maxLon, double maxLat) {
    }

    private static final class Entry {
        long tileId;
        long runLength;
        long length;
        long offset;
    }

    /*
     * کش اشتراکی نمونه‌های آرشیو بر اساس مسیر فایل. اگر فایل جایگزین شود
     * (اندازه یا زمان تغییر کند) نمونهٔ جدید ساخته می‌شود تا هدر و کش
     * پوشه‌ها با محتوای جدید هماهنگ بماند.
     */
    private static final Map<Path, PMTilesArchive> INSTANCES = Collections.synchronizedMap(new LinkedHashMap<>());

    private final Path file;
    private final Header header;
    private final String fingerprint;

    private final Map<Long, List<Entry>> directoryCache = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                private long bytes;

                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, List<Entry>> eldest) {
                    if (bytes > DIRECTORY_CACHE_BYTES) {
                        bytes -= eldest.getValue().size() * 48L;
                        return true;
                    }
                    return false;
                }

                @Override
                public List<Entry> put(Long key, List<Entry> value) {
                    bytes += value.size() * 48L;
                    return super.put(key, value);
                }
            });

    private PMTilesArchive(Path file, Header header, String fingerprint) {
        this.file = file;
        this.header = header;
        this.fingerprint = fingerprint;
    }

    public static PMTilesArchive getInstance(Path archive) throws IOException {
        Path file = archive.toAbsolutePath().normalize();
        long size = Files.size(file);
        long modified = Files.getLastModifiedTime(file).toMillis();
        String fingerprint = size + "-" + modified;
        synchronized (INSTANCES) {
            PMTilesArchive instance = INSTANCES.get(file);
            if (instance == null || !instance.fingerprint.equals(fingerprint)) {
                instance = new PMTilesArchive(file, readHeader(file), fingerprint);
                INSTANCES.put(file, instance);
            }
            return instance;
        }
    }

    public Header getHeader() {
        return header;
    }

    public String getFingerprint() {
        return fingerprint;
    }

    /*
     * برگرداندن بایت‌های خام کاشی به همان شکلی که در آرشیو ذخیره شده است؛
     * اگر فشرده‌سازی کاشی gzip باشد خروجی همان بایت‌های فشرده است تا پاسخ
     * HTTP بتواند آن را مستقیم با Content-Encoding تحویل دهد.
     */
    public byte[] getTile(int z, long x, long y) throws IOException {
        if (z < 0 || z > 26 || x < 0 || y < 0 || x >= 1L << z || y >= 1L << z) {
            return null;
        }
        if (z < header.minZoom() || z > header.maxZoom()) {
            return null;
        }
        long tileId = zxyToTileId(z, x, y);
        List<Entry> directory = getDirectory(header.rootDirectoryOffset(), header.rootDirectoryLength());
        for (int depth = 0; depth < MAX_DIRECTORY_DEPTH; depth++) {
            Entry entry = findEntry(directory, tileId);
            if (entry == null) {
                return null;
            }
            if (entry.runLength > 0) {
                if (entry.length == 0) {
                    return new byte[0];
                }
                return read(header.tileDataOffset() + entry.offset, entry.length);
            }
            directory = getDirectory(header.leafDirectoryOffset() + entry.offset, entry.length);
        }
        return null;
    }

    private List<Entry> getDirectory(long offset, long length) throws IOException {
        List<Entry> cached = directoryCache.get(offset);
        if (cached != null) {
            return cached;
        }
        byte[] raw = read(offset, length);
        if (header.internalCompression() == COMPRESSION_GZIP) {
            raw = gunzip(raw);
        } else if (header.internalCompression() != COMPRESSION_NONE
                && header.internalCompression() != COMPRESSION_UNKNOWN) {
            throw new IOException("Unsupported directory compression: " + header.internalCompression());
        }
        List<Entry> directory = deserializeDirectory(ByteBuffer.wrap(raw));
        directoryCache.put(offset, directory);
        return directory;
    }

    private static Entry findEntry(List<Entry> directory, long tileId) {
        int low = 0;
        int high = directory.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            Entry entry = directory.get(mid);
            if (entry.tileId > tileId) {
                high = mid - 1;
            } else if (entry.tileId < tileId) {
                low = mid + 1;
            } else {
                return entry;
            }
        }
        if (high >= 0) {
            Entry entry = directory.get(high);
            if (entry.runLength == 0 || tileId - entry.tileId < entry.runLength) {
                return entry;
            }
        }
        return null;
    }

    private static List<Entry> deserializeDirectory(ByteBuffer buffer) throws IOException {
        try {
            long count = readVarint(buffer);
            if (count < 0 || count > 10_000_000) {
                throw new IOException("Invalid directory entry count: " + count);
            }
            List<Entry> entries = new ArrayList<>((int) count);
            long tileId = 0;
            for (int i = 0; i < count; i++) {
                tileId += readVarint(buffer);
                Entry entry = new Entry();
                entry.tileId = tileId;
                entries.add(entry);
            }
            for (Entry entry : entries) {
                entry.runLength = readVarint(buffer);
            }
            for (Entry entry : entries) {
                entry.length = readVarint(buffer);
            }
            for (int i = 0; i < entries.size(); i++) {
                long value = readVarint(buffer);
                if (value == 0 && i > 0) {
                    Entry previous = entries.get(i - 1);
                    entries.get(i).offset = previous.offset + previous.length;
                } else {
                    entries.get(i).offset = value - 1;
                }
            }
            return entries;
        } catch (RuntimeException | IOException e) {
            throw new IOException("Malformed PMTiles directory", e);
        }
    }

    private static long readVarint(ByteBuffer buffer) {
        long result = 0;
        int shift = 0;
        while (true) {
            if (!buffer.hasRemaining()) {
                throw new IllegalStateException("Truncated varint");
            }
            byte b = buffer.get();
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
            shift += 7;
            if (shift > 63) {
                throw new IllegalStateException("Varint too long");
            }
        }
    }

    /*
     * شناسهٔ کاشی روی منحنی هیلبرت، منطبق با پیاده‌سازی رسمی pmtiles
     * (c و d مقادیر ماسک‌شده‌اند، نه صفر و یک؛ این جزئیات با خروجی
     * مرجع بستهٔ npm تطبیق داده شده است).
     */
    private static long zxyToTileId(int z, long x, long y) {
        long id = (((1L << (2 * z)) - 1) / 3);
        int n = z - 1;
        long i = x;
        long j = y;
        while (n >= 0) {
            long bit = 1L << n;
            long c = i & bit;
            long d = j & bit;
            id += ((3 * c) ^ d) * bit;
            if (d == 0) {
                if (c != 0) {
                    i = bit - 1 - i;
                    j = bit - 1 - j;
                }
                long tmp = i;
                i = j;
                j = tmp;
            }
            n--;
        }
        return id;
    }

    private byte[] read(long position, long length) throws IOException {
        if (length < 0 || length > MAX_TILE_CHUNK_BYTES) {
            throw new IOException("Invalid chunk length: " + length);
        }
        try (FileChannel channel = (FileChannel) Files.newByteChannel(file, StandardOpenOption.READ)) {
            ByteBuffer buffer = ByteBuffer.allocate((int) length);
            channel.read(buffer, position);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    throw new IOException("Unexpected end of archive");
                }
            }
            return buffer.array();
        }
    }

    private static Header readHeader(Path file) throws IOException {
        ByteBuffer buffer;
        try (FileChannel channel = (FileChannel) Files.newByteChannel(file, StandardOpenOption.READ)) {
            buffer = ByteBuffer.allocate(HEADER_SIZE);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    throw new IOException("Archive is too small to contain a PMTiles header");
                }
            }
        }
        buffer.order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (buffer.getShort(0) != MAGIC) {
            throw new IOException("Not a PMTiles archive: wrong magic number");
        }
        int specVersion = buffer.get(7);
        if (specVersion > 3) {
            throw new IOException("Unsupported PMTiles spec version: " + specVersion);
        }
        return new Header(
                buffer.getLong(8),
                buffer.getLong(16),
                buffer.getLong(40),
                buffer.getLong(56),
                buffer.get(97),
                buffer.get(98),
                buffer.get(99),
                buffer.get(100),
                buffer.get(101),
                buffer.getInt(102) / 1e7,
                buffer.getInt(106) / 1e7,
                buffer.getInt(110) / 1e7,
                buffer.getInt(114) / 1e7);
    }

    private static byte[] gunzip(byte[] compressed) throws IOException {
        try (GZIPInputStream input = new GZIPInputStream(new java.io.ByteArrayInputStream(compressed))) {
            ByteArrayOutputStream output = new ByteArrayOutputStream(compressed.length);
            input.transferTo(output);
            return output.toByteArray();
        }
    }

    public static void close(Path archive) {
        INSTANCES.remove(archive.toAbsolutePath().normalize());
    }

    /*
     * ابزار کمکی برای تشخیص قابلیت ارائهٔ کاشی‌ها؛ آرشیوهایی با فشرده‌سازی
     * کاشیِ پشتیبانی‌نشده (brotli/zstd) باید از مسیر کاشی‌جدا ارائه نشوند.
     */
    public boolean isTileServingSupported() {
        return header.tileCompression() == COMPRESSION_GZIP
                || header.tileCompression() == COMPRESSION_NONE
                || header.tileCompression() == COMPRESSION_UNKNOWN;
    }

    public String getTileContentType() {
        return switch (header.tileType()) {
            case 1 -> "application/vnd.mapbox-vector-tile";
            case 2 -> "image/png";
            case 3 -> "image/jpeg";
            default -> "application/octet-stream";
        };
    }

    /*
     * کاشیهای gzip میتوانند بدون بازکردن فشردهسازی سمت سرور، با هدر
     * Content-Encoding: gzip به مرورگر سپرده شوند.
     */
    public boolean isTileCompressionGzip() {
        return header.tileCompression() == COMPRESSION_GZIP;
    }
}
