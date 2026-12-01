package net.createmod.ponder.foundation.ui.sandbox;

import com.google.gson.JsonObject;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import net.createmod.ponder.foundation.registration.RecordingSceneIndex;
import net.minecraft.util.ResourceLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RecordingAuthoringTest {
    @TempDir Path game;
    private final ResourceLocation scene = new ResourceLocation("test:machine");
    private final JsonObject demo = new JsonObject();
    private final List<RecordingAuthoring.Message> messages = new ArrayList<>();

    private SandboxProfile profile() {
        return new SandboxProfile(game, game, List.of(), "test", "zh_cn", 2, false, 1280, 720, "");
    }

    private void run(boolean export) throws Exception {
        messages.clear();
        var catalog = new RecordingSceneIndex.Catalog(Map.of(scene, List.of(demo, demo)), Map.of());
        new RecordingAuthoring(profile(), catalog, messages::add, new SandboxRecordings(), () -> true).run(export);
    }

    private boolean has(String suffix) {
        return messages.stream().anyMatch(message -> message.key().equals("ponder.recordings." + suffix));
    }

    private Path prepare() throws Exception {
        Path dir = Files.createDirectory(game.resolve("example-frames"));
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB), "png", dir.resolve("0.png").toFile());
        Files.writeString(dir.resolve("frames.json"), "{\"duration\":1,\"frames\":[{\"tick\":0,\"file\":\"0.png\"}]}");
        return dir;
    }

    @Test void checkDoesNotCreateFilesEvenWhenAllRecordingsAreMissing() throws Exception {
        run(false);
        assertTrue(has("missing"));
        try (var listing = Files.list(game)) { assertEquals(0, listing.count()); }
    }

    @Test void matchingInstalledDemoWithDifferentSceneIsReusedAndReexportResumes() throws Exception {
        var profile = profile();
        var keys = profile.fingerprints();
        String id = SandboxRecordings.id(demo);
        Path installed = game.resolve("ponder-recordings/another.zip");
        RecordingBundle.write(installed, "other:shared", keys.portable(), profile.appearance(), Map.of(id, prepare()));
        run(false);
        assertTrue(has("installed"));
        assertFalse(Files.exists(game.resolve("ponder-gui-cache")));
        run(true);
        assertTrue(has("exported"));
        Path zip = SandboxRecordings.exportPath(installed.getParent().resolve("exports"), scene, keys.portable());
        RecordingBundle.verify(RecordingBundle.readIndex(zip), id);
        long modified = Files.getLastModifiedTime(zip).toMillis();
        run(true);
        assertTrue(has("skipped"));
        assertEquals(modified, Files.getLastModifiedTime(zip).toMillis());
        assertFalse(Files.exists(game.resolve("ponder-gui-cache/timings")));
    }

    @Test void damagedArchiveCannotHideLocalOnlyStatusOrGetRewrittenByCheck() throws Exception {
        var profile = profile();
        String id = SandboxRecordings.id(demo);
        var target = SandboxRecordings.generation(game.resolve("ponder-gui-cache"), id, profile.fingerprints().local());
        Files.createDirectories(target.getParent());
        Files.move(prepare(), target);
        Path zip = game.resolve("ponder-recordings/broken.zip");
        Files.createDirectories(zip.getParent());
        Files.writeString(zip, "broken");
        run(false);
        assertTrue(has("local"));
        assertTrue(has("damaged"));
        assertEquals("broken", Files.readString(zip));
        assertFalse(Files.exists(zip.getParent().resolve("exports")));
    }
}
