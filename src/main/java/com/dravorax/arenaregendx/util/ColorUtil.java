/*
 * ArenaRegenDX - Premium Arena Regeneration Plugin
 * Copyright (C) 2024 DravoraX
 */

package com.dravorax.arenaregendx.util;

import com.dravorax.arenaregendx.scheduler.ServerAccess;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** Format the plugin's MiniMessage templates for Bukkit inventory, chat and action bar APIs. */
public final class ColorUtil {
    private static final java.util.regex.Pattern TAG = java.util.regex.Pattern.compile("<([^>]+)>");

    // Only loaded on Paper. Spigot and CraftBukkit don't ship Adventure.
    private static final class PaperText {
        static final net.kyori.adventure.text.minimessage.MiniMessage MINI =
                net.kyori.adventure.text.minimessage.MiniMessage.miniMessage();
        static final net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer LEGACY =
                net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.builder()
                        .character('§').hexColors().useUnusualXRepeatedCharacterHexFormat().build();

        static String render(final String input) {
            return LEGACY.serialize(MINI.deserialize(input));
        }

        static void actionBar(final Player player, final String text) {
            player.sendActionBar(LEGACY.deserialize(text));
        }
    }

    @SuppressWarnings("deprecation")
    private static final class SpigotText {
        private static volatile boolean available = hasSpigotChat();

        private static boolean hasSpigotChat() {
            try {
                Player.class.getMethod("spigot");
                return true;
            } catch (final NoSuchMethodException | LinkageError unavailable) {
                return false;
            }
        }
        static void actionBar(final Player player, final String text) {
            if (!available) return;
            try {
                player.spigot().sendMessage(net.md_5.bungee.api.ChatMessageType.ACTION_BAR,
                        net.md_5.bungee.api.chat.TextComponent.fromLegacyText(text));
            } catch (final UnsupportedOperationException | LinkageError unsupported) {
                // CraftBukkit can expose the Spigot stub without implementing action bars.
                available = false;
            }
        }
    }

    private static final char[] SMALL_CAPS = new char[128];

    static {
        final String from = "abcdefghijklmnopqrstuvwxyz";
        final String to = "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘǫʀꜱᴛᴜᴠᴡxʏᴢ";
        for (int i = 0; i < from.length(); i++) {
            SMALL_CAPS[from.charAt(i)] = to.charAt(i);
            SMALL_CAPS[Character.toUpperCase(from.charAt(i))] = to.charAt(i);
        }
    }

    private ColorUtil() {
        // utility class
    }

    // Keep one palette for menus, commands and action bars. Bukkit receives the
    // same RGB values via legacy section codes when Adventure is unavailable.
    private static String theme(String input) {
        return input.replace("<iris>", "<#BDA9FF>").replace("<ice>", "<#79E3FF>")
                .replace("<mint>", "<#72F1C1>").replace("<coral>", "<#FF8399>")
                .replace("<muted>", "<#A8B6CE>").replace("<dim>", "<#687896>");
    }

    private static String legacyRgb(final String hex) {
        final StringBuilder result = new StringBuilder("§x");
        for (int i = 1; i < 7; i++) result.append('§').append(hex.charAt(i));
        return result.toString();
    }

    public static @NotNull String mini(@Nullable final String input) {
        if (input == null || input.isEmpty()) return "";
        final String styled = theme(input);
        if (ServerAccess.PAPER) return PaperText.render(styled);
        return TAG.matcher(styled).replaceAll(match -> {
            final String tag = match.group(1);
            if (tag.startsWith("/")) return "§r";
            if (tag.startsWith("gradient:#") && tag.length() >= 16) return legacyRgb(tag.substring(9, 16));
            if (tag.startsWith("#") && tag.length() == 7) return legacyRgb(tag);
            try {
                return org.bukkit.ChatColor.valueOf(tag.toUpperCase(java.util.Locale.ROOT)).toString();
            } catch (final IllegalArgumentException unknown) {
                return java.util.regex.Matcher.quoteReplacement(match.group());
            }
        });
    }

    public static void selectionMessage(final Player player, final String text) {
        actionBar(player, text);
        if (!ServerAccess.PAPER && !SpigotText.available) player.sendMessage(text);
    }

    public static void actionBar(final Player player, final String text) {
        if (ServerAccess.PAPER) PaperText.actionBar(player, text);
        else SpigotText.actionBar(player, text);
    }

    /**
     * Strip all MiniMessage / legacy formatting from a string, returning plain text.
     * Useful for log-safe output and filename validation.
     *
     * @param input the input.
     * @return plain text.
     */
    public static @NotNull String plain(@Nullable final String input) {
        if (input == null) {
            return "";
        }
        // Strip legacy ampersand codes & MiniMessage tags.
        String s = input.replaceAll("[&§][0-9a-fk-orA-FK-OR]", "");
        s = s.replaceAll("<[^>]*>", "");
        return s;
    }

    /**
     * Convert Latin letters to Unicode small-caps, leaving MiniMessage tags,
     * digits and punctuation untouched.
     */
    public static @NotNull String smallCaps(@Nullable final String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        final StringBuilder out = new StringBuilder(input.length());
        boolean inTag = false;
        for (int i = 0; i < input.length(); i++) {
            final char c = input.charAt(i);
            if (c == '<') {
                inTag = true;
                out.append(c);
                continue;
            }
            if (c == '>') {
                inTag = false;
                out.append(c);
                continue;
            }
            if (!inTag && c < SMALL_CAPS.length && SMALL_CAPS[c] != 0) {
                out.append(SMALL_CAPS[c]);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    public static @NotNull String named(@NotNull final String color, @NotNull final String text) {
        return color + smallCaps(text);
    }

    public static @NotNull String loreLine(@NotNull final String text) {
        final int split = text.indexOf("  ");
        if (split > 0) {
            return "<muted>" + smallCaps(text.substring(0, split)) + "  <white>" + text.substring(split + 2);
        }
        return "<muted>" + text;
    }

    /**
     * Sanitize a name for use as a filesystem-safe identifier.
     *
     * @param raw the raw name.
     * @return a sanitized name (lowercase alnum + dash + underscore).
     */
    public static @NotNull String sanitizeName(@Nullable final String raw) {
        if (raw == null) {
            return "unnamed";
        }
        final String plain = plain(raw).trim().toLowerCase(java.util.Locale.ROOT);
        final StringBuilder sb = new StringBuilder(plain.length());
        for (int i = 0; i < plain.length(); i++) {
            final char c = plain.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        final String out = sb.toString();
        return out.isEmpty() ? "unnamed" : out;
    }
}
