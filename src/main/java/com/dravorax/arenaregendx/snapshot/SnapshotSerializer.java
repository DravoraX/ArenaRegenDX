/*
 * ArenaRegenDX - Premium Arena Regeneration Plugin
 * Copyright (C) 2024 DravoraX
 */

package com.dravorax.arenaregendx.snapshot;

import org.jetbrains.annotations.NotNull;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Binary (de)serialiser for {@link Snapshot}.
 *
 * <h2>On-disk format (versions 1 and 2)</h2>
 * <pre>
 *   Header (28 bytes):
 *     magic       : 4 bytes  "SARP"
 *     version     : 1 byte   = 1 or 2
 *     flags       : 1 byte   bit0: compressed
 *     compression : 1 byte   0=none, 1=gzip, 2=zlib
 *     reserved    : 1 byte   = 0
 *     createdAt   : 8 bytes  epoch millis
 *
 *   Dimensions (12 bytes):
 *     sizeX, sizeY, sizeZ : 3 × int32
 *
 *   Compressed payload (the rest):
 *     uniqueBlockDataCount : varint
 *     for each unique:
 *       stringLen : varint
 *       string    : UTF-8 bytes
 *
 *     blockRunCount : varint         (RLE-encoded block array)
 *     for each run:
 *       dataId  : varint
 *       runLen  : varint
 *
 *     tileEntityCount : varint
 *     for each:
 *       flatIndex : varint
 *       payloadLen: varint
 *       payload   : bytes
 *
 *     entityCount : varint
 *     for each:
 *       typeLen   : varint
 *       type      : UTF-8
 *       x,y,z     : 3 × double
 *       yaw,pitch : 2 × float
 *       payloadLen: varint
 *       payload   : bytes
 * </pre>
 *
 * <p>All multi-byte integers are big-endian. Varints use the standard LEB128
 * encoding (same scheme as Protocol Buffer varints, for compact storage of small
 * values while still supporting {@code int32} range).</p>
 *
 * <p>Block runs use RLE because most arenas are dominated by long runs of air,
 * stone, dirt, etc. — RLE typically reduces a 1M-block arena to a few thousand
 * runs, which then GZIP/ZLIB-compress to a few hundred KB.</p>
 *
 * @author DravoraX
 * @since 1.0.0
 */
public final class SnapshotSerializer {

    /** Magic bytes ("ARDX"). */
    public static final int MAGIC = 0x41524458; // 'A','R','D','X'
    /** Legacy SwordArenaRegen+ magic, still accepted on read. */
    public static final int LEGACY_MAGIC = 0x53415250; // 'S','A','R','P'

    /** Current format version. Bump on incompatible changes. */
    public static final int VERSION = 2;
    private static final int LEGACY_VERSION = 1;

    /** Flag bit: payload is compressed. */
    public static final int FLAG_COMPRESSED = 0x01;

    public static final int COMPRESSION_NONE = 0;
    public static final int COMPRESSION_GZIP = 1;
    public static final int COMPRESSION_ZLIB = 2;

    static final int MAX_BLOCKS = 100_000_000;
    private static final int MAX_RECORDS = 1_000_000;
    private static final int MAX_STRING_BYTES = 16_384;
    private static final int MAX_PAYLOAD_BYTES = 16 * 1024 * 1024;
    private static final int MAX_AUXILIARY_BYTES = 256 * 1024 * 1024;

    private SnapshotSerializer() {
        // static utility
    }

    // -----------------------------------------------------------------------
    // Serialization
    // -----------------------------------------------------------------------

    /**
     * Serialize a snapshot to a byte array with the given compression.
     *
     * @param snapshot       the snapshot.
     * @param compression    one of {@link #COMPRESSION_NONE}, {@link #COMPRESSION_GZIP}, {@link #COMPRESSION_ZLIB}.
     * @param compressionLevel Deflater level (0-9, or -1 for default). Ignored for NONE.
     * @return the bytes.
     * @throws IOException if serialization fails.
     */
    public static byte @NotNull [] serialize(@NotNull final Snapshot snapshot,
                                             final int compression,
                                             final int compressionLevel) throws IOException {
        validateCompression(compression == COMPRESSION_NONE ? 0 : FLAG_COMPRESSED, compression);
        final ByteArrayOutputStream byteOut = new ByteArrayOutputStream(8192);
        // Write header directly (uncompressed).
        final DataOutputStream header = new DataOutputStream(byteOut);
        header.writeInt(MAGIC);
        header.writeByte(snapshot.origin() == null ? LEGACY_VERSION : VERSION);
        header.writeByte(compression == COMPRESSION_NONE ? 0 : FLAG_COMPRESSED);
        header.writeByte(compression);
        header.writeByte(0); // reserved
        header.writeLong(snapshot.createdAt());
        header.writeInt(snapshot.sizeX());
        header.writeInt(snapshot.sizeY());
        header.writeInt(snapshot.sizeZ());
        header.flush();

        // Body: write to a compressed stream wrapping the same byteOut.
        final java.io.OutputStream body;
        final Deflater deflater;
        if (compression == COMPRESSION_GZIP) {
            final GZIPOutputStream gz = new GZIPOutputStream(byteOut);
            body = gz;
            deflater = null;
        } else if (compression == COMPRESSION_ZLIB) {
            deflater = new Deflater(compressionLevel < 0 ? Deflater.DEFAULT_COMPRESSION : compressionLevel);
            body = new DeflaterOutputStream(byteOut, deflater, 8192);
        } else {
            deflater = null;
            body = byteOut;
        }
        try (final DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(body, 32768))) {
            writeBody(out, snapshot);
        } finally {
            if (deflater != null) deflater.end();
        }
        return byteOut.toByteArray();
    }

    private static void writeBody(@NotNull final DataOutputStream out,
                                  @NotNull final Snapshot s) throws IOException {
        final Snapshot.Origin origin = s.origin();
        if (origin != null) {
            out.writeLong(origin.worldId().getMostSignificantBits());
            out.writeLong(origin.worldId().getLeastSignificantBits());
            out.writeInt(origin.x());
            out.writeInt(origin.y());
            out.writeInt(origin.z());
        }
        // 1. Unique block data strings.
        final String[] uniq = s.uniqueBlockData();
        writeVarInt(out, uniq.length);
        for (final String str : uniq) {
            final byte[] bytes = str.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            writeVarInt(out, bytes.length);
            out.write(bytes);
        }

        // 2. RLE-encoded block array.
        final int[] ids = s.blockDataIds();
        final int n = ids.length;
        int i = 0;
        // First pass to count runs (so we can prefix the count). Could write runs
        // directly without count and use a sentinel; counting is simpler & cheap.
        int runCount = 0;
        while (i < n) {
            final int cur = ids[i];
            int len = 1;
            while (i + len < n && ids[i + len] == cur && len < 0x3FFFFFFF) {
                len++;
            }
            runCount++;
            i += len;
        }
        writeVarInt(out, runCount);
        i = 0;
        while (i < n) {
            final int cur = ids[i];
            int len = 1;
            while (i + len < n && ids[i + len] == cur && len < 0x3FFFFFFF) {
                len++;
            }
            writeVarInt(out, cur);
            writeVarInt(out, len);
            i += len;
        }

        // 3. Tile entities.
        final Map<Integer, byte[]> tiles = s.tileEntities();
        writeVarInt(out, tiles.size());
        for (final var e : tiles.entrySet()) {
            writeVarInt(out, e.getKey());
            final byte[] v = e.getValue();
            writeVarInt(out, v.length);
            out.write(v);
        }

        // 4. Entities.
        final Snapshot.EntityPayload[] entities = s.entities();
        writeVarInt(out, entities.length);
        for (final Snapshot.EntityPayload ent : entities) {
            final byte[] tb = ent.type().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            writeVarInt(out, tb.length);
            out.write(tb);
            out.writeDouble(ent.x());
            out.writeDouble(ent.y());
            out.writeDouble(ent.z());
            out.writeFloat(ent.yaw());
            out.writeFloat(ent.pitch());
            writeVarInt(out, ent.payload().length);
            out.write(ent.payload());
        }
    }

    // -----------------------------------------------------------------------
    // Deserialization
    // -----------------------------------------------------------------------

    /**
     * Deserialize a snapshot from bytes (must match the format written by {@link #serialize}).
     *
     * @param bytes the bytes.
     * @return the snapshot.
     * @throws IOException if the format is invalid.
     */
    public static @NotNull Snapshot deserialize(final byte @NotNull [] bytes) throws IOException {
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        final int magic = in.readInt();
        if (magic != MAGIC && magic != LEGACY_MAGIC) {
            throw new IOException("Invalid snapshot file: bad magic 0x" + Integer.toHexString(magic));
        }
        final int version = in.readUnsignedByte();
        if (version != VERSION && version != LEGACY_VERSION) {
            throw new IOException("Unsupported snapshot version: " + version);
        }
        final int flags = in.readUnsignedByte();
        final int compression = in.readUnsignedByte();
        validateCompression(flags, compression);
        //noinspection ResultOfMethodCallIgnored
        in.readUnsignedByte(); // reserved
        final long createdAt = in.readLong();
        final int sizeX = in.readInt();
        final int sizeY = in.readInt();
        final int sizeZ = in.readInt();

        // Wrap the remaining stream with the appropriate decompression.
        final java.io.InputStream body;
        final Inflater inflater;
        if ((flags & FLAG_COMPRESSED) == 0) {
            inflater = null;
            body = in;
        } else if (compression == COMPRESSION_GZIP) {
            inflater = null;
            body = new GZIPInputStream(in);
        } else if (compression == COMPRESSION_ZLIB) {
            inflater = new Inflater();
            body = new InflaterInputStream(in, inflater, 8192);
        } else {
            throw new IOException("Unknown compression type: " + compression);
        }
        try (final DataInputStream bodyIn = new DataInputStream(new java.io.BufferedInputStream(body, 32768))) {
            final Snapshot.Origin origin = version == VERSION
                    ? new Snapshot.Origin(new java.util.UUID(bodyIn.readLong(), bodyIn.readLong()),
                            bodyIn.readInt(), bodyIn.readInt(), bodyIn.readInt()) : null;
            final Snapshot snapshot = readBody(bodyIn, sizeX, sizeY, sizeZ, createdAt, origin);
            // A read past the last record validates the GZIP/ZLIB trailer.
            if (bodyIn.read() != -1) {
                throw new IOException("Unexpected data after snapshot body");
            }
            return snapshot;
        } finally {
            if (inflater != null) {
                inflater.end();
            }
        }
    }

    private static @NotNull Snapshot readBody(@NotNull final DataInputStream in,
                                              final int sizeX, final int sizeY, final int sizeZ,
                                              final long createdAt, final Snapshot.Origin origin) throws IOException {
        // 1. Unique block data strings.
        final int totalBlocks = checkedBlockCount(sizeX, sizeY, sizeZ);
        if (totalBlocks > Runtime.getRuntime().maxMemory() / 24) {
            throw new IOException("Snapshot exceeds the block capacity of this server heap");
        }
        final int uniqCount = readBounded(in, 1, Math.min(totalBlocks, MAX_RECORDS), "palette size");
        final PayloadBudget byteBudget = new PayloadBudget();
        final String[] uniq = new String[uniqCount];
        for (int i = 0; i < uniqCount; i++) {
            final byte[] b = byteBudget.read(in, MAX_STRING_BYTES);
            uniq[i] = new String(b, java.nio.charset.StandardCharsets.UTF_8);
        }

        // 2. RLE-decoded block array.
        final int[] ids = new int[totalBlocks];
        final int runCount = readBounded(in, 1, totalBlocks, "run count");
        int pos = 0;
        for (int r = 0; r < runCount; r++) {
            final int dataId = readBounded(in, 0, uniqCount - 1, "palette index");
            final int len = readBounded(in, 1, totalBlocks - pos, "run length");
            // Fill the run.
            java.util.Arrays.fill(ids, pos, pos + len, dataId);
            pos += len;
        }
        if (pos != totalBlocks) {
            throw new IOException("Block run length mismatch: expected " + totalBlocks + ", got " + pos);
        }

        // 3. Tile entities.
        final int tileCount = readBounded(in, 0, Math.min(totalBlocks, MAX_RECORDS), "tile count");
        final Map<Integer, byte[]> tiles = new HashMap<>();
        for (int i = 0; i < tileCount; i++) {
            final int flatIndex = readBounded(in, 0, totalBlocks - 1, "tile position");
            final byte[] payload = byteBudget.read(in, MAX_PAYLOAD_BYTES);
            if (tiles.putIfAbsent(flatIndex, payload) != null) {
                throw new IOException("Repeated tile position " + flatIndex);
            }
        }

        // 4. Entities.
        final int entityCount = readBounded(in, 0, MAX_RECORDS, "entity count");
        final Snapshot.EntityPayload[] entities = new Snapshot.EntityPayload[entityCount];
        for (int i = 0; i < entityCount; i++) {
            final byte[] tb = byteBudget.read(in, MAX_STRING_BYTES);
            final String type = new String(tb, java.nio.charset.StandardCharsets.UTF_8);
            final double x = in.readDouble();
            final double y = in.readDouble();
            final double z = in.readDouble();
            final float yaw = in.readFloat();
            final float pitch = in.readFloat();
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
                throw new IOException("Invalid decorative entity location");
            }
            final byte[] payload = byteBudget.read(in, MAX_PAYLOAD_BYTES);
            entities[i] = new Snapshot.EntityPayload(type, x, y, z, yaw, pitch, payload);
        }

        return new Snapshot(sizeX, sizeY, sizeZ, createdAt, uniq, ids, tiles, entities, origin);
    }

    private static void validateCompression(final int flags, final int compression) throws IOException {
        if (compression < COMPRESSION_NONE || compression > COMPRESSION_ZLIB
                || flags != (compression == COMPRESSION_NONE ? 0 : FLAG_COMPRESSED)) {
            throw new IOException("Invalid snapshot compression flags");
        }
    }

    static int checkedBlockCount(final int x, final int y, final int z) throws IOException {
        if (x <= 0 || y <= 0 || z <= 0 || (long) x * y > MAX_BLOCKS / z) {
            throw new IOException("Invalid snapshot dimensions " + x + "×" + y + "×" + z);
        }
        return x * y * z;
    }

    private static int readBounded(final DataInputStream in, final int min, final int max, final String name)
            throws IOException {
        final int value = readVarInt(in);
        if (value < min || value > max) {
            throw new IOException("Invalid snapshot " + name + ": " + value);
        }
        return value;
    }

    private static final class PayloadBudget {
        private int remaining = MAX_AUXILIARY_BYTES;

        byte[] read(final DataInputStream in, final int limit) throws IOException {
            final int length = readBounded(in, 1, Math.min(limit, remaining), "record length");
            remaining -= length;
            final byte[] data = new byte[length];
            in.readFully(data);
            return data;
        }
    }

    // -----------------------------------------------------------------------
    // Varint helpers (LEB128, same as Protocol Buffers).
    // -----------------------------------------------------------------------

    public static void writeVarInt(@NotNull final DataOutputStream out, int v) throws IOException {
        // Note: this is the zig-zag-agnostic LEB128 for unsigned int32. Negative
        // values are encoded as 5 bytes (we never store negatives).
        while (true) {
            if ((v & ~0x7F) == 0) {
                out.writeByte(v);
                return;
            }
            out.writeByte((v & 0x7F) | 0x80);
            v >>>= 7;
        }
    }

    public static int readVarInt(@NotNull final DataInputStream in) throws IOException {
        int result = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            final int b = in.readUnsignedByte();
            if (shift == 28 && (b & 0xf8) != 0) {
                break;
            }
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
        }
        throw new IOException("Invalid snapshot variable-length integer");
    }

    /** Read only the header from a byte array (without decompressing the body). */
    public static @NotNull HeaderInfo readHeader(final byte @NotNull [] bytes) throws IOException {
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        final int magic = in.readInt();
        if (magic != MAGIC && magic != LEGACY_MAGIC) {
            throw new IOException("Invalid snapshot file: bad magic");
        }
        final int version = in.readUnsignedByte();
        final int flags = in.readUnsignedByte();
        final int compression = in.readUnsignedByte();
        validateCompression(flags, compression);
        in.readUnsignedByte(); // reserved
        final long createdAt = in.readLong();
        final int sizeX = in.readInt();
        final int sizeY = in.readInt();
        final int sizeZ = in.readInt();
        if (version != VERSION && version != LEGACY_VERSION) {
            throw new IOException("Unsupported snapshot version: " + version);
        }
        checkedBlockCount(sizeX, sizeY, sizeZ);
        return new HeaderInfo(version, flags, compression, createdAt, sizeX, sizeY, sizeZ);
    }

    /** Parsed header fields. */
    public record HeaderInfo(int version, int flags, int compression, long createdAt,
                             int sizeX, int sizeY, int sizeZ) {
        public boolean compressed() {
            return (flags & FLAG_COMPRESSED) != 0;
        }
    }
}
