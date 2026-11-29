package net.createmod.ponder.foundation.ui.sandbox;

import com.google.gson.JsonObject;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.imageio.ImageIO;
import net.createmod.ponder.foundation.ui.PonderGuiSnapshotRegistry.SnapshotProvider;
import net.createmod.ponder.foundation.ui.PonderGuiSnapshotRegistry.Snapshot;
import net.createmod.ponder.foundation.ui.PonderGuiSnapshotRegistry.ResettableSnapshotProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RecordedGuiPlaybackTest {
    @TempDir Path root;

    @Test
    void activeRecordingWaitsForPublicationAndSeekingToHiddenFramesDoesNotBlockPlayback() throws Exception {
        var raw = new JsonObject();
        raw.addProperty("test", "cold-cache");
        String id = SandboxRecordings.id(raw);
        SnapshotProvider player = SandboxRecordings.onView(raw, 20);
        assertFalse(player.waitingForRecording());
        assertNull(player.provide(19));
        assertNotNull(player.provide(20));
        assertTrue(player.waitingForRecording());
        RecordedGuiPlayback.publish(id, generation("ready", 14, 24));
        assertFalse(player.waitingForRecording());
        assertNull(player.provide(26));
        assertEquals(14, player.provide(20).displayWidth);
    }

    @Test
    void requestsOnViewAfterTheOverlayStartsAndKeepsRecordedHiddenFramesHidden() throws Exception {
        String id = "on-view";
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        SnapshotProvider player = RecordedGuiPlayback.provider(id, 12, calls::incrementAndGet);
        assertNull(player.provide(Float.NaN));
        assertNull(player.provide(11));
        assertEquals(0, calls.get());
        player.provide(12);
        assertEquals(1, calls.get());
        RecordedGuiPlayback.publish(id, generation("view", 15, 21));
        assertEquals(15, player.provide(12).displayWidth);
        assertNull(player.provide(18));
        assertEquals(1, calls.get());
    }

    @Test
    void pendingPreviewReleasesItsScreenOnPublicationAndRetainsRecordingIdentity() throws Exception {
        var raw = new JsonObject();
        raw.addProperty("test", "native-preview");
        String id = SandboxRecordings.id(raw);
        raw.add("preview", new JsonObject());
        assertEquals(id, SandboxRecordings.id(raw));
        assertTrue(raw.has("preview"));

        var preview = new RecordedGuiPlayback.PendingPreview() {
            private int resets;

            @Override
            public Snapshot previewSnapshot(float tick, String statusKey) {
                assertEquals("ponder.sandbox.waiting", statusKey);
                return Snapshot.liveRenderer(192, 128, true, (x, y, width, height, currentTick, fade) -> { });
            }

            @Override
            public void reset() { resets++; }
        };
        SnapshotProvider player = SandboxRecordings.onView(raw, 20, preview);
        assertNull(player.provide(19));
        assertEquals(192, player.provide(25).displayWidth);
        assertTrue(player.waitingForRecording());
        RecordedGuiPlayback.publish(id, generation("preview-ready", 14, 24));
        assertFalse(player.waitingForRecording());
        assertEquals(24, player.provide(25).displayWidth);
        assertEquals(1, preview.resets);
        assertNull(player.provide(26));
        assertEquals(1, preview.resets);
    }

    @Test
    void publishedRecordingKeepsColdPreviewUntilFirstVisibleFrameOnly() throws Exception {
        var raw = new JsonObject();
        raw.addProperty("test", "leading-hidden-frames");
        String id = SandboxRecordings.id(raw);
        var preview = new RecordedGuiPlayback.PendingPreview() {
            private int resets;
            private String lastStatus;

            @Override
            public Snapshot previewSnapshot(float tick, String statusKey) {
                lastStatus = statusKey;
                return Snapshot.liveRenderer(192, 128, true, (x, y, width, height, currentTick, fade) -> { });
            }

            @Override
            public void reset() { resets++; }
        };
        SnapshotProvider cold = SandboxRecordings.onView(raw, 20, preview);
        SnapshotProvider seeking = SandboxRecordings.onView(raw, 20, preview);
        assertEquals(192, cold.provide(21).displayWidth);
        assertEquals(192, seeking.provide(21).displayWidth);
        assertTrue(cold.waitingForRecording());

        Path generation = generation("leading-hidden", 14, 24);
        Files.writeString(generation.resolve("frames.json"),
            """
            {"duration":10,"frames":[{"tick":0,"file":"frames/a.png","hidden":true},
             {"tick":5,"file":"frames/b.png"},{"tick":6,"file":"frames/a.png","hidden":true},
             {"tick":8,"file":"frames/b.png"}]}
            """);
        RecordedGuiPlayback.publish(id, generation);
        assertFalse(cold.waitingForRecording());
        assertEquals(192, cold.provide(24).displayWidth);
        assertEquals("ponder.sandbox.ready", preview.lastStatus);
        assertEquals(0, preview.resets);
        assertEquals(24, cold.provide(25).displayWidth);
        assertNull(cold.provide(26));
        assertNull(cold.provide(21));
        assertEquals(1, preview.resets);

        assertNull(seeking.provide(26));
        assertNull(seeking.provide(21));
        assertEquals(2, preview.resets);
        assertNull(SandboxRecordings.onView(raw, 20, preview).provide(21));
        assertEquals(2, preview.resets);
    }

    @Test
    void sparseFramesSeekInBothDirectionsAndHoldTheLastFrame() throws Exception {
        Path generation = generation("first", 11, 22);
        RecordedGuiPlayback.publish("seeking", generation);
        SnapshotProvider player = RecordedGuiPlayback.provider("seeking", 10);
        assertNull(player.provide(9));
        assertNull(player.provide(Float.NaN));
        assertEquals(11, player.provide(10).displayWidth);
        assertEquals(22, player.provide(15).displayWidth);
        assertEquals(11, player.provide(14.9F).displayWidth);
        assertNull(player.provide(17));
        assertEquals(22, player.provide(500).displayWidth);
    }

    @Test
    void activeViewPinsItsGenerationAcrossPublicationRemovalAndSeeking() throws Exception {
        String id = "generation-test";
        ResettableSnapshotProvider player = (ResettableSnapshotProvider) RecordedGuiPlayback.provider(id, 0);
        assertNull(player.provide(0));
        RecordedGuiPlayback.publish(id, generation("first", 11, 22));
        Path corrupt = generation("bad", 32, 64);
        Files.write(corrupt.resolve("frames/b.png"), new byte[] {0});
        assertThrows(IOException.class, () -> RecordedGuiPlayback.publish(id, corrupt));
        assertEquals(11, player.provide(0).displayWidth);
        RecordedGuiPlayback.publish(id, generation("second", 33, 44));
        assertEquals(22, player.provide(5).displayWidth);
        assertEquals(11, player.provide(0).displayWidth);
        assertEquals(44, RecordedGuiPlayback.provider(id, 0).provide(5).displayWidth);
        player.reset();
        assertEquals(33, player.provide(0).displayWidth);
        RecordedGuiPlayback.retain(Set.of("seeking"));
        assertEquals(44, player.provide(5).displayWidth);
        player.reset();
        assertNull(player.provide(0));
    }

    @Test
    void appearanceChangeReleasesPausedGenerationAndResolvesTheNewAppearanceAtTheSameTick() throws Exception {
        var raw = new JsonObject();
        raw.addProperty("test", "paused-appearance");
        String id = SandboxRecordings.id(raw);
        var player = (RecordedGuiPlayback) SandboxRecordings.onView(raw, 0);
        player.recordingDefinition().remove("test");
        assertEquals(id, SandboxRecordings.id(player.recordingDefinition()));
        RecordedGuiPlayback.publish(id, generation("old-appearance", 11, 22));
        assertEquals(22, player.provide(5).displayWidth);
        SandboxRecordings.requestRefresh();
        assertNotNull(player.provide(5));
        assertTrue(player.waitingForRecording());
        RecordedGuiPlayback.publish(id, generation("new-appearance", 33, 44));
        assertFalse(player.waitingForRecording());
        assertEquals(44, player.provide(5).displayWidth);
    }

    @Test
    void cacheAndMatchingPackagesArePublishedBeforeAnyMissingWorkerIsQueued() throws Exception {
        String local = "1".repeat(64), bundled = "2".repeat(64), missing = "3".repeat(64);
        String environment = "e".repeat(64);
        Path cache = root.resolve("ponder-gui-cache");
        Path localParent = Files.createDirectories(cache.resolve("recordings").resolve(local));
        Files.move(generation("cache", 14, 18), localParent.resolve(environment));
        var profile = new SandboxProfile(root, root, List.of(), "1.12.2", "en_us", 2, false, 1280, 720, "");
        Path packages = Files.createDirectories(root.resolve("ponder-recordings"));
        var sources = Map.of(bundled, generation("included", 27, 31));
        Files.writeString(packages.resolve("00-corrupt.zip"), "invalid");
        RecordingBundle.write(packages.resolve("01-other.zip"), "test:scene", "a".repeat(64), profile.appearance(), sources);
        RecordingBundle.write(packages.resolve("02-valid.zip"), "test:scene", environment, profile.appearance(), sources);
        Files.copy(packages.resolve("02-valid.zip"), packages.resolve("01-damaged.zip"));
        var indices = SandboxRecordings.discoverPackages(profile, environment);
        assertEquals(2, indices.get(bundled).size());
        Files.writeString(packages.resolve("01-damaged.zip"), "truncated after indexing");

        var scheduler = new SandboxRecordings();
        var demos = new LinkedHashMap<String, JsonObject>();
        for (String id : List.of(missing, bundled, local)) demos.put(id, new JsonObject());
        var requested = new ArrayList<String>();
        scheduler.resolveBeforeRecording(0, cache, new SandboxProfile.Fingerprints(environment, environment, environment), demos, indices, (id, definition) -> {
            assertEquals(14, RecordedGuiPlayback.provider(local, 0).provide(0).displayWidth);
            assertEquals(27, RecordedGuiPlayback.provider(bundled, 0).provide(0).displayWidth);
            requested.add(id);
        });
        assertEquals(List.of(missing), requested);
        assertTrue(Files.isRegularFile(cache.resolve("recordings").resolve(bundled).resolve(environment).resolve("frames.json")));
    }

    @Test
    void javaOnlyPackagesPreloadWithoutScriptsAndDamagedPackagesFallBackWhenActuallyViewed() throws Exception {
        String valid = "4".repeat(64), damaged = "5".repeat(64), environment = "6".repeat(64);
        var keys = new SandboxProfile.Fingerprints(environment, environment, environment);
        var scheduler = new SandboxRecordings();
        Path cache = root.resolve("cache");
        Path goodZip = root.resolve("good.zip"), badZip = root.resolve("bad.zip");
        RecordingBundle.write(goodZip, "test:java", environment, new JsonObject(), Map.of(valid, generation("good", 31, 32)));
        RecordingBundle.write(badZip, "test:bad", environment, new JsonObject(), Map.of(damaged, generation("bad", 41, 42)));
        var installed = Map.of(valid, List.of(RecordingBundle.readIndex(goodZip)), damaged, List.of(RecordingBundle.readIndex(badZip)));
        Files.writeString(badZip, "truncated after index scan");
        var requested = new ArrayList<String>();
        scheduler.resolveBeforeRecording(0, cache, keys, Map.of(), installed, (id, json) -> requested.add(id));
        assertTrue(requested.isEmpty());
        assertEquals(31, RecordedGuiPlayback.provider(valid, 0).provide(0).displayWidth);
        assertNull(RecordedGuiPlayback.provider(damaged, 0).provide(0));

        // An unrelated view refresh must preserve the already-published index without needing its archive again.
        Files.delete(goodZip);
        scheduler.resolveBeforeRecording(0, cache, keys, Map.of(damaged, new JsonObject()), installed,
            (id, json) -> requested.add(id));
        assertEquals(List.of(damaged), requested);
        assertEquals(32, RecordedGuiPlayback.provider(valid, 0).provide(5).displayWidth);
    }

    @Test
    void previousLocalFingerprintMigratesVerifiedFramesWithoutInvalidatingReaders() throws Exception {
        String id = "7".repeat(64), oldKey = "8".repeat(64), newKey = "9".repeat(64);
        var keys = new SandboxProfile.Fingerprints(newKey, newKey, oldKey);
        Path cache = root.resolve("cache");
        Path generations = Files.createDirectories(cache.resolve("recordings").resolve(id));
        Path legacy = Files.move(generation("legacy", 51, 52), generations.resolve(oldKey));
        Files.writeString(legacy.resolve("irrelevant"), "excluded");
        var scheduler = new SandboxRecordings();
        scheduler.resolveBeforeRecording(0, cache, keys, Map.of(id, new JsonObject()), Map.of(),
            (ignored, definition) -> fail("Legacy cache should avoid recording"));
        assertEquals(52, RecordedGuiPlayback.provider(id, 0).provide(5).displayWidth);
        assertTrue(Files.isRegularFile(legacy.resolve("frames/a.png")));
        assertTrue(Files.isRegularFile(generations.resolve(newKey).resolve("frames/a.png")));
        assertFalse(Files.exists(generations.resolve(newKey).resolve("irrelevant")));
    }

    private Path generation(String name, int firstWidth, int secondWidth) throws IOException {
        Path dir = Files.createDirectory(root.resolve(name));
        Path frames = Files.createDirectory(dir.resolve("frames"));
        ImageIO.write(new BufferedImage(firstWidth, 8, BufferedImage.TYPE_INT_ARGB), "png", frames.resolve("a.png").toFile());
        ImageIO.write(new BufferedImage(secondWidth, 8, BufferedImage.TYPE_INT_ARGB), "png", frames.resolve("b.png").toFile());
        Files.writeString(dir.resolve("frames.json"),
            """
            {"duration":10,"frames":[{"tick":0,"file":"frames/a.png"},{"tick":5,"file":"frames/b.png"},
             {"tick":6,"file":"frames/a.png","hidden":true},{"tick":8,"file":"frames/b.png"}]}
            """);
        return dir;
    }
}
