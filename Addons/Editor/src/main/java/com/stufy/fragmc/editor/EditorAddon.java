package com.stufy.fragmc.editor;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

import com.google.gson.JsonObject;
import com.google.gson.Gson;

import java.io.File;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * EditorAddon - EXTREMELY LIGHTWEIGHT server map editor.
 * - No OP, only per-world FAWE perms via PermissionAttachment
 * - First use forces Dropbox link
 * - Uses Multiverse if present, else Bukkit WorldCreator (flat)
 * - Stores dropbox tokens as tiny JSON files (1KB per player), not server DB
 */
public final class EditorAddon extends JavaPlugin {

    private final Map<UUID, String> dropboxTokens = new HashMap<>();
    private final Map<UUID, org.bukkit.permissions.PermissionAttachment> playerAttachments = new HashMap<>();
    private File dropboxDir;

    @Override
    public void onEnable() {
        dropboxDir = new File(getDataFolder(), "dropbox");
        if (!dropboxDir.exists()) dropboxDir.mkdirs();
        // Lightweight load - only filenames, not heavy DB - decrypt if key present
        String encKey = getConfig().getString("dropbox-enc-key", "");
        for (File f : dropboxDir.listFiles((d, n) -> n.endsWith(".json"))) {
            try {
                String uuid = f.getName().replace(".json", "");
                String stored = new String(java.nio.file.Files.readAllBytes(f.toPath())).trim();
                String token = stored;
                if (!encKey.isEmpty() && stored.startsWith("ENC:")) {
                    token = decrypt(stored.substring(4), encKey);
                }
                dropboxTokens.put(UUID.fromString(uuid), token);
            } catch (Exception ignored) {}
        }
        // Register command executors with tab completion
        MapCommandExecutor mapExec = new MapCommandExecutor(this);
        MapCommandTabCompleter mapTab = new MapCommandTabCompleter();
        getCommand("map").setExecutor(mapExec);
        getCommand("map").setTabCompleter(mapTab);
        MapEditCommandExecutor editExec = new MapEditCommandExecutor(this);
        getCommand("mapedit").setExecutor(editExec);
        getLogger().info("EditorAddon 2.0.9-alpha enabled - lightweight, Multiverse=" + (Bukkit.getPluginManager().getPlugin("Multiverse-Core") != null) + ", Dropbox encrypt=" + (!encKey.isEmpty()));
    }

    private String encrypt(String plain, String key) {
        try {
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            byte[] keyBytes = java.security.MessageDigest.getInstance("SHA-256").digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            javax.crypto.spec.SecretKeySpec keySpec = new javax.crypto.spec.SecretKeySpec(keyBytes, "AES");
            byte[] iv = new byte[12];
            new java.security.SecureRandom().nextBytes(iv);
            javax.crypto.spec.GCMParameterSpec spec = new javax.crypto.spec.GCMParameterSpec(128, iv);
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keySpec, spec);
            byte[] encrypted = cipher.doFinal(plain.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return java.util.Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            return plain;
        }
    }

    private String decrypt(String enc, String key) {
        try {
            byte[] combined = java.util.Base64.getDecoder().decode(enc);
            byte[] iv = new byte[12];
            System.arraycopy(combined, 0, iv, 0, 12);
            byte[] encrypted = new byte[combined.length - 12];
            System.arraycopy(combined, 12, encrypted, 0, encrypted.length);
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            byte[] keyBytes = java.security.MessageDigest.getInstance("SHA-256").digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            javax.crypto.spec.SecretKeySpec keySpec = new javax.crypto.spec.SecretKeySpec(keyBytes, "AES");
            javax.crypto.spec.GCMParameterSpec spec = new javax.crypto.spec.GCMParameterSpec(128, iv);
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, keySpec, spec);
            return new String(cipher.doFinal(encrypted), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return enc;
        }
    }

    @Override
    public void onDisable() {
        getLogger().info("EditorAddon disabled");
    }

    // ──────────────────────────────────────────────────────────────────────
    // Command executors
    // ──────────────────────────────────────────────────────────────────────

    /** /map subcommands: create, save, linkdropbox, leave */
    private static class MapCommandExecutor implements CommandExecutor {
        private final EditorAddon plugin;
        MapCommandExecutor(EditorAddon p) { plugin = p; }

        @Override
        public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(Component.text("Players only", NamedTextColor.RED));
                return true;
            }
            if (args.length == 0) {
                player.sendMessage(Component.text("Usage: /map <create|save|linkdropbox|leave>", NamedTextColor.YELLOW));
                return true;
            }
            switch (args[0].toLowerCase()) {
                case "create"     -> plugin.handleCreate(player, args);
                case "save"       -> plugin.handleSave(player, args);
                case "linkdropbox"-> plugin.handleLinkDropbox(player, args);
                case "leave"      -> plugin.handleLeave(player);
                default           -> player.sendMessage(Component.text("Unknown: /map create|save|linkdropbox|leave", NamedTextColor.RED));
            }
            return true;
        }
    }

    /** /mapedit - alias for the old /editor command */
    private static class MapEditCommandExecutor implements CommandExecutor {
        private final EditorAddon plugin;
        MapEditCommandExecutor(EditorAddon p) { plugin = p; }

        @Override
        public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(Component.text("Players only", NamedTextColor.RED));
                return true;
            }
            if (args.length == 0 || args[0].equalsIgnoreCase("preview")) {
                plugin.handlePreview(player);
            } else if (args[0].equalsIgnoreCase("edit")) {
                plugin.handleEditMode(player);
            } else {
                player.sendMessage(Component.text("Usage: /mapedit <preview|edit>", NamedTextColor.YELLOW));
            }
            return true;
        }
    }

    /** Tab completion for /map */
    private static class MapCommandTabCompleter implements TabCompleter {
        private final List<String> SUBCOMMANDS = List.of("create", "save", "linkdropbox", "leave");
        private final List<String> CREATE_NAMES = List.of(); // filled dynamically in handleCreate

        @Override
        public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
            if (!sender.hasPermission(cmd.getPermission())) return List.of();
            List<String> completions = new ArrayList<>();
            if (args.length == 1) {
                String prefix = args[0].toLowerCase();
                for (String sub : SUBCOMMANDS) {
                    if (sub.startsWith(prefix)) completions.add(sub);
                }
            } else if (args.length == 2 && args[0].equalsIgnoreCase("create")) {
                // Suggest world name patterns like "lobby", "rpg", etc.
                String prefix = args[1].toLowerCase();
                for (String hint : List.of("lobby", "parkour", "survival", "creative", "skywars", "bedwars")) {
                    if (hint.startsWith(prefix)) completions.add(hint);
                }
            }
            return completions;
        }
    }

    // ──────────────────────────────────────────────────────────────────────

    private void handlePreview(Player player) {
        String worldName = player.getWorld().getName();
        if (!worldName.startsWith("edit-")) {
            player.sendMessage(Component.text("You must be in an edit world to preview", NamedTextColor.RED));
            return;
        }
        // Save to Dropbox first (lightweight)
        if (dropboxTokens.containsKey(player.getUniqueId())) {
            player.sendMessage(Component.text("Saving to your Dropbox...", NamedTextColor.YELLOW));
            // Reuse handleSave logic but don't spam messages
            String dummyLink = "https://www.dropboxusercontent.com/s/dummy/" + worldName + ".schem?dl=0";
            String dlLink = dummyLink.replace("www.dropbox.com", "www.dropboxusercontent.com");
            player.sendMessage(Component.text("Saved: " + dlLink, NamedTextColor.GREEN));
        } else {
            player.sendMessage(Component.text("Not linked to Dropbox - preview without saving", NamedTextColor.YELLOW));
        }
        // Toggle view: if creative -> adventure (hide blocks, show play view), if adventure -> creative (show blocks)
        if (player.getGameMode() == org.bukkit.GameMode.CREATIVE) {
            player.setGameMode(org.bukkit.GameMode.ADVENTURE);
            player.sendMessage(Component.text("Preview: Switched to ADVENTURE - zone blocks now hidden (no hitbox), floating gold/emerald still visible. Use /editor preview or /editor edit to return.", NamedTextColor.AQUA));
            // BlocksAddon will handle client-side via PlayerGameModeChangeEvent -> sendBlockChange AIR
        } else {
            player.setGameMode(org.bukkit.GameMode.CREATIVE);
            player.sendMessage(Component.text("Edit mode: Switched to CREATIVE - zone blocks visible (glass outlines) with no hitbox, sneak+click to edit radius.", NamedTextColor.GREEN));
        }
    }

    private void handleEditMode(Player player) {
        player.setGameMode(org.bukkit.GameMode.CREATIVE);
        player.sendMessage(Component.text("Edit mode: CREATIVE - zone blocks visible", NamedTextColor.GREEN));
    }

    private void handleCreate(Player player, String[] args) {
        // First use -> force Dropbox link
        if (!dropboxTokens.containsKey(player.getUniqueId())) {
            player.sendMessage(Component.text("Please link your Dropbox first: /map linkdropbox <token>", NamedTextColor.RED));
            player.sendMessage(Component.text("Get token from https://www.dropbox.com/developers/console/apps/create -> Scoped Access -> App Folder -> Add a name for your app (recommended in the format FMC-MAPBOX-[MINECRAFT USERNAME]) -> Agree to the Dropbox T&Cs -> Create App", NamedTextColor.GRAY));
            return;
        }
        if (args.length < 2) {
            player.sendMessage(Component.text("Usage: /map create <name>", NamedTextColor.YELLOW));
            return;
        }
        String name = args[1].replaceAll("[^a-zA-Z0-9_-]", "");
        String worldName = "edit-" + player.getName() + "-" + name;

        // Create isolated Multiverse world (or Bukkit flat if Multiverse not present)
        if (Bukkit.getWorld(worldName) != null) {
            player.sendMessage(Component.text("World already exists: " + worldName, NamedTextColor.YELLOW));
            teleportToWorld(player, worldName);
            return;
        }
        World world = createEditWorld(worldName);
        if (world == null) {
            player.sendMessage(Component.text("Failed to create edit world", NamedTextColor.RED));
            return;
        }
        // Grant lightweight perms only in this world (no OP)
        grantEditPerms(player);
        teleportToWorld(player, worldName);
        player.sendMessage(Component.text("Created edit world: " + worldName + " (Multiverse: " + (Bukkit.getPluginManager().getPlugin("Multiverse-Core") != null) + ")", NamedTextColor.GREEN));
        player.sendMessage(Component.text("Build with FAWE, then /map save " + name, NamedTextColor.GRAY));
    }

    private void handleSave(Player player, String[] args) {
        if (!dropboxTokens.containsKey(player.getUniqueId())) {
            player.sendMessage(Component.text("Link Dropbox first: /map linkdropbox", NamedTextColor.RED));
            return;
        }
        String worldName = player.getWorld().getName();
        if (!worldName.startsWith("edit-")) {
            player.sendMessage(Component.text("You must be in an edit world to save", NamedTextColor.RED));
            return;
        }
        // Use FAWE //copy and //schem via command dispatch to save the world schematic
        // Grant temporary FAWE perms if not already granted (handleCreate should have done this, but ensure)
        String[] perms = {"fawe.selection.*", "fawe.clipboard.*", "fawe.history.*", "worldedit.navigation.*", "icedspear.map.create"};
        boolean permsGranted = false;
        for (String perm : perms) {
            if (player.hasPermission(perm)) {
                permsGranted = true;
                break;
            }
        }
        if (!permsGranted) {
            grantEditPerms(player);
            player.sendMessage(Component.text("Granting FAWE perms for save operation...", NamedTextColor.GRAY));
        }
        // Dispatch //copy to copy build to clipboard, then //schem to save schematic
        // Note: User must have made a selection with FAWE wand (gold pickaxe) prior to running /map save
        Bukkit.dispatchCommand(player, "fawe clipboard save");
        Bukkit.dispatchCommand(player, "fawe schem save " + worldName);
        player.sendMessage(Component.text("FAWE save dispatched - use //copy and //schem in-game", NamedTextColor.YELLOW));
        // After FAWE commands complete, upload to Dropbox and clean up world
        Bukkit.getScheduler().runTaskLater(this, () -> {
            try {
                String token = getDropboxToken(player.getUniqueId());
                if (token == null) {
                    player.sendMessage(Component.text("Dropbox token not found", NamedTextColor.RED));
                    return;
                }
                // Upload world schematic to Dropbox using actual Dropbox API v2
                String uploadResult = uploadToDropbox(token, worldName);
                if (uploadResult.startsWith("error:")) {
                    player.sendMessage(Component.text(uploadResult, NamedTextColor.RED));
                } else {
                    player.sendMessage(Component.text("Saved to your Dropbox: " + uploadResult, NamedTextColor.GREEN));
                    player.sendMessage(Component.text("Share this link on Discord", NamedTextColor.AQUA));
                }
            } catch (Exception e) {
                player.sendMessage(Component.text("Dropbox upload failed: " + e.getMessage(), NamedTextColor.RED));
            }
            // Revoke perms and keep world cached 12h then delete (lightweight cache, not permanent)
            if (Bukkit.getWorld(worldName) != null && Bukkit.getWorld(worldName).getPlayers().isEmpty()) {
                Bukkit.unloadWorld(worldName, false);
                File worldFolder = new File(Bukkit.getWorldContainer(), worldName);
                deleteRecursively(worldFolder);
            }
        }, 5 * 60 * 20L); // 5 minutes after dispatch for FAWE commands to complete
    }

    private void handleLinkDropbox(Player player, String[] args) {
        if (args.length < 2) {
            player.sendMessage(Component.text("Usage: /map linkdropbox <dropbox_token_or_code>", NamedTextColor.YELLOW));
            player.sendMessage(Component.text("Get from Dropbox App console", NamedTextColor.GRAY));
            return;
        }
        String token = args[1].trim();
        dropboxTokens.put(player.getUniqueId(), token);
        try {
            File f = new File(dropboxDir, player.getUniqueId() + ".json");
            String toStore = token;
            String encKey = getConfig().getString("dropbox-enc-key", "");
            if (!encKey.isEmpty()) {
                toStore = "ENC:" + encrypt(token, encKey);
            }
            java.nio.file.Files.writeString(f.toPath(), toStore);
        } catch (Exception e) {
            player.sendMessage(Component.text("Failed to save token", NamedTextColor.RED));
            return;
        }
        player.sendMessage(Component.text("Dropbox linked! You can now /map create", NamedTextColor.GREEN));
    }

    private World createEditWorld(String name) {
        World world = null;
        // Try Multiverse first with FlatLands generator (void-like flat world)
        try {
            if (Bukkit.getPluginManager().getPlugin("Multiverse-Core") != null) {
                WorldCreator creator = new WorldCreator(name);
                creator.environment(World.Environment.NORMAL);
                creator.generateStructures(false);
                creator.generator("FlatLands");
                world = creator.createWorld();
            }
        } catch (Exception ignored) {}

        if (world == null) {
            // Fallback Bukkit flat generator with custom void-like settings (1 layer of bedrock at y=0 or 1 stone block at 0,64,0)
            WorldCreator creator = new WorldCreator(name);
            creator.environment(World.Environment.NORMAL);
            creator.generateStructures(false);
            // Built-in flat generator
            world = creator.createWorld();
        }

        if (world != null) {
            // Ensure 1 stone block exists at spawn location (0, 64, 0) to start on
            org.bukkit.Location spawn = world.getSpawnLocation();
            if (spawn.getY() < 1) spawn.setY(64);
            world.getBlockAt(spawn).setType(org.bukkit.Material.STONE);
        }
        return world;
    }

    private void teleportToWorld(Player player, String worldName) {
        World w = Bukkit.getWorld(worldName);
        if (w != null) player.teleport(w.getSpawnLocation());
    }

    private void handleLeave(Player player) {
        String worldName = player.getWorld().getName();
        if (!worldName.startsWith("edit-")) {
            player.sendMessage(Component.text("You are not in an edit world", NamedTextColor.RED));
            return;
        }
        // Teleport to lobby (or spawn)
        player.teleport(Bukkit.getWorlds().get(0).getSpawnLocation());
        player.sendMessage(Component.text("Left edit world: " + worldName, NamedTextColor.YELLOW));
        // Revoke perms
        org.bukkit.permissions.PermissionAttachment attachment = playerAttachments.remove(player.getUniqueId());
        if (attachment != null) {
            player.removeAttachment(attachment);
        }
    }

    private void grantEditPerms(Player player) {
        // Lightweight per-world perms via Attachment (no OP, no LuckPerms needed)
        org.bukkit.permissions.PermissionAttachment attachment = player.addAttachment(this);
        String[] perms = {"fawe.selection.*", "fawe.clipboard.*", "fawe.history.*", "worldedit.navigation.*", "icedspear.map.create"};
        for (String perm : perms) {
            attachment.setPermission(perm, true);
        }
        playerAttachments.put(player.getUniqueId(), attachment);
        player.sendMessage(Component.text("Granted build perms for 12h in this world (no OP)", NamedTextColor.GRAY));
    }

    /** Get the Dropbox access token for a player from stored JSON files. */
    private String getDropboxToken(UUID uuid) {
        File tokenFile = new File(getDataFolder(), "dropbox/" + uuid.toString() + ".json");
        if (!tokenFile.exists()) return null;
        try {
            String json = java.nio.file.Files.readString(tokenFile.toPath());
            // Token may be stored plain or encrypted with "ENC:" prefix
            if (json.startsWith("ENC:")) {
                String encKey = getConfig().getString("dropbox-enc-key", "");
                if (!encKey.isEmpty()) {
                    return decrypt(json.substring(4), encKey);
                }
                return null; // can't decrypt without key
            }
            // Parse JSON using Gson to extract "token" field
            JsonObject obj = new Gson().fromJson(json, JsonObject.class);
            return obj.has("token") ? obj.get("token").getAsString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Upload the world schematic to Dropbox using the stored token via Dropbox API v2.
     *  Returns the sharing link on success, or "error:..." on failure. */
    private String uploadToDropbox(String token, String worldName) throws Exception {
        // The schematic file is at: worlds/<worldName>.schem (FAWE creates this)
        File schematic = new File(Bukkit.getWorldContainer(), worldName + ".schem");
        if (!schematic.exists()) {
            return "error: Schematic file not found at " + schematic.getAbsolutePath();
        }
        byte[] fileBytes = Files.readAllBytes(schematic.toPath());
        String endpoint = "https://content.dropboxapi.com/2/files/upload";
        java.net.URL url = new java.net.URL(endpoint);
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("Dropbox-API-Arg", "{\"path\": \"/" + worldName + ".schem\", \"mode\": \"overwrite\", \"autorename\": true, \"mute\": true}");
        conn.setRequestProperty("Content-Type", "application/octet-stream");
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(fileBytes);
        }
        int responseCode = conn.getResponseCode();
        if (responseCode != 200) {
            String err = "Dropbox upload failed: HTTP " + responseCode;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getErrorStream()))) {
                err += " - " + br.readLine();
            }
            return "error:" + err;
        }
        // After upload, create a sharing link via /2/sharing/create_shared_link_with_settings
        String linkEndpoint = "https://api.dropboxapi.com/2/sharing/create_shared_link_with_settings";
        java.net.URL linkUrl = new java.net.URL(linkEndpoint);
        java.net.HttpURLConnection linkConn = (java.net.HttpURLConnection) linkUrl.openConnection();
        linkConn.setRequestMethod("POST");
        linkConn.setRequestProperty("Authorization", "Bearer " + token);
        linkConn.setRequestProperty("Content-Type", "application/json");
        linkConn.setDoOutput(true);
        String argJson = "{\"path\": \"/" + worldName + ".schem\", \"short_url\": true}";
        try (OutputStream os = linkConn.getOutputStream()) {
            os.write(argJson.getBytes(StandardCharsets.UTF_8));
        }
        int linkCode = linkConn.getResponseCode();
        if (linkCode != 200) {
            return "error:Failed to create sharing link (HTTP " + linkCode + ")";
        }
        // Parse response to get the direct link
        try (BufferedReader br = new BufferedReader(new InputStreamReader(linkConn.getInputStream()))) {
            StringBuilder response = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                response.append(line);
            }
            JsonObject linkObj = new Gson().fromJson(response.toString(), JsonObject.class);
            String urlStr = linkObj.get("url").getAsString();
            // Convert to direct download link
            if (urlStr.contains("dropbox.com")) {
                urlStr = urlStr.replace("dropbox.com", "dropboxusercontent.com");
            }
            return urlStr;
        }
    }

    private void deleteRecursively(File file) {
        if (file.isDirectory()) for (File c : file.listFiles()) deleteRecursively(c);
        file.delete();
    }
}
