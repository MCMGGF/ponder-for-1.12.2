package net.createmod.ponder.foundation.registration;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import net.createmod.ponder.foundation.PonderScene;
import net.createmod.ponder.foundation.PonderIndex;
import net.createmod.ponder.api.registration.StoryBoardEntry;
import net.createmod.ponder.foundation.external.ExternalPonderScenes;
import net.createmod.ponder.foundation.ui.BlockGuiDemoDefinition;
import net.createmod.ponder.foundation.ui.sandbox.RecordedGuiPlayback;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;

/** Captures definitions on the client thread before recording I/O moves to a background thread. */
public final class RecordingSceneIndex {
    private static final Map<ResourceLocation, Map<String, JsonObject>> compiled = new LinkedHashMap<>();
    private static final Map<String, String> discoveryErrors = new LinkedHashMap<>();
    private static long compiledGeneration = -1;

    private RecordingSceneIndex() {}

    static synchronized void remember(PonderScene scene) {
        List<JsonObject> recordings = new ArrayList<>();
        for (var overlay : scene.getOverlayEvents()) {
            if (overlay.getGuiSnapshotProvider() instanceof RecordedGuiPlayback playback) {
                JsonObject json = playback.recordingDefinition();
                if (json != null) recordings.add(json);
            }
        }
        if (!recordings.isEmpty()) {
            var definitions = compiled.computeIfAbsent(scene.getSceneId(), unused -> new LinkedHashMap<>());
            recordings.forEach(json -> definitions.put(net.createmod.ponder.foundation.ui.sandbox.SandboxRecordings.id(json), json));
        }
    }

    public static synchronized void clear() {
        compiled.clear();
        discoveryErrors.clear();
        compiledGeneration = -1;
    }

    public static synchronized List<ResourceLocation> sceneIds() {
        var ids = new TreeSet<>(compiled.keySet());
        ids.addAll(ExternalPonderScenes.guiDemoSceneIds());
        return List.copyOf(ids);
    }

    public static synchronized List<JsonObject> definitions(ResourceLocation scene, IResourceManager resources) throws IOException {
        List<JsonObject> recordings = new ArrayList<>(compiled.getOrDefault(scene, Map.of()).values());
        ExternalPonderScenes.visitSceneGuiDemos(scene, resources, demo -> {
            if (demo instanceof BlockGuiDemoDefinition block && block.sandbox() != null) recordings.add(block.rawJson());
        });
        return recordings;
    }

    public record Catalog(Map<ResourceLocation, List<JsonObject>> scenes, Map<String, String> errors) {}

    private static void compileRegistry() {
        long generation = PonderIndex.getGeneration();
        if (compiledGeneration == generation) return;
        clear();
        var registry = PonderIndex.getSceneAccess();
        var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<StoryBoardEntry, Boolean>());
        for (var entry : registry.getRegisteredEntries()) {
            if (!seen.add(entry.getValue())) continue;
            try {
                registry.compile(List.of(entry.getValue()));
            } catch (RuntimeException | LinkageError failure) {
                discoveryErrors.put(entry.getKey() + "/" + entry.getValue().getSchematicLocation(), failure.toString());
            }
        }
        compiledGeneration = generation;
    }

    public static synchronized Catalog discover(IResourceManager resources, List<ResourceLocation> requested) {
        compileRegistry();
        Map<String, String> errors = new LinkedHashMap<>(discoveryErrors);
        Map<ResourceLocation, List<JsonObject>> scenes = new LinkedHashMap<>();
        for (ResourceLocation scene : requested.isEmpty() ? sceneIds() : requested) {
            try {
                var demos = definitions(scene, resources);
                if (!demos.isEmpty()) scenes.put(scene, List.copyOf(demos));
                else if (!requested.isEmpty()) errors.put(scene.toString(), "No sandbox GUI definitions");
            } catch (IOException | RuntimeException | LinkageError failure) {
                errors.put(scene.toString(), failure.toString());
            }
        }
        return new Catalog(scenes, errors);
    }
}
