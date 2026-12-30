package com.dravorax.arenaregendx.nms;

import org.bukkit.Chunk;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.Predicate;

/** Reads a loaded chunk on its owning region. An unavailable bridge leaves comparison to Bukkit. */
public final class ChunkSections {
    private static final @Nullable Access ACCESS = bind();
    private final Object[] sections;
    private final int minSection;

    private ChunkSections(final Object[] sections, final int minSection) {
        this.sections = sections;
        this.minSection = minSection;
    }

    public static @Nullable ChunkSections read(final Chunk chunk, final int minHeight) {
        if (ACCESS == null || !ACCESS.chunkType.isInstance(chunk)) return null;
        try {
            final Object handle = (Object) ACCESS.chunkHandle.invokeExact((Object) chunk);
            return new ChunkSections((Object[]) ACCESS.sections.invokeExact(handle), minHeight >> 4);
        } catch (final Throwable unavailable) {
            return null;
        }
    }

    /** Native block states are canonical. Only reuse a palette ID on an identity match. */
    public @Nullable Object stateAt(final int x, final int y, final int z) {
        final Object section = at(y);
        if (section == null) return null;
        try {
            return (Object) ACCESS.state.invokeExact(section, x & 15, y & 15, z & 15);
        } catch (final Throwable unavailable) {
            return null;
        }
    }

    /** Check one contiguous row in this section. Tiles must take the full restore path. */
    public boolean matchesRow(final int x, final int y, final int z, final int width,
                              final int[] ids, final int flat, final Object[] palette, final boolean[] tiles) {
        final Object section = at(y);
        if (section == null) return false;
        try {
            for (int i = 0; i < width; i++) {
                final int id = ids[flat + i];
                if (tiles[id] || palette[id] == null ||
                        (Object) ACCESS.state.invokeExact(section, (x + i) & 15, y & 15, z & 15) != palette[id]) {
                    return false;
                }
            }
            return true;
        } catch (final Throwable unavailable) {
            return false;
        }
    }

    public boolean allMatch(final int y, final @Nullable Object expected, final boolean air) {
        final Object section = at(y);
        if (section == null || expected == null) return false;
        try {
            if (air) return (boolean) ACCESS.onlyAir.invokeExact(section);
            final Predicate<Object> different = state -> state != expected;
            return !(boolean) ACCESS.maybeHas.invokeExact(section, different);
        } catch (final Throwable unavailable) {
            return false;
        }
    }

    /** A null result means the caller must compare using the Bukkit block state. */
    public @Nullable Boolean matches(final int x, final int y, final int z, final @Nullable Object expected,
                                     final boolean air) {
        final Object section = at(y);
        if (section == null || expected == null) return null;
        try {
            final Object state = (Object) ACCESS.state.invokeExact(section, x & 15, y & 15, z & 15);
            return state == expected || air && (boolean) ACCESS.air.invokeExact(state);
        } catch (final Throwable unavailable) {
            return null;
        }
    }

    private @Nullable Object at(final int y) {
        final int index = (y >> 4) - minSection;
        return index >= 0 && index < sections.length ? sections[index] : null;
    }

    private static @Nullable Access bind() {
        try {
            final var lookup = MethodHandles.publicLookup();
            final Class<?> craftChunk = Class.forName("org.bukkit.craftbukkit.CraftChunk");
            final Class<?> status = Class.forName("net.minecraft.world.level.chunk.status.ChunkStatus");
            final Class<?> chunk = Class.forName("net.minecraft.world.level.chunk.ChunkAccess");
            final Class<?> section = Class.forName("net.minecraft.world.level.chunk.LevelChunkSection");
            final Class<?> state = Class.forName("net.minecraft.world.level.block.state.BlockState");
            return new Access(craftChunk,
                    MethodHandles.insertArguments(lookup.unreflect(craftChunk.getMethod("getHandle", status)),
                            1, status.getField("FULL").get(null)).asType(MethodType.methodType(Object.class, Object.class)),
                    lookup.unreflect(chunk.getMethod("getSections")).asType(MethodType.methodType(Object[].class, Object.class)),
                    lookup.unreflect(section.getMethod("getBlockState", int.class, int.class, int.class))
                            .asType(MethodType.methodType(Object.class, Object.class, int.class, int.class, int.class)),
                    lookup.unreflect(section.getMethod("hasOnlyAir")).asType(MethodType.methodType(boolean.class, Object.class)),
                    lookup.unreflect(section.getMethod("maybeHas", Predicate.class))
                            .asType(MethodType.methodType(boolean.class, Object.class, Predicate.class)),
                    lookup.unreflect(state.getMethod("isAir")).asType(MethodType.methodType(boolean.class, Object.class)));
        } catch (final ReflectiveOperationException | LinkageError unavailable) {
            return null;
        }
    }

    private record Access(Class<?> chunkType, MethodHandle chunkHandle, MethodHandle sections, MethodHandle state,
                          MethodHandle onlyAir, MethodHandle maybeHas, MethodHandle air) {}
}
