package com.stufy.fragmc.icedspear.managers;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.extent.clipboard.Clipboard;
import com.sk89q.worldedit.extent.clipboard.io.ClipboardFormat;
import com.sk89q.worldedit.extent.clipboard.io.ClipboardFormats;
import com.sk89q.worldedit.extent.clipboard.io.ClipboardReader;
import com.sk89q.worldedit.function.operation.Operation;
import com.sk89q.worldedit.function.operation.Operations;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.session.ClipboardHolder;
import com.stufy.fragmc.icedspear.IcedSpear;
import org.bukkit.Location;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.*;
import java.net.URL;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.bukkit.util.BoundingBox;

public class SchematicManager {
    private final IcedSpear plugin;
    private final File schematicsFolder;
    private final Map<String, String> mapToSchematic;
    private JsonObject mapData;
    private boolean mapDataLoaded = false;

    public SchematicManager(IcedSpear plugin) {
        this.plugin = plugin;
        this.schematicsFolder = new File(plugin.getDataFolder(), "schematics");
        this.mapToSchematic = new HashMap<>();

        if (!schematicsFolder.exists()) {
            schematicsFolder.mkdirs();
        }

        // Load map data asynchronously to avoid blocking the main thread on enable
        loadMapDataAsync();
    }

    public void loadMapDataAsync() {
        loadMapDataAsync(null);
    }

    public void loadMapDataAsync(Consumer<Boolean> callback) {
        String jsonUrl = plugin.getConfig().getString("map-data-url", "");

        if (jsonUrl.isEmpty()) {
            plugin.getLogger().warning("No map-data-url configured!");
            mapDataLoaded = true;
            if (callback != null) callback.accept(false);
            return;
        }

        plugin.getLogger().info("Loading map data asynchronously from: " + jsonUrl);

        // Run the HTTP request asynchronously using Bukkit's async scheduler
        new BukkitRunnable() {
            @Override
            public void run() {
                try {
                    // Use CompletableFuture with timeout for the HTTP request
                    CompletableFuture<Boolean> future = CompletableFuture.supplyAsync(() -> {
                        try {
                            return fetchAndParseMapData(jsonUrl);
                        } catch (Exception e) {
                            plugin.getLogger().severe("Failed to load map data: " + e.getMessage());
                            e.printStackTrace();
                            return false;
                        }
                    });

                    // Wait with timeout (10 seconds for the HTTP request)
                    Boolean success = future.get(10, TimeUnit.SECONDS);

                    // Run callback on main thread
                    new BukkitRunnable() {
                        @Override
                        public void run() {
                            mapDataLoaded = true;
                            if (success) {
                                plugin.getLogger().info("Successfully loaded " + mapToSchematic.size() + " maps from external JSON");
                            }
                            if (callback != null) callback.accept(success);
                        }
                    }.runTask(plugin);

                } catch (java.util.concurrent.TimeoutException e) {
                    plugin.getLogger().severe("Timeout loading map data from " + jsonUrl + " (10s)");
                    new BukkitRunnable() {
                        @Override
                        public void run() {
                            mapDataLoaded = true;
                            if (callback != null) callback.accept(false);
                        }
                    }.runTask(plugin);
                } catch (Exception e) {
                    plugin.getLogger().severe("Failed to load map data: " + e.getMessage());
                    e.printStackTrace();
                    new BukkitRunnable() {
                        @Override
                        public void run() {
                            mapDataLoaded = true;
                            if (callback != null) callback.accept(false);
                        }
                    }.runTask(plugin);
                }
            }
        }.runTaskAsynchronously(plugin);
    }

    private boolean fetchAndParseMapData(String jsonUrl) throws Exception {
        URL url = new URL(jsonUrl);
        java.net.HttpURLConnection connection = (java.net.HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "IcedSpear/2.0");
        connection.setConnectTimeout(5000); // 5 second connect timeout
        connection.setReadTimeout(10000);   // 10 second read timeout
        connection.connect();

        int responseCode = connection.getResponseCode();
        plugin.getLogger().info("HTTP Response Code: " + responseCode);

        if (responseCode == 301 || responseCode == 302) {
            String newUrl = connection.getHeaderField("Location");
            plugin.getLogger().info("Redirected to: " + newUrl);
            connection = (java.net.HttpURLConnection) new URL(newUrl).openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(10000);
            connection.connect();
        }

        if (responseCode != 200) {
            plugin.getLogger().warning("Failed to fetch map data: HTTP " + responseCode);
            return false;
        }

        BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getInputStream()));
        StringBuilder json = new StringBuilder();
        String line;

        while ((line = reader.readLine()) != null) {
            json.append(line);
        }
        reader.close();

        String jsonString = json.toString();
        plugin.getLogger().info("Received JSON (first 200 chars): " +
                jsonString.substring(0, Math.min(200, jsonString.length())));

        // Check if response is HTML (error page)
        if (jsonString.trim().startsWith("<")) {
            plugin.getLogger().severe("URL returned HTML instead of JSON! Check if the URL is correct.");
            plugin.getLogger().severe("Response: " + jsonString.substring(0, Math.min(500, jsonString.length())));
            return false;
        }

        Gson gson = new Gson();
        mapData = gson.fromJson(jsonString, JsonObject.class);

        if (mapData == null) {
            plugin.getLogger().severe("Failed to parse JSON - mapData is null");
            return false;
        }

        // Parse map data - supports both legacy format (top-level keys with schematic) and new format (maps array with schematic_url)
        mapToSchematic.clear();
        // Handle new format: { "maps": [ {id, schematic_url, ...}, ... ] }
        if (mapData.has("maps") && mapData.get("maps").isJsonArray()) {
            var mapsArray = mapData.getAsJsonArray("maps");
            for (var element : mapsArray) {
                if (!element.isJsonObject()) continue;
                JsonObject mapInfo = element.getAsJsonObject();
                String mapName = null;
                String schematic = null;
                // New format uses id and schematic_url, legacy uses key and schematic
                if (mapInfo.has("id") && !mapInfo.get("id").isJsonNull()) {
                    mapName = mapInfo.get("id").getAsString();
                } else if (mapInfo.has("name") && !mapInfo.get("name").isJsonNull()) {
                    mapName = mapInfo.get("name").getAsString();
                }
                if (mapInfo.has("schematic_url") && !mapInfo.get("schematic_url").isJsonNull()) {
                    schematic = mapInfo.get("schematic_url").getAsString();
                } else if (mapInfo.has("schematic") && !mapInfo.get("schematic").isJsonNull()) {
                    schematic = mapInfo.get("schematic").getAsString();
                }
                if (mapName != null && schematic != null && !schematic.isEmpty()) {
                    mapToSchematic.put(mapName, schematic);
                    plugin.getLogger().info("Loaded map (new format): " + mapName + " -> " + schematic);
                }
            }
        }
        // Handle legacy format: { "tutorial": {schematic: "tutorial39", ...}, "unholygauntlet": {...} }
        for (String mapName : mapData.keySet()) {
            if (mapName.equals("maps")) continue; // already handled
            var element = mapData.get(mapName);
            if (!element.isJsonObject()) continue;
            JsonObject mapInfo = element.getAsJsonObject();
            // Skip if it's not a map object (e.g., has no schematic)
            String schematic = null;
            if (mapInfo.has("schematic") && !mapInfo.get("schematic").isJsonNull()) {
                schematic = mapInfo.get("schematic").getAsString();
            } else if (mapInfo.has("schematic_url") && !mapInfo.get("schematic_url").isJsonNull()) {
                schematic = mapInfo.get("schematic_url").getAsString();
            }
            if (schematic != null && !schematic.isEmpty() && !mapToSchematic.containsKey(mapName)) {
                mapToSchematic.put(mapName, schematic);
                plugin.getLogger().info("Loaded map (legacy format): " + mapName + " -> " + schematic);
            }
        }

        return true;
    }

    public boolean isMapDataLoaded() {
        return mapDataLoaded;
    }

    /**
     * Wait for map data to be loaded, with timeout.
     * @param timeoutSeconds maximum seconds to wait
     * @return true if loaded successfully, false if timeout or error
     */
    public boolean waitForMapData(int timeoutSeconds) {
        long startTime = System.currentTimeMillis();
        long timeoutMillis = timeoutSeconds * 1000L;

        while (!mapDataLoaded) {
            if (System.currentTimeMillis() - startTime > timeoutMillis) {
                return false;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    public boolean pasteSchematic(String schematicName, Location location) {
        // Handle URL schematics (new format: https://dl.dropboxusercontent.com/.../map.schem)
        File schematicFile = resolveSchematicFile(schematicName);

        if (!schematicFile.exists()) {
            plugin.getLogger().warning("Schematic file not found: " + schematicName);
            plugin.getLogger().warning("Searched in: " + schematicsFolder.getAbsolutePath());
            plugin.getLogger().warning("Looking for: " + schematicName + ".schem or " + schematicName + ".schematic");

            // List available schematics
            File[] files = schematicsFolder.listFiles();
            if (files != null && files.length > 0) {
                plugin.getLogger().warning("Available schematics:");
                for (File file : files) {
                    plugin.getLogger().warning("  - " + file.getName());
                }
            } else {
                plugin.getLogger().warning("Schematics folder is empty!");
            }

            return false;
        }

        plugin.getLogger().info("Found schematic file: " + schematicFile.getName());

        try {
            ClipboardFormat format = ClipboardFormats.findByFile(schematicFile);

            if (format == null) {
                plugin.getLogger().warning("Unknown schematic format: " + schematicName);
                return false;
            }

            plugin.getLogger().info("Using format: " + format.getName());

            try (ClipboardReader reader = format.getReader(new FileInputStream(schematicFile))) {
                Clipboard clipboard = reader.read();

                // Get dimensions using the region
                BlockVector3 min = clipboard.getMinimumPoint();
                BlockVector3 max = clipboard.getMaximumPoint();
                int width = max.x() - min.x() + 1;
                int height = max.y() - min.y() + 1;
                int length = max.z() - min.z() + 1;

                plugin.getLogger().info("Clipboard loaded, dimensions: " +
                        width + "x" + height + "x" + length);

                com.sk89q.worldedit.world.World weWorld = BukkitAdapter.adapt(location.getWorld());

                try (EditSession editSession = WorldEdit.getInstance().newEditSession(weWorld)) {
                    editSession.setFastMode(false); // Disable fast mode to ensure proper pasting

                    Operation operation = new ClipboardHolder(clipboard)
                            .createPaste(editSession)
                            .to(BlockVector3.at(location.getX(), location.getY(), location.getZ()))
                            .ignoreAirBlocks(false)
                            .copyEntities(true) // Copy entities from schematic
                            .copyBiomes(false) // Don't copy biomes (can cause issues)
                            .build();

                    Operations.complete(operation);

                    plugin.getLogger().info("Schematic pasted successfully at " +
                            location.getBlockX() + ", " + location.getBlockY() + ", " + location.getBlockZ());
                }

                // Give the world a moment to process the paste
                Thread.sleep(100);

                return true;
            }

        } catch (Exception e) {
            plugin.getLogger().severe("Failed to paste schematic: " + e.getMessage());
            e.printStackTrace();
            return false;
        }
    }

    public org.bukkit.util.BoundingBox getSchematicBounds(String schematicName, Location pasteLocation) {
        File schematicFile = resolveSchematicFile(schematicName);

        if (!schematicFile.exists()) {
            return null;
        }

        ClipboardFormat format = ClipboardFormats.findByFile(schematicFile);
        if (format == null) {
            return null;
        }

        try (ClipboardReader reader = format.getReader(new FileInputStream(schematicFile))) {
            Clipboard clipboard = reader.read();

            BlockVector3 origin = clipboard.getOrigin();
            com.sk89q.worldedit.regions.Region region = clipboard.getRegion();
            BlockVector3 min = region.getMinimumPoint();
            BlockVector3 max = region.getMaximumPoint();

            BlockVector3 offset = BlockVector3.at(pasteLocation.getX(), pasteLocation.getY(), pasteLocation.getZ())
                    .subtract(origin);
            BlockVector3 pastedMin = min.add(offset);
            BlockVector3 pastedMax = max.add(offset);

            return new org.bukkit.util.BoundingBox(pastedMin.x(), pastedMin.y(), pastedMin.z(), pastedMax.x(),
                    pastedMax.y(), pastedMax.z());
        } catch (Exception e) {
            plugin.getLogger().severe("Failed to get schematic bounds: " + e.getMessage());
            e.printStackTrace();
            return null;
        }
    }

    public boolean removeSchematic(String schematicName) {
        File schematicFile = new File(schematicsFolder, schematicName + ".schem");

        if (!schematicFile.exists()) {
            schematicFile = new File(schematicsFolder, schematicName + ".schematic");
        }

        if (!schematicFile.exists()) {
            plugin.getLogger().warning("Schematic file not found: " + schematicName);
            return false;
        }

        boolean deleted = schematicFile.delete();

        if (deleted) {
            plugin.getLogger().info("Deleted schematic: " + schematicName);
        } else {
            plugin.getLogger().warning("Failed to delete schematic: " + schematicName);
        }

        return deleted;
    }

    public boolean importSchematic(String worldEditName, String targetName) {
        // Try FAWE location first
        File weFolder = new File(plugin.getDataFolder().getParentFile(), "FastAsyncWorldEdit/schematics");
        File sourceFile = new File(weFolder, worldEditName + ".schem");

        if (!sourceFile.exists()) {
            sourceFile = new File(weFolder, worldEditName + ".schematic");
        }

        // Fallback to WorldEdit location if not found
        if (!sourceFile.exists()) {
            weFolder = new File(plugin.getServer().getWorldContainer(), "plugins/WorldEdit/schematics");
            sourceFile = new File(weFolder, worldEditName + ".schem");

            if (!sourceFile.exists()) {
                sourceFile = new File(weFolder, worldEditName + ".schematic");
            }
        }

        if (!sourceFile.exists()) {
            plugin.getLogger().warning("Schematic not found in FAWE or WorldEdit folders: " + worldEditName);
            plugin.getLogger()
                    .warning("Checked: plugins/FastAsyncWorldEdit/schematics/ and plugins/WorldEdit/schematics/");
            return false;
        }

        File targetFile = new File(schematicsFolder,
                targetName + sourceFile.getName().substring(worldEditName.length()));

        try {
            Files.copy(sourceFile.toPath(), targetFile.toPath());
            return true;
        } catch (IOException e) {
            plugin.getLogger().severe("Failed to import schematic: " + e.getMessage());
            return false;
        }
    }

    private File resolveSchematicFile(String schematicName) {
        // If it's a URL (new format), check cache first, download async if needed (non-blocking check)
        if (schematicName.startsWith("http://") || schematicName.startsWith("https://")) {
            String url = schematicName;
            if (url.contains("dropbox.com") && url.contains("dl=0")) {
                url = url.replace("dl=0", "dl=1");
            }
            String safeName = schematicName.replaceAll("[^a-zA-Z0-9]", "_");
            String fileName = safeName.substring(0, Math.min(50, safeName.length())) + ".schem";
            for (Map.Entry<String, String> entry : mapToSchematic.entrySet()) {
                if (entry.getValue().equals(schematicName)) {
                    fileName = entry.getKey() + ".schem";
                    break;
                }
            }
            File cachedFile = new File(schematicsFolder, fileName);
            File cacheFile = new File(new File(plugin.getDataFolder().getParentFile().getParentFile(), "cache/maps"), fileName);
            // Check cache first (12h as per plan, larger maps shorter)
            long cacheTtl = 12 * 60 * 60 * 1000L;
            // Larger maps (>50MB) shorter cache as per user request
            if (cachedFile.exists() && cachedFile.length() > 50 * 1024 * 1024) cacheTtl = 4 * 60 * 60 * 1000L;
            if (cacheFile.exists() && System.currentTimeMillis() - cacheFile.lastModified() < cacheTtl) {
                return cacheFile;
            }
            if (cachedFile.exists() && cachedFile.length() > 0) {
                return cachedFile;
            }
            // Not in cache - return cachedFile path and let caller handle async download if needed
            // For now, do sync download but with timeout to avoid blocking main thread too long
            // In MapManager, this is called from async context where possible
            try {
                plugin.getLogger().info("Downloading schematic from URL: " + url);
                URL downloadUrl = new URL(url);
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) downloadUrl.openConnection();
                conn.setRequestProperty("User-Agent", "IcedSpear/2.0");
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(30000);
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(cachedFile)) {
                    byte[] buffer = new byte[8192];
                    int bytesRead;
                    while ((bytesRead = in.read(buffer)) != -1) {
                        out.write(buffer, 0, bytesRead);
                    }
                }
                plugin.getLogger().info("Downloaded schematic to: " + cachedFile.getAbsolutePath());
                return cachedFile;
            } catch (Exception e) {
                plugin.getLogger().warning("Failed to download schematic URL: " + schematicName + " - " + e.getMessage());
            }
        }
        File file = new File(schematicsFolder, schematicName + ".schem");
        if (!file.exists()) {
            file = new File(schematicsFolder, schematicName + ".schematic");
        }
        return file;
    }

    public void downloadSchematicAsync(String schematicName, java.util.function.Consumer<File> callback) {
        org.bukkit.Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            File file = resolveSchematicFile(schematicName);
            org.bukkit.Bukkit.getScheduler().runTask(plugin, () -> callback.accept(file));
        });
    }

    public String getSchematicForMap(String mapName) {
        return mapToSchematic.get(mapName);
    }

    public JsonObject getMapData() {
        return mapData;
    }

    public Map<String, String> getAllMaps() {
        return new HashMap<>(mapToSchematic);
    }
}