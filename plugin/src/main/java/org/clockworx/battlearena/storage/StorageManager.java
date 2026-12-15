package org.clockworx.battlearena.storage;

import org.clockworx.battlearena.BattleArena;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Manages storage provider lifecycle and operations.
 * 
 * The StorageManager is responsible for:
 * - Selecting and initializing the appropriate storage provider based on config
 * - Providing a unified interface for storage operations
 * - Handling provider switching and data migration
 * - Managing async operation scheduling
 * 
 * Usage:
 * <pre>
 * StorageManager storage = new StorageManager(plugin);
 * storage.initialize().join(); // Wait for init during onEnable
 * 
 * // Save player data
 * storage.savePlayerData(playerSave);
 * 
 * // Load player data
 * PlayerSave save = storage.loadPlayerData(uuid).join().orElse(null);
 * </pre>
 * <p>
 * {@link #initialize()} is joined on the main thread from {@code onEnable}.
 * The active provider has to finish that future without the Bukkit scheduler.
 * See {@link StorageProvider#initialize()}.
 */
public class StorageManager {
    
    private final BattleArena plugin;
    private StorageProvider activeProvider;
    private StorageType activeType;
    
    /**
     * Enumeration of available storage types.
     */
    public enum StorageType {
        /** YAML file-based storage */
        FLATFILE("flatfile"),
        /** SQLite embedded database */
        SQLITE("sqlite"),
        /** MySQL/MariaDB network database */
        MYSQL("mysql");
        
        private final String id;
        
        StorageType(String id) {
            this.id = id;
        }
        
        public String getId() {
            return id;
        }
        
        public static StorageType fromId(String id) {
            if (id == null) return FLATFILE; // Default
            for (StorageType type : values()) {
                if (type.id.equalsIgnoreCase(id)) {
                    return type;
                }
            }
            return FLATFILE; // Default fallback
        }
    }
    
    /**
     * Creates a new StorageManager.
     * 
     * @param plugin The plugin instance
     */
    public StorageManager(BattleArena plugin) {
        this.plugin = plugin;
    }
    
    /**
     * Initializes the storage manager with the configured provider.
     * Reads the storage type from config and initializes the appropriate provider.
     * 
     * @return CompletableFuture that completes when initialization is done
     */
    public CompletableFuture<Void> initialize() {
        // Read storage type from config (default to flatfile)
        String typeId = plugin.getConfig().getString("storage.type", "flatfile");
        this.activeType = StorageType.fromId(typeId);
        
        plugin.info("Initializing storage provider: " + activeType.name());
        
        // Create the appropriate provider
        this.activeProvider = createProvider(activeType);
        
        // Initialize the provider
        return activeProvider.initialize()
            .thenRun(() -> {
                plugin.info("Storage provider initialized: " + activeProvider.getName());
            })
            .exceptionally(ex -> {
                plugin.error("Failed to initialize storage provider: " + ex.getMessage(), ex);
                throw new StorageException("Storage initialization failed", ex);
            });
    }
    
    /**
     * Shuts down the storage manager and active provider.
     * 
     * @return CompletableFuture that completes when shutdown is done
     */
    public CompletableFuture<Void> shutdown() {
        if (activeProvider != null) {
            plugin.info("Shutting down storage provider: " + activeProvider.getName());
            return activeProvider.shutdown()
                .thenRun(() -> {
                    plugin.info("Storage provider shut down successfully");
                })
                .exceptionally(ex -> {
                    plugin.warn("Error during storage shutdown: " + ex.getMessage());
                    return null;
                });
        }
        return CompletableFuture.completedFuture(null);
    }
    
    /**
     * Creates a storage provider of the specified type.
     * 
     * @param type The storage type
     * @return The created provider
     */
    private StorageProvider createProvider(StorageType type) {
        switch (type) {
            case FLATFILE:
                return new FlatFileStorageProvider(plugin);
            case SQLITE:
            case MYSQL:
                return new HibernateStorageProvider(plugin, type);
            default:
                throw new IllegalArgumentException("Unknown storage type: " + type);
        }
    }
    
    /**
     * Gets the active storage provider.
     * 
     * @return The active provider
     * @throws IllegalStateException if no provider is initialized
     */
    public StorageProvider getProvider() {
        if (activeProvider == null) {
            throw new IllegalStateException("Storage provider not initialized");
        }
        return activeProvider;
    }
    
    /**
     * Gets the active storage type.
     * 
     * @return The active type
     */
    public StorageType getActiveType() {
        return activeType;
    }
    
    /**
     * Checks if the storage is available and ready.
     * 
     * @return true if ready for operations
     */
    public boolean isAvailable() {
        return activeProvider != null && activeProvider.isAvailable();
    }
    
    // ==================== Delegated Operations ====================
    // These methods delegate to the active provider for convenience
    
    /**
     * Saves player data to storage.
     * 
     * @param playerSave The PlayerSave object
     * @return CompletableFuture that completes when saved
     */
    public CompletableFuture<Void> savePlayerData(org.clockworx.battlearena.storage.PlayerSave playerSave) {
        return getProvider().savePlayerData(playerSave);
    }
    
    /**
     * Loads player data by UUID.
     * 
     * @param uuid The player UUID
     * @return CompletableFuture with Optional PlayerSave if found
     */
    public CompletableFuture<java.util.Optional<org.clockworx.battlearena.storage.PlayerSave>> loadPlayerData(UUID uuid) {
        return getProvider().loadPlayerData(uuid);
    }
    
    /**
     * Deletes player data.
     * 
     * @param uuid The player UUID
     * @return CompletableFuture with true if deleted
     */
    public CompletableFuture<Boolean> deletePlayerData(UUID uuid) {
        return getProvider().deletePlayerData(uuid);
    }
    
    /**
     * Checks if player data exists.
     * 
     * @param uuid The player UUID
     * @return CompletableFuture with true if exists
     */
    public CompletableFuture<Boolean> playerDataExists(UUID uuid) {
        return getProvider().playerDataExists(uuid);
    }
    
    /**
     * Loads all player data.
     * 
     * @return CompletableFuture with list of all PlayerSave objects
     */
    public CompletableFuture<List<org.clockworx.battlearena.storage.PlayerSave>> loadAllPlayerData() {
        return getProvider().loadAllPlayerData();
    }
    
    // ==================== Migration Operations ====================
    
    /**
     * Migrates data from one storage provider to another.
     * 
     * @param fromType Source storage type
     * @param toType Target storage type
     * @return CompletableFuture with the count of migrated players
     */
    @SuppressWarnings("unchecked")
    public CompletableFuture<Integer> migrateData(StorageType fromType, StorageType toType) {
        if (fromType == toType) {
            return CompletableFuture.completedFuture(0);
        }
        
        plugin.info("Starting migration from " + fromType + " to " + toType);
        
        StorageProvider source = createProvider(fromType);
        StorageProvider target = createProvider(toType);
        
        return source.initialize()
            .thenCompose(v -> target.initialize())
            .thenCompose(v -> source.loadAllPlayerData())
            .thenCompose(playerSaves -> {
                plugin.info("Exporting " + playerSaves.size() + " player saves for migration");
                CompletableFuture<?>[] saves = new CompletableFuture[playerSaves.size()];
                int i = 0;
                for (org.clockworx.battlearena.storage.PlayerSave save : playerSaves) {
                    saves[i++] = target.savePlayerData(save);
                }
                int count = playerSaves.size();
                // The count is the list just loaded. Do not load again and join()
                // that future from this callback: the callback runs on the storage
                // pool, and joining another task on that same small pool deadlocks.
                return CompletableFuture.allOf(saves).thenApply(ignored -> count);
            })
            .thenCompose(count -> source.shutdown()
                .thenCompose(v2 -> target.shutdown())
                .thenApply(v2 -> count))
            .handle((count, error) -> finishMigration(source, target, count, error))
            .thenCompose(future -> future);
    }

    /**
     * Returns the migrated player count, or closes both providers and then
     * fails with the original migration error. Shutdown is part of the
     * returned future, so a caller waiting on migration cannot retry while
     * the failed attempt still holds the database.
     *
     * @param source the provider data was read from
     * @param target the provider data was written to
     * @param count  the number of players copied, when the copy succeeded
     * @param error  the stage failure, or null when the copy and close succeeded
     * @return the count, or a future that fails after both providers have closed
     */
    private CompletableFuture<Integer> finishMigration(StorageProvider source, StorageProvider target,
                                                       Integer count, Throwable error) {
        if (error == null) {
            return CompletableFuture.completedFuture(count);
        }
        plugin.error("Migration failed: " + error.getMessage(), error);
        Throwable migrationError = unwrapCompletion(error);
        return shutdownProvider(source)
                .thenCompose(ignored -> shutdownProvider(target))
                .thenCompose(ignored -> CompletableFuture.failedFuture(
                        new StorageException("Migration failed", migrationError)));
    }

    /**
     * Shuts a migration provider down and keeps the migration future moving
     * if that close fails. The provider's own future still completes only
     * after its workers have drained.
     *
     * @param provider the source or target opened for this migration
     * @return a future that completes when shutdown has finished or failed
     */
    private CompletableFuture<Void> shutdownProvider(StorageProvider provider) {
        return provider.shutdown().exceptionally(error -> {
            plugin.warn("Storage shutdown during migration reported: " + error.getMessage());
            return null;
        });
    }

    /**
     * Drops {@link CompletionException} wrappers so the migration error stored
     * as the cause is the failure from initialize, load, or save.
     *
     * @param error the throwable from a completed migration stage
     * @return the innermost cause that is not a completion wrapper
     */
    private static Throwable unwrapCompletion(Throwable error) {
        Throwable current = error;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
