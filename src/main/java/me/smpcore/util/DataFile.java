package me.smpcore.util;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.logging.Logger;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

/** Loading and saving of the plugin's YAML data files without losing data to a crash or a typo. */
public final class DataFile {
    private DataFile() {}

    /** Loads the file. A file that can't be parsed is copied aside before the next save can overwrite it. */
    public static YamlConfiguration load(File file, Logger log) {
        YamlConfiguration y = new YamlConfiguration();
        if (!file.exists()) return y;
        try {
            y.load(file);
        } catch (IOException | InvalidConfigurationException ex) {
            log.severe("Could not read " + file.getName() + ": " + ex.getMessage());
            backup(file, log);
            return new YamlConfiguration();
        }
        return y;
    }

    /** True when the file is missing or is valid YAML. */
    public static boolean readable(File file, Logger log) {
        if (!file.exists()) return true;
        try {
            new YamlConfiguration().load(file);
            return true;
        } catch (IOException | InvalidConfigurationException ex) {
            log.severe("Could not read " + file.getName() + ": " + ex.getMessage());
            return false;
        }
    }

    public static void backup(File file, Logger log) {
        File copy = new File(file.getParentFile(), file.getName() + ".broken-" + System.currentTimeMillis());
        try {
            Files.copy(file.toPath(), copy.toPath());
            log.severe("A copy of the broken file was kept as " + copy.getName());
        } catch (IOException ex) {
            log.severe("Could not back up " + file.getName() + ": " + ex.getMessage());
        }
    }

    /** Writes to a temporary file first, so a crash mid-write leaves the old file intact. */
    public static void save(YamlConfiguration y, File file) throws IOException {
        Path target = file.toPath();
        Files.createDirectories(target.toAbsolutePath().getParent());
        Path tmp = target.resolveSibling(file.getName() + ".tmp");
        Files.writeString(tmp, y.saveToString(), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
