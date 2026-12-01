package net.createmod.ponder.foundation.ui.sandbox.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Private launcher/worker handoff. Each entry names a direct child of this job. */
public final class SandboxBatch {
    private SandboxBatch() {}

    public static void write(Path root, List<Path> jobs) throws IOException {
        List<String> names = new ArrayList<>();
        for (Path job : jobs) {
            if (!root.toRealPath().equals(job.toRealPath().getParent()))
                throw new IOException("Expected a batch job inside " + root);
            names.add(job.getFileName().toString());
        }
        resolve(root, names);
        Files.write(root.resolve("batch.txt"), names);
    }

    static List<Path> read(Path root) throws IOException {
        Path manifest = root.resolve("batch.txt");
        return Files.notExists(manifest) ? List.of(root) : resolve(root, Files.readAllLines(manifest));
    }

    private static List<Path> resolve(Path root, List<String> names) throws IOException {
        if (names.isEmpty()) throw new IOException("Empty sandbox batch");
        Path realRoot = root.toRealPath();
        var unique = new HashSet<String>();
        List<Path> jobs = new ArrayList<>();
        for (String name : names) {
            if (!name.matches("[A-Za-z0-9_-]+") || !unique.add(name))
                throw new IOException("Invalid batch job name: " + name);
            Path job = realRoot.resolve(name);
            if (!job.equals(job.toRealPath()) || !Files.isRegularFile(job.resolve("job.json"), LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Missing batch job input: " + name);
            jobs.add(job);
        }
        return List.copyOf(jobs);
    }
}
