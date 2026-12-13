package me.usainsrht.ujobs;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.LifecycleEventManager;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import lombok.Getter;
import me.usainsrht.ujobs.commands.MainCommand;
import me.usainsrht.ujobs.listeners.AsyncPlayerPreLoginListener;
import me.usainsrht.ujobs.listeners.InventoryListener;
import me.usainsrht.ujobs.listeners.JoinListener;
import me.usainsrht.ujobs.listeners.QuitListener;
import me.usainsrht.ujobs.listeners.SaveListener;
import me.usainsrht.ujobs.listeners.job_actions.*;
import me.usainsrht.ujobs.listeners.job_actions.timber.UTimberListener;
import me.usainsrht.ujobs.managers.*;
import me.usainsrht.ujobs.models.BuiltInActions;
import me.usainsrht.ujobs.placeholders.JobPlaceholders;
import me.usainsrht.ujobs.storage.DatabaseStorage;
import me.usainsrht.ujobs.storage.PDCStorage;
import me.usainsrht.ujobs.storage.Storage;
import me.usainsrht.ujobs.yaml.YamlCommand;
import me.usainsrht.ujobs.yaml.YamlMessage;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.milkbowl.vault.economy.Economy;
import org.bstats.bukkit.Metrics;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import space.arim.morepaperlib.MorePaperLib;

import java.time.Duration;
import java.util.Locale;
import java.util.logging.Level;

@Getter
public final class UJobsPlugin extends JavaPlugin {

    public static volatile UJobsPlugin instance;
    private MiniMessage miniMessage;
    private Economy economy;
    private Storage storage;
    private MorePaperLib morePaperLib;
    private me.usainsrht.ujobs.api.UJobsAPI api;

    // Managers
    private ConfigManager configManager;
    private JobManager jobManager;
    private LeaderboardManager leaderboardManager;
    private DisplayNameManager displayNameManager;
    private JobGUIManager guiManager;
    private BossBarManager bossBarManager;
    private NPCManager npcManager;
    private final java.util.Set<me.usainsrht.ujobs.models.Action> registeredActionListeners = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Dedicated pool for blocking work (database loads, leaderboard validation). Never the common ForkJoinPool. */
    private volatile java.util.concurrent.ExecutorService asyncExecutor;

    public static UJobsPlugin getInstance() {
        return instance;
    }

    @Override
    public void onEnable() {
        instance = this;

        // Initialize Adventure API
        this.miniMessage = MiniMessage.miniMessage();
        this.morePaperLib = new MorePaperLib(this);
        this.asyncExecutor = createAsyncExecutor();

        saveDefaultConfig();

        setupEconomy();

        initializeStorage();

        initializeManagers();

        this.api = new me.usainsrht.ujobs.api.UJobsAPIImpl(this);

        registerEventsAndCommands();

        // Start leaderboard calculation timer
        //currently disabled
        //startLeaderboardTimer();

        registerPlaceholders();

        int pluginId = 30282;
        Metrics metrics = new Metrics(this, pluginId);

        getLogger().info("UJobs has been enabled successfully!");
    }

    @Override
    public void onDisable() {

        // Let in-flight loads/validation finish first so everything they cached gets saved below
        if (asyncExecutor != null) {
            asyncExecutor.shutdown();
            try {
                if (!asyncExecutor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    asyncExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                asyncExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        // Save all data
        if (storage != null) {
            if (storage instanceof PDCStorage pdcStorage) {
                pdcStorage.saveNowAll();
            }
            storage.close();
        }

        if (leaderboardManager != null) {
            leaderboardManager.save(); //saves to cache (async task submitted)
            leaderboardManager.shutdown(); //waits for async tasks to finish and shuts down
        }

        // Cancel all boss bars
        if (bossBarManager != null) {
            bossBarManager.removeAllBossBars();
        }

        getLogger().info("UJobs has been disabled!");
    }

    private java.util.concurrent.ExecutorService createAsyncExecutor() {
        int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        java.util.concurrent.atomic.AtomicInteger counter = new java.util.concurrent.atomic.AtomicInteger();
        return java.util.concurrent.Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "UJobs-Async-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    private void initializeManagers() {
        try {
            this.configManager = new ConfigManager(this);
            this.jobManager = new JobManager(this);
            this.leaderboardManager = new LeaderboardManager(this);
            this.displayNameManager = new DisplayNameManager(this);
            this.bossBarManager = new BossBarManager(this);
            this.guiManager = new JobGUIManager(this);
            this.npcManager = new NPCManager(this);

            // Load configurations
            configManager.loadConfigs();
            jobManager.loadJobs();
            leaderboardManager.load(configManager.getLeaderboardConfig());
            leaderboardManager.validateAndFixLeaderboard();
            displayNameManager.reload();

            getLogger().info("All managers initialized successfully!");
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "Failed to initialize managers", e);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    private void registerEventsAndCommands() {
        // Register event listeners
        getServer().getPluginManager().registerEvents(new InventoryListener(), this);
        getServer().getPluginManager().registerEvents(new AsyncPlayerPreLoginListener(this), this);
        getServer().getPluginManager().registerEvents(new JoinListener(this), this);
        getServer().getPluginManager().registerEvents(new QuitListener(this), this);
        getServer().getPluginManager().registerEvents(new SaveListener(this), this);
        getServer().getPluginManager().registerEvents(new me.usainsrht.ujobs.listeners.AddonListener(this), this);

        // Register job listeners dynamically
        for (me.usainsrht.ujobs.models.Action action : jobManager.getActionJobMap().keySet()) {
            ensureActionListener(action);
        }

        LifecycleEventManager<Plugin> manager = this.getLifecycleManager();
        manager.registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            final Commands commands = event.registrar();
            YamlCommand mainCommand = YamlCommand.builder()
                    .name(getConfig().getString("command.name", "ujobs"))
                    .description(getConfig().getString("command.description", "UJobs main command"))
                    .aliases(getConfig().getStringList("command.aliases"))
                    .permission(getConfig().getString("command.permission"))
                    .permissionMessage(new YamlMessage(getConfig().get("command.permission_message")))
                    .build();
            commands.register(getPluginMeta(), MainCommand.create(this, mainCommand), mainCommand.getDescription(), mainCommand.getAliases());
        });
    }

    public void ensureActionListener(me.usainsrht.ujobs.models.Action action) {
        if (action == null || registeredActionListeners.contains(action)) {
            return;
        }

        if (action == BuiltInActions.Material.BREAK) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new BreakListener(jobManager), this);
            if (getServer().getPluginManager().isPluginEnabled("UTimber")) {
                getServer().getPluginManager().registerEvents(new UTimberListener(jobManager), this);
            }
        } else if (action == BuiltInActions.Material.PLACE) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new PlaceListener(jobManager), this);
        } else if (action == BuiltInActions.Entity.TAME) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new TameListener(jobManager), this);
        } else if (action == BuiltInActions.Entity.BREED) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new BreedListener(jobManager), this);
        } else if (action == BuiltInActions.Entity.KILL) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new KillListener(jobManager), this);
        } else if (action == BuiltInActions.Special.ENCHANT) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new EnchantListener(jobManager), this);
        } else if (action == BuiltInActions.Material.FISH) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new FishListener(jobManager), this);
        } else if (action == BuiltInActions.Special.RAID) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new RaidListener(jobManager), this);
        } else if (action == BuiltInActions.Special.GENERATE_LOOT) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new LootGenerateListener(jobManager), this);
        } else if (action == BuiltInActions.Material.TRADE) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new TradeListener(jobManager), this);
        } else if (action == BuiltInActions.Material.ANVIL_MERGE) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new AnvilMergeListener(jobManager), this);
        } else if (action == BuiltInActions.Material.CRAFT) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new CraftListener(jobManager), this);
        } else if (action == BuiltInActions.Material.HARVEST) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new HarvestListener(jobManager), this);
        } else if (action == BuiltInActions.Material.SMELT) {
            registeredActionListeners.add(action);
            getServer().getPluginManager().registerEvents(new SmeltListener(jobManager), this);
        }
    }

    private void setupEconomy() {
        if (getServer().getPluginManager().getPlugin("Vault") != null) {
            RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
            if (rsp == null) {
                return;
            }
            economy = rsp.getProvider();
        }
    }

    private void initializeStorage() {
        String storageType = getConfig().getString("storage.type", "pdc").toLowerCase(Locale.ROOT);

        try {
            switch (storageType) {
                case "sqlite", "mysql", "postgresql" -> {
                    if (!hasDatabaseLibraries()) {
                        getLogger().severe("Database libraries are missing from classpath. Falling back to pdc storage.");
                        getLogger().severe("Expected classes: com.zaxxer.hikari.HikariConfig and selected JDBC driver.");
                        this.storage = new PDCStorage(this);
                        return;
                    }
                    this.storage = new DatabaseStorage(this, storageType);
                    getLogger().info("Using " + storageType + " storage backend.");
                }
                case "pdc" -> {
                    this.storage = new PDCStorage(this);
                    getLogger().info("Using pdc storage backend.");
                }
                default -> {
                    getLogger().warning("Unknown storage type '" + storageType + "'. Falling back to pdc.");
                    this.storage = new PDCStorage(this);
                }
            }
        } catch (Throwable e) {
            getLogger().log(Level.SEVERE, "Failed to initialize storage backend '" + storageType + "', falling back to pdc", e);
            this.storage = new PDCStorage(this);
        }
    }

    private boolean hasDatabaseLibraries() {
        return hasClass("com.zaxxer.hikari.HikariConfig")
                && (hasClass("org.sqlite.JDBC") || hasClass("com.mysql.cj.jdbc.Driver") || hasClass("org.postgresql.Driver"));
    }

    private boolean hasClass(String className) {
        try {
            Class.forName(className, false, getClassLoader());
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        }
    }

    private void registerPlaceholders() {
        if (getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            new JobPlaceholders(this).register();
        }
        if (getServer().getPluginManager().isPluginEnabled("MiniPlaceholders")) {
            me.usainsrht.ujobs.hooks.MiniPlaceholdersExpansion.register(this);
        }
        displayNameManager.preloadLeaderboards();
    }

    private void startLeaderboardTimer() {
        morePaperLib.scheduling().asyncScheduler().runAtFixedRate(
                () -> {
                    //leaderboardManager.calculateLeaderboard();
                },
                Duration.ofMinutes(2),
                Duration.ofHours(1)
        );
    }


}
