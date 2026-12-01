package net.createmod.ponder.client;

import com.google.gson.JsonObject;
import java.util.List;
import net.createmod.ponder.foundation.PonderStoryBoardEntry;
import net.createmod.ponder.foundation.registration.PonderLocalization;
import net.createmod.ponder.foundation.registration.PonderSceneRegistry;
import net.createmod.ponder.foundation.registration.RecordingSceneIndex;
import net.createmod.ponder.foundation.ui.sandbox.SandboxRecordings;
import net.minecraft.command.CommandException;
import net.minecraft.init.Bootstrap;
import net.minecraft.util.ResourceLocation;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RecordingExportCommandTest {
    @Test
    void actualSceneIdExposesAllCompiledDemosUntilResourceRefresh() throws Exception {
        Bootstrap.register();
        var command = new AuthoringClientCommand(null);
        var sceneId = new ResourceLocation("example", "machine_actions");
        var schematic = new ResourceLocation("ponder_authoring", "other_schematic");
        var demo = new JsonObject();
        demo.addProperty("source", "first");
        var second = new JsonObject();
        second.addProperty("source", "second");
        try {
            var entry = new PonderStoryBoardEntry((scene, util) -> {
                scene.title("machine_actions", "Machine actions");
                for (var recording : List.of(demo, second))
                    scene.getScene().createOverlayEvent(10).guiSnapshot(sceneId)
                        .setGuiSnapshotProvider(SandboxRecordings.onView(recording, 0));
            }, "example", schematic, new ResourceLocation("minecraft", "stone"));
            PonderSceneRegistry.compileScene(new PonderLocalization(), entry);
            assertEquals(List.of(demo, second), RecordingSceneIndex.definitions(sceneId, null));
            var third = new JsonObject();
            third.addProperty("source", "other_registration");
            var shared = new PonderStoryBoardEntry((scene, util) -> {
                scene.title("machine_actions", "Machine actions");
                for (var recording : List.of(second, third))
                    scene.getScene().createOverlayEvent(10).guiSnapshot(sceneId)
                        .setGuiSnapshotProvider(SandboxRecordings.onView(recording, 0));
            }, "example", schematic, new ResourceLocation("minecraft", "dirt"));
            PonderSceneRegistry.compileScene(new PonderLocalization(), shared);
            assertEquals(List.of(demo, second, third), RecordingSceneIndex.definitions(sceneId, null));
            assertTrue(RecordingSceneIndex.definitions(schematic, null).isEmpty());
            assertEquals(List.of(sceneId.toString()), command.getTabCompletions(null, null,
                new String[] { "recordings", "export", "example:machine_" }, null));
            assertEquals(List.of("export", "export-all"), command.getTabCompletions(null, null, new String[]{"recordings", "ex"}, null));
            assertEquals(List.of("check"), command.getTabCompletions(null, null, new String[]{"recordings", "ch"}, null));
            assertThrows(CommandException.class, () -> command.execute(null, null, new String[]{"recordings", "export", "invalid!"}));
        } finally {
            SandboxRecordings.requestRefresh();
        }
        assertTrue(RecordingSceneIndex.definitions(sceneId, null).isEmpty());
    }
}
