package com.mystipixel.royalcontests.command;

import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcontests.config.Lang;
import com.mystipixel.royalcontests.storage.Database;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * What staff do when RoyalSkyblock was added or removed: {@code old-data [player]}, {@code skyblock-removed
 * [confirm]} and {@code hand-back <player> [profile]} of /royalcontests.
 */
final class ProfileCommands {

    static final List<String> NAMES = List.of("old-data", "skyblock-removed", "hand-back");
    private static final int LISTED = 50;

    private final ProfileScope scope;
    private final Database database;
    private final Lang lang;
    private final Logger logger;
    private final Executor main;

    ProfileCommands(ProfileScope scope, Database database, Lang lang, Logger logger, Executor main) {
        this.scope = scope;
        this.database = database;
        this.lang = lang;
        this.logger = logger;
        this.main = main;
    }

    /** @param args start with one of {@link #NAMES} */
    void run(CommandSender sender, String[] args) {
        switch (args[0].toLowerCase(java.util.Locale.ROOT)) {
            case "old-data" -> {
                if (args.length > 1) {
                    moveOldData(sender, args[1]);
                } else {
                    listOldData(sender);
                }
            }
            case "skyblock-removed" -> removed(sender, args.length > 1 && args[1].equalsIgnoreCase("confirm"));
            default -> {
                if (args.length < 2) {
                    lang.send(sender, "admin-hand-back-usage");
                } else {
                    handBack(sender, args[1], args.length > 2 ? args[2] : null);
                }
            }
        }
    }

    private void listOldData(CommandSender sender) {
        scope.oldData(LISTED).whenCompleteAsync((players, failure) -> {
            if (failure != null) {
                failed(sender, failure);
            } else if (players.isEmpty()) {
                lang.send(sender, "admin-old-data-none");
            } else {
                lang.send(sender, "admin-old-data-list", "%players%",
                        players.stream().map(ProfileCommands::name).collect(Collectors.joining(", ")));
            }
        }, main);
    }

    private void moveOldData(CommandSender sender, String typed) {
        UUID player = known(sender, typed);
        if (player != null) {
            scope.moveOldData(player).whenComplete((outcome, failure) -> tell(sender, outcome, failure, player));
        }
    }

    private void removed(CommandSender sender, boolean confirmed) {
        if (!confirmed) {
            lang.send(sender, "admin-skyblock-removed-explain");
            return;
        }
        try {
            lang.send(sender, scope.confirmRemoval(sender.getName()) ? "admin-skyblock-removed-confirmed"
                    : "admin-skyblock-still-here");
        } catch (IOException failure) {
            failed(sender, failure);
        }
    }

    private void handBack(CommandSender sender, String typed, String typedProfile) {
        UUID player = known(sender, typed);
        if (player == null) {
            return;
        }
        UUID profile = id(typedProfile);
        if (profile != null) {
            scope.handBack(player, profile).whenComplete((outcome, failure) -> tell(sender, outcome, failure, player));
            return;
        }
        database.profilesOf(player).whenCompleteAsync((found, failure) -> {
            if (failure != null) {
                failed(sender, failure);
            } else if (found.isEmpty()) {
                lang.send(sender, "admin-move-nothing", "%player%", name(player));
            } else {
                lang.send(sender, "admin-hand-back-list", "%player%", name(player), "%profiles%",
                        found.stream().map(UUID::toString).collect(Collectors.joining(", ")));
            }
        }, main);
    }

    private void tell(CommandSender sender, ProfileScope.Outcome outcome, Throwable failure, UUID player) {
        if (failure != null) {
            failed(sender, failure);
            return;
        }
        lang.send(sender, switch (outcome) {
            case MOVED -> "admin-move-done";
            case NOTHING_THERE -> "admin-move-nothing";
            case NO_PROFILE_FOR_IT -> "admin-move-no-profile";
            case BUSY -> "admin-move-busy";
            case ON_ANOTHER_SERVER -> "admin-move-elsewhere";
            case NOT_NOW -> "admin-move-not-now";
            case FAILED -> "admin-rewards-error";
        }, "%player%", name(player));
    }

    private void failed(CommandSender sender, Throwable failure) {
        logger.log(Level.SEVERE, "A staff command about profiles failed", failure);
        lang.send(sender, "admin-rewards-error");
    }

    private UUID known(CommandSender sender, String typed) {
        Player online = Bukkit.getPlayerExact(typed);
        OfflinePlayer who = online != null ? online : Bukkit.getOfflinePlayerIfCached(typed);
        // the list shows an id for somebody whose name isn't known here
        UUID player = who != null ? who.getUniqueId() : id(typed);
        if (player == null) {
            lang.send(sender, "admin-never-here", "%player%", typed);
        }
        return player;
    }

    private static UUID id(String typed) {
        try {
            return typed == null ? null : UUID.fromString(typed);
        } catch (IllegalArgumentException notAnId) {
            return null;
        }
    }

    private static String name(UUID player) {
        String name = Bukkit.getOfflinePlayer(player).getName();
        return name == null ? player.toString() : name;
    }
}
