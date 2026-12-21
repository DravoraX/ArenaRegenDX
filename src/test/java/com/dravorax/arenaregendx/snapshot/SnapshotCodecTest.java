package com.dravorax.arenaregendx.snapshot;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

public final class SnapshotCodecTest {

    public static void main(final String[] args) throws IOException {
        final Snapshot.Origin origin = new Snapshot.Origin(UUID.fromString("500839c6-0968-42d0-b4cd-426c4ac30ddd"), -4, 80, 16);
        for (final int compression : new int[]{SnapshotSerializer.COMPRESSION_NONE,
                SnapshotSerializer.COMPRESSION_GZIP, SnapshotSerializer.COMPRESSION_ZLIB}) {
            verifyRoundTrip(compression, null);
            verifyRoundTrip(compression, origin);
        }
        verifySectionBoundaries();
        System.out.println("Snapshot codec checks passed for all storage modes and both snapshot versions.");
    }

    private static void verifySectionBoundaries() {
        final int width = 19, height = 20, depth = 3;
        final int[] blocks = new int[width * height * depth];
        blocks[17 + width * (2 + depth * 18)] = 1;
        final Snapshot fixture = new Snapshot(width, height, depth, 100,
                new String[]{"minecraft:air", "minecraft:stone"}, blocks,
                Map.of(0, new byte[]{1}), new Snapshot.EntityPayload[0]);
        fixture.prepareUniformSections(-4, -65, 15);
        final UniformSections sections = fixture.uniformSections(-4, -65, 15);
        require(sections != null, "Section layout was not prepared");
        require(sections.paletteId(-1, -65, 0) == -1, "A tile section was marked skippable");
        require(sections.paletteId(0, -47, 1) == -1, "A mixed section was marked skippable");
        require(sections.paletteId(-1, -64, 1) == 0, "Uniform section had the wrong palette ID");
        require(fixture.uniformSections(-3, -65, 15) == null, "An old section layout was reused at another offset");
    }

    private static void verifyRoundTrip(final int compression, final Snapshot.Origin origin) throws IOException {
        final Snapshot fixture = new Snapshot(4, 1, 1, 100, new String[]{"minecraft:air", "minecraft:stone"},
                new int[]{1, 1, 0, 1}, Map.of(1, new byte[]{1, 2}), new Snapshot.EntityPayload[0], origin);
        final byte[] stored = SnapshotSerializer.serialize(fixture, compression, 6);
        final Snapshot actual = SnapshotSerializer.deserialize(stored);
        require(Arrays.equals(fixture.blockDataIds(), actual.blockDataIds()), "Block runs did not round-trip");
        require(Arrays.equals(fixture.tileEntities().get(1), actual.tileEntities().get(1)), "Tile payload did not round-trip");
        require(java.util.Objects.equals(origin, actual.origin()), "Snapshot origin did not round-trip");
        expectRejected(Arrays.copyOf(stored, stored.length - 2));
        if (origin == null) {
            final byte[] legacy = stored.clone();
            ByteBuffer.wrap(legacy).putInt(SnapshotSerializer.LEGACY_MAGIC);
            require(SnapshotSerializer.deserialize(legacy).blockCount() == 4, "Legacy SARP snapshot was rejected");
        }
    }

    private static void expectRejected(final byte[] data) {
        try {
            SnapshotSerializer.deserialize(data);
        } catch (final IOException expected) {
            return;
        }
        throw new AssertionError("Snapshot with a truncated body or trailer was accepted");
    }

    private static void require(final boolean condition, final String message) {
        if (!condition) throw new AssertionError(message);
    }
}
