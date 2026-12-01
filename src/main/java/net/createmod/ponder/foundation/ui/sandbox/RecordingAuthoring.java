package net.createmod.ponder.foundation.ui.sandbox;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.createmod.ponder.Ponder;
import net.createmod.ponder.foundation.registration.RecordingSceneIndex;
import net.minecraft.util.ResourceLocation;

/** One author request. A completed scene can be distributed while unrelated scenes are still recording. */
public final class RecordingAuthoring {
    public record Message(String key, Object... arguments) {}

    private final SandboxProfile profile;
    private final SandboxProfile.Fingerprints keys;
    private final SandboxRecordings recorder;
    private final BooleanSupplier current;
    private final Consumer<Message> output;
    private final Path cache, installed, exports;
    private final Map<ResourceLocation, Set<String>> scenes = new LinkedHashMap<>();
    private final Map<String, JsonObject> demos = new LinkedHashMap<>();
    private final Map<String, Path> local = new LinkedHashMap<>();
    private final Map<String, List<RecordingBundle.Index>> packages = new LinkedHashMap<>();
    private final Map<String, List<RecordingBundle.Index>> complete = new LinkedHashMap<>();
    private final Set<ResourceLocation> finished = new LinkedHashSet<>();
    private int failures;

    RecordingAuthoring(SandboxProfile profile, RecordingSceneIndex.Catalog catalog, Consumer<Message> output,
                       SandboxRecordings recorder, BooleanSupplier current) throws IOException {
        this.profile = profile;
        this.keys = profile.fingerprints();
        this.output = output;
        this.recorder = recorder;
        this.current = current;
        this.cache = profile.game().resolve("ponder-gui-cache");
        this.installed = profile.game().resolve("ponder-recordings");
        this.exports = installed.resolve("exports");
        catalog.errors().forEach((scene, reason) -> report("error", scene, reason));
        failures = catalog.errors().size();
        catalog.scenes().forEach((scene, definitions) -> {
            Set<String> ids = new LinkedHashSet<>();
            for (JsonObject definition : definitions) {
                String id = SandboxRecordings.id(definition);
                ids.add(id);
                demos.putIfAbsent(id, definition);
            }
            scenes.put(scene, ids);
        });
    }

    private void report(String key, Object... args) {
        output.accept(new Message("ponder.recordings." + key, args));
    }

    void run(boolean export) throws IOException {
        scan(installed);
        scan(exports);
        for (String id : demos.keySet()) {
            for (String environment : new LinkedHashSet<>(List.of(keys.local(), keys.legacyLocal()))) {
                Path path = SandboxRecordings.generation(cache, id, environment);
                if (!Files.exists(path)) continue;
                try {
                    RecordingFrames.read(path);
                    local.put(id, path);
                    break;
                } catch (IOException invalid) {
                    report("damaged", path, invalid.getMessage());
                    if (export && environment.equals(keys.local()))
                        Files.move(path, path.resolveSibling(path.getFileName() + ".invalid-" + System.nanoTime()));
                }
            }
        }
        if (export) exportAll();
        else {
            scenes.forEach((scene, ids) -> {
                int installedCount = 0, exportedCount = 0, cacheCount = 0;
                for (String id : ids) {
                    if (hasPackage(id, installed)) installedCount++;
                    if (hasPackage(id, exports)) exportedCount++;
                    if (local.containsKey(id)) cacheCount++;
                }
                var exact = complete.getOrDefault(scene.toString(), List.of());
                boolean packaged = exact.stream().anyMatch(p -> p.zip().getParent().equals(installed));
                boolean distributable = exact.stream().anyMatch(p -> p.zip().getParent().equals(exports));
                String status = packaged ? "installed" : distributable ? "distributable" : cacheCount == ids.size() ? "local"
                        : ids.stream().allMatch(id -> local.containsKey(id) || packages.containsKey(id)) ? "reusable" : "missing";
                report(status, scene, ids.size(), installedCount, exportedCount, cacheCount);
                if (packaged || distributable) finished.add(scene);
            });
        }
        report(export ? "export_summary" : "check_summary", scenes.size(), finished.size(), failures);
    }

    private boolean hasPackage(String id, Path directory) {
        return packages.getOrDefault(id, List.of()).stream().anyMatch(p -> p.zip().getParent().equals(directory));
    }

    static String mismatch(RecordingBundle.Index index, JsonObject appearance, String environment) {
        for (String key : List.of("language", "guiScale", "forceUnicodeFont", "resourcePacks"))
            if (!java.util.Objects.equals(index.appearance().get(key), appearance.get(key))) return key;
        return environment.equals(index.environment()) ? null : "environment";
    }

    private void scan(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) return;
        List<Path> archives;
        try (var listing = Files.list(directory)) {
            archives = listing.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")).sorted().toList();
        }
        for (Path zip : archives) {
            try {
                var index = RecordingBundle.readIndex(zip);
                ResourceLocation scene = new ResourceLocation(index.scene());
                Set<String> ids = scenes.get(scene);
                boolean matchesScript = ids != null && ids.equals(index.demoIds());
                if (ids != null && !matchesScript) report("reason.script", scene, zip.getFileName());
                String mismatch = mismatch(index, profile.appearance(), keys.portable());
                if (mismatch != null) {
                    if (ids != null) report("reason." + mismatch, scene, zip.getFileName());
                    continue;
                }
                boolean valid = true;
                for (String id : index.demoIds()) {
                    if (!demos.containsKey(id)) continue;
                    try {
                        RecordingBundle.verify(index, id);
                        packages.computeIfAbsent(id, unused -> new ArrayList<>()).add(index);
                    } catch (IOException | RuntimeException invalid) {
                        valid = false;
                        report("damaged", zip + "/" + id, invalid.getMessage());
                    }
                }
                if (matchesScript && valid)
                    complete.computeIfAbsent(index.scene(), unused -> new ArrayList<>()).add(index);
            } catch (IOException | RuntimeException invalid) {
                report("damaged", zip, invalid.getMessage());
            }
        }
    }

    private void exportAll() throws IOException {
        checkCurrent();
        Set<String> required = new LinkedHashSet<>();
        scenes.forEach((scene, ids) -> {
            Path destination = SandboxRecordings.exportPath(exports, scene, keys.portable());
            if (complete.getOrDefault(scene.toString(), List.of()).stream().anyMatch(p -> p.zip().equals(destination))) {
                finished.add(scene);
                report("skipped", scene, destination);
            } else required.addAll(ids);
        });
        for (String id : required) {
            if (local.containsKey(id)) continue;
            for (var index : packages.getOrDefault(id, List.of())) {
                try {
                    importRecording(index, id);
                    break;
                } catch (IOException | RuntimeException invalid) {
                    report("damaged", index.zip(), invalid.getMessage());
                }
            }
        }
        writeReady();
        required.removeAll(local.keySet());
        if (required.size() > 1 && SandboxProfile.reuseAuthorWorker()) {
            try {
                recordBatch(required);
            } catch (IOException | RuntimeException failure) {
                Ponder.LOGGER.warn("Batch worker stopped; retrying unfinished recordings separately", failure);
                report("fallback", failure.getMessage());
            }
        }
        for (String id : required) {
            checkCurrent();
            if (local.containsKey(id)) continue;
            try {
                Path jobs = Files.createDirectories(cache.resolve("jobs"));
                Path target = target(id);
                try {
                    recorder.recordAttempt(profile, id, demos.get(id), recorder.revision(), target, jobs, 1);
                } catch (SandboxProfile.WorkerCrash crash) {
                    if (!crash.beforeScript) throw crash;
                    recorder.recordAttempt(profile, id, demos.get(id), recorder.revision(), target, jobs, 2);
                }
                local.put(id, target);
                writeReady();
            } catch (IOException | RuntimeException failure) {
                Ponder.LOGGER.warn("Failed to record sandbox GUI {}", id, failure);
                report("error", id, failure.getMessage());
            }
        }
        for (var scene : scenes.keySet()) {
            if (finished.contains(scene)) continue;
            failures++;
            report("incomplete", scene);
        }
    }

    private void importRecording(RecordingBundle.Index index, String id) throws IOException {
        Path jobs = Files.createDirectories(cache.resolve("jobs"));
        Path staging = Files.createTempDirectory(jobs, "record-");
        try {
            Path ready = Files.createDirectory(staging.resolve("ready"));
            RecordingBundle.extract(index, id, ready);
            Path target = target(id);
            Files.createDirectories(target.getParent());
            SandboxRecordings.installGeneration(ready, target);
            RecordingFrames.read(target);
            local.put(id, target);
        } finally {
            SandboxProfile.removeJob(jobs, staging);
        }
    }

    private Path target(String id) { return SandboxRecordings.generation(cache, id, keys.local()); }

    private void checkCurrent() throws IOException {
        if (!current.getAsBoolean()) throw new IOException("Client appearance or resource generation changed; repeat the command");
    }

    private void recordBatch(Set<String> required) throws IOException {
        Path jobs = Files.createDirectories(cache.resolve("jobs"));
        Path batch = Files.createTempDirectory(jobs, "record-");
        Map<Path, String> tasks = new LinkedHashMap<>();
        try {
            for (String id : required) {
                Path job = Files.createDirectory(batch.resolve(Integer.toString(tasks.size())));
                Files.writeString(job.resolve("job.json"), demos.get(id).toString());
                tasks.put(job, id);
            }
            profile.recordBatch(batch, List.copyOf(tasks.keySet()), job -> {
                checkCurrent();
                String id = tasks.get(job);
                recorder.finish(profile, job, target(id), id, recorder.revision());
                local.put(id, target(id));
                writeReady();
            });
        } catch (IOException | RuntimeException failure) {
            for (var entry : tasks.entrySet()) {
                String id = entry.getValue();
                if (local.containsKey(id)) continue;
                Path log = failure instanceof SandboxProfile.WorkerCrash crash ? crash.report : entry.getKey().resolve("error.txt");
                if (!Files.isRegularFile(log)) log = batch.resolve("error.txt");
                if (!Files.isRegularFile(log)) log = batch.resolve("worker.log");
                try {
                    if (Files.isRegularFile(log))
                        Files.copy(log, cache.resolve("last-batch-error-" + id + ".log"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException copyFailure) {
                    failure.addSuppressed(copyFailure);
                }
                break;
            }
            throw failure;
        } finally {
            SandboxProfile.removeJob(jobs, batch);
        }
    }

    private void writeReady() throws IOException {
        checkCurrent();
        for (var entry : scenes.entrySet()) {
            ResourceLocation scene = entry.getKey();
            if (finished.contains(scene) || !local.keySet().containsAll(entry.getValue())) continue;
            Map<String, Path> recordings = new LinkedHashMap<>();
            for (String id : entry.getValue()) recordings.put(id, local.get(id));
            Path zip = SandboxRecordings.exportPath(exports, scene, keys.portable());
            try {
                RecordingBundle.write(zip, scene.toString(), keys.portable(), profile.appearance(), recordings);
                finished.add(scene);
                report("exported", zip);
            } catch (IOException | RuntimeException failure) {
                report("error", scene, failure.getMessage());
            }
        }
    }
}
