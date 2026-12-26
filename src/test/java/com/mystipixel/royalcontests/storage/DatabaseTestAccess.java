package com.mystipixel.royalcontests.storage;

import org.bukkit.plugin.Plugin;

import java.io.File;

/** What tests of other packages need of this one. */
public final class DatabaseTestAccess {

    private DatabaseTestAccess() {
    }

    public static Plugin plugin(File dataFolder) {
        return DatabaseTest.plugin(dataFolder);
    }

    public static void run(Database database, String sql) {
        database.submit("changing the database", c -> {
            try (var s = c.createStatement()) {
                return s.execute(sql);
            }
        }).join();
    }

    /** The same on a connection of its own, past the database's queue. */
    public static void runBeside(Database database, String sql) throws java.sql.SQLException {
        try (var c = database.connection(); var s = c.createStatement()) {
            s.execute(sql);
        }
    }
}
