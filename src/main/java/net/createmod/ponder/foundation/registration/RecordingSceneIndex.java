package net.createmod.ponder.foundation.registration;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import net.createmod.ponder.foundation.PonderScene;
import net.createmod.ponder.foundation.external.ExternalPonderScenes;
import net.createmod.ponder.foundation.ui.BlockGuiDemoDefinition;
import net.createmod.ponder.foundation.ui.sandbox.RecordedGuiPlayback;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;

/** Resolves recording definitions without running unrelated storyboard scripts during command execution. */
public final class RecordingSceneIndex {
    private static final Map<ResourceLocation, List<JsonObject>> compiled = new LinkedHashMap<>();

    private RecordingSceneIndex() {}

    static synchronized void remember(PonderScene scene) {
        List<JsonObject> recordings = new ArrayList<>();
        for (var overlay : scene.getOverlayEvents()) {
            if (overlay.getGuiSnapshotProvider() instanceof RecordedGuiPlayback playback) {
                JsonObject json = playback.recordingDefinition();
                if (json != null) recordings.add(json);
            }
        }
        if (!recordings.isEmpty()) compiled.put(scene.getSceneId(), List.copyOf(recordings));
    }

    public static synchronized void clear() {
        compiled.clear();
    }

    public static synchronized List<ResourceLocation> sceneIds() {
        var ids = new TreeSet<>(compiled.keySet());
        ids.addAll(ExternalPonderScenes.guiDemoSceneIds());
        return List.copyOf(ids);
    }

    public static synchronized List<JsonObject> definitions(ResourceLocation scene, IResourceManager resources) throws IOException {
        List<JsonObject> recordings = new ArrayList<>(compiled.getOrDefault(scene, List.of()));
        ExternalPonderScenes.visitSceneGuiDemos(scene, resources, demo -> {
            if (demo instanceof BlockGuiDemoDefinition block && block.sandbox() != null) recordings.add(block.rawJson());
        });
        return recordings;
    }
}
