package clre20.mCPackHub;

import clre20.mCPackHub.api.PackHubService;
import clre20.mCPackHub.command.PackHubCommand;
import clre20.mCPackHub.config.Messages;
import clre20.mCPackHub.config.PluginConfig;
import clre20.mCPackHub.pack.PackHub;
import clre20.mCPackHub.update.UpdateChecker;
import clre20.mCPackHub.update.UpdateNotifier;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

public final class MCPackHub extends JavaPlugin {

    private PluginConfig config;
    private Messages messages;
    private PackHub hub;
    private UpdateChecker updates;
    private UpdateNotifier updateNotifier;

    @Override
    public void onEnable() {
        config = new PluginConfig(this);
        messages = new Messages(this);
        loadFiles();

        hub = new PackHub(this);
        updates = new UpdateChecker(getPluginMeta().getVersion());
        updateNotifier = new UpdateNotifier(this);

        // 先註冊服務，之後啟用的插件就能提交材質包
        getServer().getServicesManager().register(PackHubService.class, hub, this, ServicePriority.Normal);
        getServer().getPluginManager().registerEvents(hub, this);
        getServer().getPluginManager().registerEvents(hub.players(), this);
        getServer().getPluginManager().registerEvents(updateNotifier, this);

        PluginCommand command = getCommand("mcpackhub");
        if (command != null) {
            PackHubCommand executor = new PackHubCommand(this);
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }

        hub.start();
        if (getServer().getPluginManager().isPluginEnabled("HttpHub") && clre20.httpHub.api.HttpHubAPI.isAvailable()) {
            if (config.updateCheckOnStartup()) {
                clre20.httpHub.api.HttpHubAPI.registerUpdateCheck(this, UpdateChecker.REPO,
                        getPluginMeta().getVersion(), UpdateNotifier.PERMISSION, null);
            }
        } else {
            updateNotifier.checkOnStartup();
        }
    }

    @Override
    public void onDisable() {
        getServer().getServicesManager().unregisterAll(this);
        if (hub != null) {
            hub.shutdown();
        }
        if (updates != null) {
            updates.shutdown();
        }
        Bukkit.getScheduler().cancelTasks(this);
    }

    /** 讀取（並自動補齊）config.yml 與 messages.yml。 */
    public void loadFiles() {
        config.load();
        messages.load();
        if (config.lastFilled() > 0) {
            getLogger().info(messages.console("config-filled", "count", config.lastFilled()));
        }
        if (messages.lastFilled() > 0) {
            getLogger().info(messages.console("messages-filled", "count", messages.lastFilled()));
        }
    }

    public PluginConfig config() {
        return config;
    }

    public Messages messages() {
        return messages;
    }

    public PackHub hub() {
        return hub;
    }

    public UpdateChecker updates() {
        return updates;
    }

    public UpdateNotifier updateNotifier() {
        return updateNotifier;
    }
}
