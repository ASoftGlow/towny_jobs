package dev.asoftglow.townyjobs;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

import com.gamingmesh.jobs.Jobs;
import com.gamingmesh.jobs.api.JobsJoinEvent;
import com.gamingmesh.jobs.api.JobsLeaveEvent;
import com.gamingmesh.jobs.container.CurrencyType;
import com.gamingmesh.jobs.container.Job;
import com.gamingmesh.jobs.container.JobProgression;
import com.gamingmesh.jobs.container.JobsPlayer;
import com.palmergames.adventure.key.Key;
import com.palmergames.adventure.sound.Sound;
import com.palmergames.adventure.text.Component;
import com.palmergames.adventure.text.format.NamedTextColor;
import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.event.TownAddResidentEvent;
import com.palmergames.bukkit.towny.event.TownRemoveResidentEvent;
import com.palmergames.bukkit.towny.event.statusscreen.TownStatusScreenEvent;
import com.palmergames.bukkit.towny.object.Resident;
import com.palmergames.bukkit.towny.object.Town;

import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.NodeType;

public class TownyJobs extends JavaPlugin implements Listener {
    final NamedTextColor[] JOB_COLORS = new NamedTextColor[] { NamedTextColor.WHITE, NamedTextColor.DARK_AQUA,
            NamedTextColor.DARK_GREEN, NamedTextColor.RED,
            NamedTextColor.YELLOW, NamedTextColor.LIGHT_PURPLE, NamedTextColor.AQUA };
    final String MAGIC_PERMS_SUFFIX = "777";

    final Sound MONO_JOB_SOUND = Sound.sound(Key.key("entity.villager.yes"), Sound.Source.VOICE, 1f, 1f);
    final Sound MIXED_JOB_SOUND = Sound.sound(Key.key("entity.villager.no"), Sound.Source.VOICE, 1f, 1f);

    final Map<Town, Component> cache_job_report = new HashMap<>();
    final Map<Town, Job> cache_mono_job = new HashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (getConfig().getBoolean("auto-clean", true))
            clean();

        getCommand("TownyJobs:clean").setExecutor(this);

        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("Ready.");
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        switch (cmd.getName()) {
            case "clean":
                clean();
                sender.sendMessage("TownyJobs cleaned successfully.");
                break;

            default:
                break;
        }
        return true;
    }

    public CompletableFuture<Void> clean() {
        reloadConfig();
        cache_job_report.clear();
        cache_mono_job.clear();

        // reset all
        final OfflinePlayer[] players = Bukkit.getOfflinePlayers();
        @SuppressWarnings("unchecked")
        CompletableFuture<Void>[] futures = new CompletableFuture[players.length];
        for (int i = 0; i < futures.length; i++) {
            futures[i] = resetPlayerBoost(players[i].getUniqueId());
        }

        // refresh cache
        return CompletableFuture.allOf(futures)
                .thenCompose(_t -> CompletableFuture.allOf(TownyAPI.getInstance().getTowns().stream()//
                        .map(town -> {
                            final Job mono = getTownMonoJob(town);
                            cachedTownMonoJob(town, mono);
                            if (mono == null)
                                return null;

                            return addTownBoost(town);
                        })//
                        .toArray(CompletableFuture[]::new)).thenRun(() -> getLogger().info("Cleaned.")));
    }

    @EventHandler
    public void onJobJoin(JobsJoinEvent event) {
        final Town town = getTown(event.getPlayer());
        if (town == null)
            return;
        invalidateReportCache(town);
        Job mono = getTownMonoJob(town, TownyAPI.getInstance().getResident(event.getPlayer().getPlayer()),
                event.getJob());
        if (mono != null) {
            cachedTownMonoJob(town, mono);
            addTownBoost(town);
            town.sendMessage(Component.text("Since everyone has the %s job, %s has become %f.2 more productive!"
                    .formatted(mono.getName(), town.getName(),
                            getConfig().getDouble("boosts.mono." + CurrencyType.MONEY.getName(), 0)),
                    NamedTextColor.WHITE));
            town.playSound(MONO_JOB_SOUND);
        }
    }

    @EventHandler
    public void onJobLeave(JobsLeaveEvent event) {
        JobProgression progress = event.getPlayer().getJobProgression(event.getJob());
        progress.setExperience(0);
        progress.setLevel(0);

        final Town town = getTown(event.getPlayer());
        if (town == null)
            return;
        Job cached_mono = getCachedTownMonoJob(town);
        invalidateReportCache(town);

        if (cached_mono != null) {
            cachedTownMonoJob(town, null);
            resetTownBoost(town);
            town.sendMessage(Component.text(
                    "Since %s left the %s job, %s has become mixed and less productive!".formatted(
                            event.getPlayer().getPlayer().getName(), event.getJob().getName(), town.getName()),
                    NamedTextColor.WHITE));
            town.playSound(MIXED_JOB_SOUND);
        }
    }

    @EventHandler
    public void onJoinTown(TownAddResidentEvent event) {
        final Town town = event.getTown();
        Job cached_mono = getCachedTownMonoJob(town);
        invalidateReportCache(town);
        if (cached_mono != getJob(event.getResident().getUUID())) {
            if (cached_mono == null) {
                Job mono = getTownMonoJob(town);
                if (mono != null) {
                    cachedTownMonoJob(town, mono);
                    addTownBoost(town);
                    town.sendMessage(Component.text("Since everyone has the %s job, %s has become more productive!"
                            .formatted(mono.getName(), town.getName()), NamedTextColor.WHITE));
                    town.playSound(MONO_JOB_SOUND);
                }
            } else // no job and has mono
            {
                cachedTownMonoJob(town, null);
                resetTownBoost(town);
                town.sendMessage(Component.text(
                        "Since %s joined the town with the %s job, %s has become mixed and less productive!".formatted(
                                event.getResident().getPlayer().getName(),
                                getJob(event.getResident().getUUID()).getName(), town.getName()),
                        NamedTextColor.WHITE));
                town.playSound(MIXED_JOB_SOUND);
            }
        }
    }

    @EventHandler
    public void onLeaveTown(TownRemoveResidentEvent event) {
        invalidateReportCache(event.getTown());
    }

    private CompletableFuture<Void> addTownBoost(Town town) {
        HashMap<CurrencyType, Double> boosts = new HashMap<>();
        for (CurrencyType type : CurrencyType.values()) {
            boosts.put(type, getConfig().getDouble("boosts.mono." + type.getName(), 0));
        }

        return CompletableFuture.allOf(town.getResidents().stream()//
                .map(resident -> LuckPermsProvider.get().getUserManager().modifyUser(resident.getUUID(), user -> {
                    for (CurrencyType type : CurrencyType.values()) {
                        double boost = boosts.get(type);
                        if (boost != 0d)
                            _addBoostNode(user, type, boost);
                    }
                }))//
                .toArray(CompletableFuture[]::new));
    }

    private void _addBoostNode(User user, CurrencyType type, double boost) {
        user.data().add(
                Node.builder("jobs.boost.all.%s.%f%s".formatted(type.getName(), boost, MAGIC_PERMS_SUFFIX)).build());
    }

    private CompletableFuture<Void> resetTownBoost(Town town) {
        return CompletableFuture.allOf(//
                town.getResidents().stream()//
                        .map(resident -> resetPlayerBoost(resident.getUUID()))//
                        .toArray(CompletableFuture[]::new)//
        );
    }

    private CompletableFuture<Void> resetPlayerBoost(UUID player) {
        return LuckPermsProvider.get().getUserManager().modifyUser(player, user -> {
            user.data().clear(NodeType.PERMISSION.predicate(
                    pn -> pn.getKey().startsWith("jobs.boost.all.") && pn.getKey().endsWith(MAGIC_PERMS_SUFFIX)));
        });
    }

    private Job getTownMonoJob(Town town) {
        return getTownMonoJob(town, null, null);
    }

    private Job getTownMonoJob(Town town, Resident e_resident, Job e_job) {
        List<Job> jobs = town.getResidents().stream()
                .map(resident -> resident == e_resident ? e_job : getJob(resident.getUUID())).distinct().toList();
        if (jobs.size() > 1)
            return null;
        return jobs.get(0);
    }

    // #region Cache
    private Job getCachedTownMonoJob(Town town) {
        return cache_mono_job.get(town);
        // if (!town.hasMeta("jobs.mono"))
        // return null;
        // CustomDataField<?> _mono = town.getMetadata("jobs.mono");
        // if (!(_mono instanceof StringDataField))
        // return null;
        // StringDataField mono = (StringDataField) _mono;
        // return Jobs.getJob(mono.getValue());
    }

    private void cachedTownMonoJob(Town town, Job job) {
        cache_mono_job.put(town, job);
    }

    private void invalidateReportCache(Town town) {
        cache_job_report.remove(town);
    }
    // #endregion

    private Job getJob(UUID player_uuid) {
        List<JobProgression> player_jobs = Jobs.getPlayerManager().getJobsPlayer(player_uuid).getJobProgression();
        if (player_jobs.isEmpty())
            return null;
        return player_jobs.get(0).getJob();
    }

    private Town getTown(JobsPlayer player) {
        return TownyAPI.getInstance().getTown(player.getPlayer());
    }

    @EventHandler
    public void onStatusScreen(TownStatusScreenEvent event) {
        event.addLine(Component.text("Job: ", NamedTextColor.DARK_GREEN).append(getTownJobReport(event.getTown())));
    }

    private boolean areJobsSame(Job j1, Job j2) {
        return j1 == null ? j1 == j2 : j1.isSame(j2);
    }

    private Component getTownJobReport(Town town) {
        Component _cached = cache_job_report.get(town);
        if (_cached != null)
            return _cached;

        HashMap<String, Integer> jobs = new HashMap<>();
        Job mono_job = null;
        boolean is_mixed = false;

        for (Resident resident : town.getResidents()) {
            Job job = getJob(resident.getUUID());
            String jobName = job != null ? job.getName() : null;
            if (jobs.size() == 0) {
                mono_job = job;
            } else if (!is_mixed && !areJobsSame(job, mono_job)) {
                is_mixed = true;
            }
            jobs.put(jobName, jobs.getOrDefault(jobName, 0) + 1);
        }

        if (!is_mixed) {
            if (mono_job == null) {
                return Component.text("None", NamedTextColor.GRAY);
            }
            return Component.text(mono_job.getName(), NamedTextColor.GREEN);
        }

        Component job_text = Component.text("Mixed [", NamedTextColor.GRAY);
        int i = 0;
        for (HashMap.Entry<String, Integer> entry : jobs.entrySet()) {
            job_text = job_text.append(
                    Component.text("|".repeat(Math.round((float) entry.getValue() / town.getNumResidents() * 10)),
                            entry.getKey() != null ? JOB_COLORS[i] : NamedTextColor.DARK_GRAY));
            i = (i + 1) % JOB_COLORS.length;
        }
        job_text = job_text.append(Component.text("]", NamedTextColor.GRAY));
        i = 0;
        for (HashMap.Entry<String, Integer> entry : jobs.entrySet()) {
            job_text = job_text.appendNewline()
                    .append(Component.text(
                            " %s (%d)".formatted(entry.getKey() != null ? entry.getKey() : "None",
                                    entry.getValue()),
                            entry.getKey() != null ? JOB_COLORS[i] : NamedTextColor.DARK_GRAY));
            i = (i + 1) % JOB_COLORS.length;
        }

        cache_job_report.put(town, job_text);
        return job_text;
    }
}