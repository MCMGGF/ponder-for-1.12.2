package net.createmod.ponder.foundation.ui.sandbox;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import net.createmod.ponder.Ponder;
import net.createmod.ponder.foundation.PonderIndex;
import net.createmod.ponder.foundation.external.ExternalPonderScenes;
import net.createmod.ponder.foundation.registration.RecordingSceneIndex;
import net.createmod.ponder.foundation.ui.BlockGuiDemoDefinition;
import net.createmod.ponder.foundation.ui.PonderGuiSnapshotRegistry.SnapshotProvider;
import net.createmod.ponder.foundation.ui.sandbox.worker.SandboxWorker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.IReloadableResourceManager;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.registry.ForgeRegistries;

/** Discovers demos on the client thread. All file copies, hashes and worker waits run off-thread. */
public final class SandboxRecordings {
    private static final SandboxRecordings INSTANCE = new SandboxRecordings();
    static final String JOB = "ponder.sandbox.job";
    private final AtomicBoolean dirty = new AtomicBoolean(true);
    private final ExecutorService resolver = serialExecutor("Ponder GUI recording lookup");
    private final ExecutorService worker = serialExecutor("Ponder GUI recorder");

    private static ExecutorService serialExecutor(String name) {
        return Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    private final Map<String, Path> published = new ConcurrentHashMap<>();
    // Lookup owns the fingerprint and archive indices for each appearance/reload generation.
    private long indexedEpoch = -1;
    private SandboxProfile.Fingerprints fingerprints;
    private Map<String, List<RecordingBundle.Index>> packages = Map.of();
    private final Set<String> failedPreloads = new LinkedHashSet<>();
    private volatile long appearanceEpoch;
    private int width, height;
    // Render and client tick share the client thread. The worker publishes status off-thread.
    private final LinkedHashMap<String, JsonObject> viewed = new LinkedHashMap<>();
    private final Map<String, String> status = new ConcurrentHashMap<>();
    private final AtomicBoolean reloaded = new AtomicBoolean();
    private FileChannel cacheLease;
    private volatile long revision;
    private String language;
    private int scale = -1;
    private boolean unicode;

    public static void initialize() {
        String job = System.getProperty(JOB);
        if (job != null) {
            SandboxWorker.start(new File(job));
            return;
        }
        MinecraftForge.EVENT_BUS.register(INSTANCE);
        if (Minecraft.getMinecraft().getResourceManager() instanceof IReloadableResourceManager resources)
            resources.registerReloadListener(ignored -> requestRefresh());
    }

    public static void requestRefresh() {
        RecordingSceneIndex.clear();
        INSTANCE.invalidateAppearance(true);
    }

    private synchronized void invalidateAppearance(boolean reload) {
        appearanceEpoch++;
        revision++;
        published.keySet().forEach(id -> status.put(id, "ponder.sandbox.waiting"));
        published.clear();
        RecordedGuiPlayback.invalidateAppearance();
        status.replaceAll((id, previous) -> "ponder.sandbox.waiting");
        if (reload) reloaded.set(true);
        dirty.set(true);
    }

    public static String statusMessage(String id) { return INSTANCE.status.get(id); }

    public static SnapshotProvider onView(JsonObject definition, int startTick) {
        return onView(definition, startTick, null);
    }

    public static SnapshotProvider onView(JsonObject definition, int startTick, RecordedGuiPlayback.PendingPreview preview) {
        JsonObject request = new JsonParser().parse(definition.toString()).getAsJsonObject();
        request.remove("preview");
        String id = id(request);
        return RecordedGuiPlayback.provider(id, startTick, () -> INSTANCE.requestView(id, request), preview, request);
    }

    private void requestView(String id, JsonObject definition) {
        if (viewed.containsKey(id)) return;
        if (viewed.size() >= 64) viewed.pollLastEntry();
        viewed.putFirst(id, definition);
        status.putIfAbsent(id, "ponder.sandbox.waiting");
        dirty.set(true);
    }

    public static String id(JsonObject definition) {
        return HexFormat.of().formatHex(digest().digest(recordingInput(definition).toString().getBytes(StandardCharsets.UTF_8)));
    }

    private static JsonObject recordingInput(JsonObject definition) {
        if (!definition.has("preview")) return definition;
        JsonObject recording = new JsonParser().parse(definition.toString()).getAsJsonObject();
        recording.remove("preview");
        return recording;
    }

    static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    @SubscribeEvent
    public void clientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || PonderIndex.getGeneration() == 0) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.gameSettings.guiScale != scale || !mc.gameSettings.language.equals(language)
                || mc.gameSettings.forceUnicodeFont != unicode || width != mc.displayWidth || height != mc.displayHeight) {
            scale = mc.gameSettings.guiScale;
            language = mc.gameSettings.language;
            unicode = mc.gameSettings.forceUnicodeFont;
            width = mc.displayWidth;
            height = mc.displayHeight;
            invalidateAppearance(false);
        }
        if (!dirty.getAndSet(false)) return;
        if (reloaded.getAndSet(false)) viewed.clear();
        Map<String, JsonObject> demos = new LinkedHashMap<>(viewed);
        ExternalPonderScenes.visitGuiDemos(mc.getResourceManager(), timeline -> {
            if (timeline instanceof BlockGuiDemoDefinition demo && demo.sandbox() != null
                    && ForgeRegistries.BLOCKS.containsKey(demo.block())) {
                JsonObject json = recordingInput(demo.rawJson());
                demos.putIfAbsent(id(json), json);
            }
        });
        long current, epoch;
        synchronized (this) {
            current = ++revision;
            epoch = appearanceEpoch;
        }
        status.keySet().retainAll(demos.keySet());
        demos.keySet().forEach(id -> status.putIfAbsent(id, "ponder.sandbox.waiting"));
        try {
            SandboxProfile profile = SandboxProfile.capture(mc);
            Set<String> requested = Set.copyOf(viewed.keySet());
            resolver.execute(() -> refresh(current, epoch, demos, requested, profile));
        } catch (RuntimeException | LinkageError failure) {
            demos.keySet().forEach(id -> status.put(id, "ponder.sandbox.failed"));
            Ponder.LOGGER.warn("Could not inspect the client profile for sandbox GUI recording", failure);
        }
    }

    private void refresh(long version, long epoch, Map<String, JsonObject> demos, Set<String> views, SandboxProfile profile) {
        if (revision != version) return;
        try {
            Path cache = profile.game().resolve("ponder-gui-cache");
            if (indexedEpoch != epoch) {
                List<Path> archives = installedPackages(profile);
                if (demos.isEmpty() && archives.isEmpty()) return;
                fingerprints = profile.fingerprints();
                packages = discoverPackages(profile, fingerprints.portable(), archives);
                failedPreloads.clear();
                indexedEpoch = epoch;
            }
            String environment = fingerprints.local();
            if (cacheLease == null) {
                Set<Path> protectedGenerations = new LinkedHashSet<>();
                var requested = new LinkedHashSet<>(demos.keySet());
                requested.addAll(packages.keySet());
                for (String id : requested) {
                    protectedGenerations.add(generation(cache, id, environment));
                    protectedGenerations.add(generation(cache, id, fingerprints.legacyLocal()));
                }
                cacheLease = SandboxCacheMaintenance.open(cache, protectedGenerations);
            }
            resolveBeforeRecording(version, cache, fingerprints, demos, packages, (id, demo) -> {
                if (views.contains(id))
                    worker.execute(() -> recordMissing(profile, cache, generation(cache, id, environment), id, demo, version));
            });
        } catch (IOException | RuntimeException failure) {
            if (revision == version) demos.keySet().forEach(id -> status.put(id, "ponder.sandbox.failed"));
            Ponder.LOGGER.warn("Could not prepare the sandbox recording environment", failure);
        }
    }

    void resolveBeforeRecording(long version, Path cache, SandboxProfile.Fingerprints keys, Map<String, JsonObject> demos,
            Map<String, List<RecordingBundle.Index>> packages, BiConsumer<String, JsonObject> enqueue) {
        // Current views and JSON definitions get first access. Only these have a real worker script.
        var ids = new LinkedHashSet<>(demos.keySet());
        ids.addAll(packages.keySet());
        RecordedGuiPlayback.retain(ids);
        published.keySet().retainAll(ids);
        Map<String, JsonObject> misses = new LinkedHashMap<>();
        for (String id : ids) {
            if (revision != version) return;
            Path target = generation(cache, id, keys.local());
            if (target.equals(published.get(id))) {
                status.remove(id);
                continue;
            }
            JsonObject definition = demos.get(id);
            if (definition == null && failedPreloads.contains(id)) continue;
            if (!resolve(cache, target, generation(cache, id, keys.legacyLocal()), id, version,
                    packages.getOrDefault(id, List.of())) && revision == version) {
                if (definition != null) misses.put(id, definition);
                else failedPreloads.add(id);
            }
        }
        if (revision == version) misses.forEach(enqueue);
    }

    static Path generation(Path cache, String id, String environment) {
        return cache.resolve("recordings").resolve(id).resolve(environment);
    }

    private static List<Path> installedPackages(SandboxProfile profile) {
        Path directory = profile.game().resolve("ponder-recordings");
        if (!Files.isDirectory(directory)) return List.of();
        try (var files = Files.list(directory)) {
            return files.filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".zip"))
                    .filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)).sorted().toList();
        } catch (IOException | RuntimeException unavailable) {
            Ponder.LOGGER.warn("Could not scan Ponder GUI recording packages {}", directory, unavailable);
            return List.of();
        }
    }

    static Map<String, List<RecordingBundle.Index>> discoverPackages(SandboxProfile profile, String environment) {
        return discoverPackages(profile, environment, installedPackages(profile));
    }

    private static Map<String, List<RecordingBundle.Index>> discoverPackages(SandboxProfile profile, String environment,
            List<Path> archives) {
        Map<String, List<RecordingBundle.Index>> found = new LinkedHashMap<>();
        for (Path zip : archives) {
            try {
                var index = RecordingBundle.readIndex(zip);
                if (!environment.equals(index.environment()) || !profile.appearance().equals(index.appearance())) continue;
                for (String id : index.demoIds()) found.computeIfAbsent(id, ignored -> new ArrayList<>()).add(index);
            } catch (IOException | RuntimeException invalid) {
                Ponder.LOGGER.warn("Skipping Ponder GUI recording package {}", zip, invalid);
            }
        }
        return found;
    }

    private boolean resolve(Path cache, Path target, Path legacy, String id, long version, List<RecordingBundle.Index> candidates) {
        if (Files.exists(target)) {
            try {
                publish(id, target, version);
                Ponder.LOGGER.info("Loaded cached sandbox GUI {}", id);
                return true;
            } catch (IOException invalid) {
                Ponder.LOGGER.warn("Replacing damaged GUI recording {}", target, invalid);
                try {
                    Files.move(target, target.resolveSibling(target.getFileName() + ".invalid-" + System.nanoTime()));
                } catch (IOException unavailable) {
                    Ponder.LOGGER.warn("Could not quarantine damaged GUI recording {}", target, unavailable);
                }
            }
        }
        if (!target.equals(legacy) && Files.isRegularFile(legacy.resolve("frames.json"))) {
            try {
                migrateLegacy(cache, legacy, target);
                publish(id, target, version);
                return true;
            } catch (IOException invalid) {
                Ponder.LOGGER.warn("Could not migrate legacy GUI recording {}", legacy, invalid);
            }
        }
        for (var bundle : candidates) {
            if (revision != version) break;
            try {
                Path jobs = Files.createDirectories(cache.resolve("jobs"));
                Path staging = Files.createTempDirectory(jobs, "record-");
                try {
                    Path ready = Files.createDirectory(staging.resolve("ready"));
                    RecordingBundle.extract(bundle, id, ready);
                    Files.createDirectories(target.getParent());
                    installGeneration(ready, target);
                    publish(id, target, version);
                } finally {
                    SandboxProfile.removeJob(jobs, staging);
                }
                Ponder.LOGGER.info("Loaded packaged sandbox GUI {} from {}", id, bundle.zip());
                return true;
            } catch (IOException | RuntimeException invalid) {
                Ponder.LOGGER.warn("Skipping damaged GUI recording {} in {}", id, bundle.zip(), invalid);
            }
        }
        return false;
    }

    private static void migrateLegacy(Path cache, Path legacy, Path target) throws IOException {
        Path jobs = Files.createDirectories(cache.resolve("jobs"));
        Path staging = Files.createTempDirectory(jobs, "record-");
        try {
            Path ready = Files.createDirectory(staging.resolve("ready"));
            Path root = legacy.toRealPath();
            for (String name : RecordingBundle.referencedFiles(root)) {
                Path source = root.resolve(name).toRealPath();
                if (!source.startsWith(root)) throw new IOException("Unexpected legacy GUI frame path");
                Path copy = ready.resolve(name);
                Files.createDirectories(copy.getParent());
                Files.copy(source, copy);
            }
            RecordingFrames.read(ready);
            Files.createDirectories(target.getParent());
            installGeneration(ready, target);
        } finally {
            SandboxProfile.removeJob(jobs, staging);
        }
    }

    private void publish(String id, Path target, long version) throws IOException {
        RecordingFrames frames = RecordingFrames.read(target);
        synchronized (this) {
            if (revision != version) return;
            RecordedGuiPlayback.publish(id, frames);
            published.put(id, target);
            status.remove(id);
        }
    }

    private void recordMissing(SandboxProfile profile, Path cache, Path target, String id, JsonObject demo, long version) {
        if (revision != version) return;
        try {
            // A worker from an earlier lookup or another client may have finished in the meantime.
            if (Files.isRegularFile(target.resolve("frames.json"))) {
                publish(id, target, version);
                return;
            }
            Files.createDirectories(target.getParent());
            Path jobs = Files.createDirectories(cache.resolve("jobs"));
            status.put(id, "ponder.sandbox.recording");
            try {
                recordAttempt(profile, id, demo, version, target, jobs, 1);
            } catch (SandboxProfile.WorkerCrash crash) {
                if (!crash.beforeScript || revision != version) throw crash;
                Ponder.LOGGER.warn("Sandbox worker crashed before scripting {}; retrying in a new world", demo.get("source"));
                recordAttempt(profile, id, demo, version, target, jobs, 2);
            }
        } catch (IOException | RuntimeException failure) {
            if (revision == version) status.put(id, "ponder.sandbox.failed");
            Ponder.LOGGER.warn("Sandbox GUI for {} could not be recorded", demo.get("source"), failure);
        }
    }

    static void installGeneration(Path ready, Path target) throws IOException {
        try {
            try { Files.move(ready, target, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException unavailable) { Files.move(ready, target); }
        } catch (IOException concurrent) {
            if (!Files.isRegularFile(target.resolve("frames.json"))) throw concurrent;
        }
    }

    public static CompletableFuture<Path> export(ResourceLocation scene, List<JsonObject> demos) {
        SandboxProfile profile = SandboxProfile.capture(Minecraft.getMinecraft());
        List<String> ids = demos.stream().map(SandboxRecordings::id).distinct().toList();
        return CompletableFuture.supplyAsync(() -> {
            try {
                var keys = profile.fingerprints();
                Path cache = profile.game().resolve("ponder-gui-cache");
                Map<String, Path> recordings = new LinkedHashMap<>();
                for (String id : ids) {
                    Path target = generation(cache, id, keys.local());
                    if (!Files.isRegularFile(target.resolve("frames.json"))) {
                        Path legacy = generation(cache, id, keys.legacyLocal());
                        if (!target.equals(legacy) && Files.isRegularFile(legacy.resolve("frames.json")))
                            migrateLegacy(cache, legacy, target);
                    }
                    if (!Files.isRegularFile(target.resolve("frames.json")))
                        throw new IOException("Recording is not ready for this appearance: " + id);
                    recordings.put(id, target);
                }
                if (ids.isEmpty()) throw new IOException("Scene contains no sandbox GUI recordings: " + scene);
                Path exports = Files.createDirectories(profile.game().resolve("ponder-recordings").resolve("exports"));
                Path zip = exportPath(exports, scene, keys.portable());
                RecordingBundle.write(zip, scene.toString(), keys.portable(), profile.appearance(), recordings);
                return zip;
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }, INSTANCE.resolver);
    }

    static Path exportPath(Path exports, ResourceLocation scene, String environment) {
        String base = (scene.getNamespace() + "-" + scene.getPath()).replaceAll("[^a-zA-Z0-9._-]", "-");
        if (base.length() > 96) base = base.substring(0, 96);
        String tag = HexFormat.of().formatHex(digest().digest(scene.toString().getBytes(StandardCharsets.UTF_8)), 0, 6);
        return exports.resolve("ponder-" + base + "-" + tag + "-" + environment.substring(0, 12) + ".zip");
    }

    public static CompletableFuture<Void> author(RecordingSceneIndex.Catalog catalog, boolean export,
            java.util.function.Consumer<RecordingAuthoring.Message> progress) {
        SandboxProfile profile = SandboxProfile.capture(Minecraft.getMinecraft());
        long epoch = INSTANCE.appearanceEpoch;
        return CompletableFuture.runAsync(() -> {
            try {
                new RecordingAuthoring(profile, catalog, progress, INSTANCE, () -> epoch == INSTANCE.appearanceEpoch).run(export);
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }, export ? INSTANCE.worker : INSTANCE.resolver);
    }

    void recordAttempt(SandboxProfile profile, String id, JsonObject demo, long version, Path target,
            Path jobs, int attempt) throws IOException {
        Path job = Files.createTempDirectory(jobs, "record-");
        try {
            Files.writeString(job.resolve("job.json"), demo.toString());
            profile.record(job);
            finish(profile, job, target, id, version);
            Ponder.LOGGER.info("Recorded sandbox GUI {} at {}", demo.get("source"), target);
        } catch (IOException failure) {
            Path cache = jobs.getParent();
            Path details = cache.resolve("last-error-" + id + ".log");
            if (failure instanceof SandboxProfile.WorkerCrash crash) {
                Files.copy(crash.report, cache.resolve("last-crash-" + id + "-" + attempt + ".log"),
                    StandardCopyOption.REPLACE_EXISTING);
                Files.copy(crash.report, details, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Path log = Files.isRegularFile(job.resolve("error.txt")) ? job.resolve("error.txt") : job.resolve("worker.log");
                if (Files.isRegularFile(log)) Files.copy(log, details, StandardCopyOption.REPLACE_EXISTING);
            }
            throw failure;
        } finally {
            SandboxProfile.removeJob(jobs, job);
        }
    }

    void finish(SandboxProfile profile, Path job, Path target, String id, long version) throws IOException {
        Path ready = Files.createDirectory(job.resolve("ready"));
        Files.move(job.resolve("frames"), ready.resolve("frames"));
        Files.move(job.resolve("frames.json"), ready.resolve("frames.json"));
        RecordingFrames.read(ready);
        Files.createDirectories(target.getParent());
        installGeneration(ready, target);
        profile.recordPublished(job, id);
        publish(id, target, version);
    }

    long revision() { return revision; }
}
