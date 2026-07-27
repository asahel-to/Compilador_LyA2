package runtime;

import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

public class BackupManager {
    private final Path backupDir;
    private final List<String> manifest = new ArrayList<>();
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    public BackupManager(Path backupRoot) throws IOException {
        this.backupDir = backupRoot.resolve("session_" + LocalDateTime.now().format(TS));
        Files.createDirectories(backupDir);
    }

    public Path getBackupDir() { return backupDir; }

    public void backupFile(Path source) throws IOException {
        if (!Files.exists(source)) return;
        Path relativeSource = source.toAbsolutePath();
        String name = source.getFileName().toString();
        Path target = backupDir.resolve(name);
        int i = 1;
        while (Files.exists(target)) {
            target = backupDir.resolve(name + "." + i);
            i++;
        }
        Files.copy(relativeSource, target, StandardCopyOption.COPY_ATTRIBUTES);
        manifest.add(relativeSource + " -> " + target.toAbsolutePath());
    }

    public void backupBeforeDelete(Path source) throws IOException { backupFile(source); }
    public void backupBeforeMove(Path source) throws IOException { backupFile(source); }
    public void backupBeforeRename(Path source) throws IOException { backupFile(source); }

    public void writeManifest() throws IOException {
        Path manifestPath = backupDir.resolve("MANIFEST.txt");
        StringBuilder sb = new StringBuilder();
        sb.append("SortScript Backup Manifest\n");
        sb.append("Created: ").append(LocalDateTime.now().format(TS)).append("\n");
        sb.append("Session dir: ").append(backupDir.toAbsolutePath()).append("\n");
        sb.append("Operations: ").append(manifest.size()).append("\n\n");
        for (String entry : manifest) {
            sb.append(entry).append("\n");
        }
        Files.writeString(manifestPath, sb.toString());
    }

    public int getBackupCount() { return manifest.size(); }
}
