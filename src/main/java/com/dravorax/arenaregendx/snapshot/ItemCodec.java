package com.dravorax.arenaregendx.snapshot;

import com.dravorax.arenaregendx.scheduler.ServerAccess;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Preserve Paper item bytes. Use Bukkit's full item serializer on servers without that API. */
final class ItemCodec {
    private ItemCodec() {}

    static void write(final DataOutputStream out, final ItemStack item) throws IOException {
        final byte[] bytes;
        if (ServerAccess.PAPER) {
            bytes = item.serializeAsBytes();
        } else {
            final YamlConfiguration data = new YamlConfiguration();
            data.set("item", item);
            bytes = ("#ARDX\n" + data.saveToString()).getBytes(StandardCharsets.UTF_8);
        }
        SnapshotSerializer.writeVarInt(out, bytes.length);
        out.write(bytes);
    }

    static ItemStack read(final DataInputStream in) throws IOException {
        final int len = SnapshotSerializer.readVarInt(in);
        if (len <= 0 || len > in.available()) throw new IOException("Invalid item length");
        final byte[] bytes = new byte[len];
        in.readFully(bytes);
        if (bytes[0] != '#') {
            if (!ServerAccess.PAPER) throw new IOException("Paper item data requires a Paper-compatible server");
            return ItemStack.deserializeBytes(bytes);
        }
        final YamlConfiguration data = new YamlConfiguration();
        try {
            data.loadFromString(new String(bytes, StandardCharsets.UTF_8));
        } catch (final InvalidConfigurationException error) {
            throw new IOException("Invalid Bukkit item", error);
        }
        final ItemStack item = data.getItemStack("item");
        if (item == null) throw new IOException("Missing Bukkit item");
        return item;
    }
}
