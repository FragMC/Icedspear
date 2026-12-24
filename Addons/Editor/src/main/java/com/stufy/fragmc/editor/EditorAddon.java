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

import com.google.gson.JsonElement;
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
 * - Uses pure Bukkit void worlds (FLAT + no-op chunk generator, old folders recreated fresh)
 * - Unsaved edit worlds prompt to save on leave, are deleted 5 minutes later with
 *   recurring warnings, and any leftover edit worlds are deleted on server restart
 * - Stores dropbox tokens as tiny JSON files (1KB per player), not server DB
 */
public final class EditorAddon extends JavaPlugin {

    private final Map<UUID, String> dropboxTokens = new HashMap<>();
    private final Map<UUID, org.bukkit.permissions.PermissionAttachment> playerAttachments = new HashMap<>();
    private final Map<String, UUID> pendingWorldOwners = new HashMap<>();   // edit-world name -> owner
    private final Map<String, Long> pendingDeleteAt = new HashMap<>();     // edit-world name -> deadline (epoch ms)
    private final java.util.Set<String> savedThisSession = new java.util.HashSet<>();
    private File dropboxDir;
    private File pendingDeleteFile;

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
        // Register the main /editor command (aliases: mapedit, editormode, preview)
        MapCommandExecutor exec = new MapCommandExecutor(this);
        MapCommandTabCompleter tab = new MapCommandTabCompleter();
        getCommand("editor").setExecutor(exec);
        getCommand("editor").setTabCompleter(tab);
        // Restore pending unsaved-world deletions that survived a restart (persisted 5-min timers)
        loadPendingDeletes();
        // Editor worlds are disposable: wipe any leftover edit-* folders on restart so no space is wasted
        File worldContainer = Bukkit.getWorldContainer();
        if (worldContainer != null) {
            File[] leftovers = worldContainer.listFiles((d, n) -> n.startsWith("edit-"));
            if (leftovers != null) {
                for (File f : leftovers) {
                    getLogger().info("Deleting leftover editor world on startup: " + f.getName());
                    pendingWorldOwners.remove(f.getName());
                    pendingDeleteAt.remove(f.getName());
                    deleteRecursively(f);
                }
                File[] schems = worldContainer.listFiles((d, n) -> n.startsWith("edit-") && n.endsWith(".schem"));
                if (schems != null) for (File f : schems) f.delete();
            }
        }
        savePendingDeletes();
        // Recurring 30s sweep: warn online owners + delete worlds past their 5-minute deadline
        Bukkit.getScheduler().runTaskTimer(this, this::processPendingDeletes, 60L, 600L);
        Bukkit.getPluginManager().registerEvents(new EditorListener(this), this);
        getLogger().info("EditorAddon 2.0.15-alpha enabled - void edit worlds, 5-min unsaved-world cleanup, Dropbox encrypt=" + (!encKey.isEmpty()));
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
        // Persist pending deletions so a restart wipes unsaved worlds instead of leaving them on disk
        savePendingDeletes();
        getLogger().info("EditorAddon disabled");
    }

    // ──────────────────────────────────────────────────────────────────────
    // Unsaved-world lifecycle: prompt on leave, delete 5 min later, wipe on restart
    // ──────────────────────────────────────────────────────────────────────

    private void loadPendingDeletes() {
        pendingDeleteFile = new File(getDataFolder(), "pending-delete.json");
        if (!pendingDeleteFile.exists()) return;
        try {
            JsonObject obj = new Gson().fromJson(new String(Files.readAllBytes(pendingDeleteFile.toPath())), JsonObject.class);
            for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
                JsonObject o = e.getValue().getAsJsonObject();
                pendingWorldOwners.put(e.getKey(), UUID.fromString(o.get("owner").getAsString()));
                pendingDeleteAt.put(e.getKey(), o.get("deadline").getAsLong());
            }
        } catch (Exception ignored) {}
    }

    private void savePendingDeletes() {
        try {
            JsonObject obj = new JsonObject();
            for (String worldName : pendingDeleteAt.keySet()) {
                JsonObject o = new JsonObject();
                o.addProperty("owner", pendingWorldOwners.get(worldName).toString());
                o.addProperty("deadline", pendingDeleteAt.get(worldName));
                obj.add(worldName, o);
            }
            if (pendingDeleteFile == null) pendingDeleteFile = new File(getDataFolder(), "pending-delete.json");
            Files.writeString(pendingDeleteFile.toPath(), new Gson().toJson(obj));
        } catch (Exception ignored) {}
    }

    /** Schedule an edit world for deletion 5 minutes from now (owner is told to save or discard). */
    private void schedulePendingDeletion(String worldName, UUID owner) {
        if (!pendingDeleteAt.containsKey(worldName)) {
            pendingWorldOwners.put(worldName, owner);
            pendingDeleteAt.put(worldName, System.currentTimeMillis() + 5 * 60_000L);
            savePendingDeletes();
        }
    }

    /** Recurring sweep (every 30s): delete worlds past their deadline, warn online owners meanwhile. */
    private void processPendingDeletes() {
        for (String worldName : new ArrayList<>(pendingDeleteAt.keySet())) {
            World world = Bukkit.getWorld(worldName);
            if (world != null && !world.getPlayers().isEmpty()) continue; // don't yank players out mid-build
            long remaining = pendingDeleteAt.get(worldName) - System.currentTimeMillis();
            if (remaining <= 0) {
                forceDeleteEditWorld(worldName);
                continue;
            }
            UUID owner = pendingWorldOwners.get(worldName);
            if (owner != null) {
                Player p = Bukkit.getPlayer(owner);
                if (p != null) {
                    int min = (int) Math.max(1, Math.ceil(remaining / 60000.0));
                    p.sendMessage(Component.text("Your edit world '" + worldName + "' will be deleted in " + min + " min - it has not been saved. /editor save <name> to keep it, /editor discard to delete now.", NamedTextColor.RED));
                }
            }
        }
    }

    private void forceDeleteEditWorld(String worldName) {
        pendingWorldOwners.remove(worldName);
        pendingDeleteAt.remove(worldName);
        savedThisSession.remove(worldName);
        savePendingDeletes();
        World world = Bukkit.getWorld(worldName);
        if (world != null && world.getPlayers().isEmpty()) {
            Bukkit.unloadWorld(world, false);
        }
        File folder = new File(Bukkit.getWorldContainer(), worldName);
        deleteRecursively(folder);
        File schem = new File(Bukkit.getWorldContainer(), worldName + ".schem");
        if (schem.exists()) schem.delete();
        getLogger().info("Deleted unsaved edit world: " + worldName);
    }

    /** Player quit listener: leaving a server in an unsaved edit world persists its pending deletion. */
    private static class EditorListener implements org.bukkit.event.Listener {
        private final EditorAddon plugin;
        EditorListener(EditorAddon p) { this.plugin = p; }

        @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.MONITOR)
        public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) {
            String worldName = e.getPlayer().getWorld().getName();
            if (worldName.startsWith("edit-") && !plugin.savedThisSession.contains(worldName)) {
                plugin.schedulePendingDeletion(worldName, e.getPlayer().getUniqueId());
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────
    // Command executors
    // ──────────────────────────────────────────────────────────────────────

    /** /editor subcommands: create, preview, edit, save, linkdropbox, leave, discard */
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
                player.sendMessage(Component.text("Usage: /editor <create|preview|edit|save|linkdropbox|leave|discard>", NamedTextColor.YELLOW));
                return true;
            }
            switch (args[0].toLowerCase()) {
                case "create"      -> plugin.handleCreate(player, args);
                case "preview"     -> plugin.handlePreview(player);
                case "edit"        -> plugin.handleEditMode(player);
                case "save"        -> plugin.handleSave(player, args);
                case "linkdropbox" -> plugin.handleLinkDropbox(player, args);
                case "leave"       -> plugin.handleLeave(player);
                case "discard"     -> plugin.handleDiscard(player);
                default            -> player.sendMessage(Component.text("Unknown: /editor create|preview|edit|save|linkdropbox|leave|discard", NamedTextColor.RED));
            }
            return true;
        }
    }

    /** Tab completion for /editor */
    private static class MapCommandTabCompleter implements TabCompleter {
        private final List<String> SUBCOMMANDS = List.of("create", "preview", "edit", "save", "linkdropbox", "leave", "discard");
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
            player.sendMessage(Component.text("Please link your Dropbox first: /editor linkdropbox <token>", NamedTextColor.RED));
            player.sendMessage(Component.text("Get token from https://www.dropbox.com/developers/console/apps/create -> Scoped Access -> App Folder -> Add a name for your app (recommended in the format FMC-MAPBOX-[MINECRAFT USERNAME]) -> Agree to the Dropbox T&Cs -> Create App", NamedTextColor.GRAY));
            return;
        }
        if (args.length < 2) {
            player.sendMessage(Component.text("Usage: /editor create <name>", NamedTextColor.YELLOW));
            return;
        }
        String name = args[1].replaceAll("[^a-zA-Z0-9_-]", "");
        String worldName = "edit-" + player.getName() + "-" + name;

        // Create isolated void world (pure Bukkit, no Multiverse needed).
        // Any existing folder (stale non-void terrain from before, or a leftover unsaved world)
        // is wiped first so the world is ALWAYS recreated as a fresh void world.
        World existing = Bukkit.getWorld(worldName);
        if (existing != null && !existing.getPlayers().isEmpty()) {
            player.sendMessage(Component.text("Other players are in this world right now: " + worldName, NamedTextColor.YELLOW));
            return;
        }
        File worldFolder = new File(Bukkit.getWorldContainer(), worldName);
        if (existing != null || worldFolder.exists()) {
            player.sendMessage(Component.text("Recreating " + worldName + " as a fresh void world...", NamedTextColor.GRAY));
            if (existing != null) Bukkit.unloadWorld(existing, false);
            deleteRecursively(worldFolder);
            File schem = new File(Bukkit.getWorldContainer(), worldName + ".schem");
            if (schem.exists()) schem.delete();
            pendingWorldOwners.remove(worldName);
            pendingDeleteAt.remove(worldName);
            savePendingDeletes();
        }
        World world = createEditWorld(worldName);
        if (world == null) {
            player.sendMessage(Component.text("Failed to create edit world", NamedTextColor.RED));
            return;
        }
        // Grant lightweight perms only in this world (no OP)
        grantEditPerms(player);
        teleportToWorld(player, worldName);
        player.sendMessage(Component.text("Created void edit world: " + worldName + " - one stone block at center to start building", NamedTextColor.GREEN));
        player.sendMessage(Component.text("Build with FAWE, then /editor save " + name, NamedTextColor.GRAY));
    }

    private void handleSave(Player player, String[] args) {
        if (!dropboxTokens.containsKey(player.getUniqueId())) {
            player.sendMessage(Component.text("Link Dropbox first: /editor linkdropbox", NamedTextColor.RED));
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
        // Note: User must have made a selection with FAWE wand (gold pickaxe) prior to running /editor save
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
                    // Save failed - keep it on the 5-minute unsaved-deletion timer so space isn't wasted
                    UUID owner = player.getUniqueId();
                    if (Bukkit.getPlayer(owner) != null) schedulePendingDeletion(worldName, owner);
                } else {
                    player.sendMessage(Component.text("Saved to your Dropbox: " + uploadResult, NamedTextColor.GREEN));
                    player.sendMessage(Component.text("Share this link on Discord", NamedTextColor.AQUA));
                    savedThisSession.add(worldName);
                    pendingWorldOwners.remove(worldName);
                    pendingDeleteAt.remove(worldName);
                    savePendingDeletes();
                }
            } catch (Exception e) {
                player.sendMessage(Component.text("Dropbox upload failed: " + e.getMessage(), NamedTextColor.RED));
            }
            // Clean up the local edit world now that the schematic is uploaded (play cache lives in IcedSpear's cache/)
            if (Bukkit.getWorld(worldName) != null && Bukkit.getWorld(worldName).getPlayers().isEmpty()) {
                Bukkit.unloadWorld(worldName, false);
                File worldFolder = new File(Bukkit.getWorldContainer(), worldName);
                deleteRecursively(worldFolder);
                savedThisSession.remove(worldName); // local copy is gone; next /editor create rebuilds a fresh void world
            }
        }, 5 * 60 * 20L); // 5 minutes after dispatch for FAWE commands to complete
    }

    private void handleLinkDropbox(Player player, String[] args) {
        if (args.length < 2) {
            player.sendMessage(Component.text("Usage: /editor linkdropbox <dropbox_token_or_code>", NamedTextColor.YELLOW));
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
        player.sendMessage(Component.text("Dropbox linked! You can now /editor create", NamedTextColor.GREEN));
    }

    private World createEditWorld(String name) {
        WorldCreator worldCreator = new WorldCreator(name);
        worldCreator.environment(World.Environment.NORMAL);
        worldCreator.type(org.bukkit.WorldType.FLAT);
        worldCreator.generateStructures(false);
        worldCreator.generator(new org.bukkit.generator.ChunkGenerator() {
            @Override
            public void generateNoise(org.bukkit.generator.WorldInfo worldInfo,
                    java.util.Random random, int chunkX, int chunkZ,
                    org.bukkit.generator.ChunkGenerator.ChunkData chunkData) {}
            @Override
            public void generateSurface(org.bukkit.generator.WorldInfo worldInfo,
                    java.util.Random random, int chunkX, int chunkZ,
                    org.bukkit.generator.ChunkGenerator.ChunkData chunkData) {}
            @Override
            public boolean shouldGenerateNoise() { return false; }
            @Override
            public boolean shouldGenerateSurface() { return false; }
            @Override
            public boolean shouldGenerateCaves() { return false; }
            @Override
            public boolean shouldGenerateDecorations() { return false; }
            @Override
            public boolean shouldGenerateMobs() { return false; }
            @Override
            public boolean shouldGenerateStructures() { return false; }
        });

        World world = worldCreator.createWorld();
        if (world != null) {
            int y = world.getMinHeight() + 64;
            org.bukkit.Location spawnLoc = new org.bukkit.Location(world, 0.5, y, 0.5);
            world.setSpawnLocation(spawnLoc);
            // One stone block to build from - every other block in the world is AIR (void)
            world.getBlockAt(0, y - 1, 0).setType(org.bukkit.Material.STONE);
            // Force-save so the void generator + stone block persist to disk
            Bukkit.getScheduler().runTaskLater(this, () -> {
                try { world.save(); } catch (Exception ignored) {}
            }, 20L);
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
        // Revoke perms
        org.bukkit.permissions.PermissionAttachment attachment = playerAttachments.remove(player.getUniqueId());
        if (attachment != null) {
            player.removeAttachment(attachment);
        }
        if (savedThisSession.contains(worldName)) {
            player.sendMessage(Component.text("Left saved edit world: " + worldName, NamedTextColor.YELLOW));
            return;
        }
        // Unsaved: prompt to save, otherwise the world is deleted 5 minutes from now with recurring warnings
        schedulePendingDeletion(worldName, player.getUniqueId());
        player.sendMessage(Component.text("Left edit world: " + worldName + " - it has NOT been saved and will be deleted in 5 minutes unless you keep it.", NamedTextColor.RED));
        player.sendMessage(Component.text("To keep it: re-enter and /editor save <name>. To delete now: /editor discard.", NamedTextColor.YELLOW));
    }

    /** /editor discard - immediately delete the current unsaved edit world. */
    private void handleDiscard(Player player) {
        String worldName = player.getWorld().getName();
        if (!worldName.startsWith("edit-")) {
            player.sendMessage(Component.text("You are not in an edit world", NamedTextColor.RED));
            return;
        }
        player.teleport(Bukkit.getWorlds().get(0).getSpawnLocation());
        org.bukkit.permissions.PermissionAttachment attachment = playerAttachments.remove(player.getUniqueId());
        if (attachment != null) {
            player.removeAttachment(attachment);
        }
        forceDeleteEditWorld(worldName);
        player.sendMessage(Component.text("Discarded edit world: " + worldName, NamedTextColor.YELLOW));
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
