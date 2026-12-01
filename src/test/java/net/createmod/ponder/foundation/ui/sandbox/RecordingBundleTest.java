package net.createmod.ponder.foundation.ui.sandbox;

import com.google.gson.JsonObject;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RecordingBundleTest {
    private static final String FIRST = "a".repeat(64);
    private static final String SECOND = "b".repeat(64);
    private static final String ENVIRONMENT = "e".repeat(64);
    @TempDir Path root;

    @Test
    void publishedSceneContainsOnlyReferencedFilesAndExtractsOneDemo() throws Exception {
        Path source = recording("first", 4);
        Files.writeString(source.resolve("options.txt"), "private");
        Path zip = root.resolve("scene.zip");
        JsonObject appearance = new JsonObject();
        appearance.addProperty("language", "zh_cn");
        RecordingBundle.write(zip, "ponder:furnace", ENVIRONMENT, appearance,
            Map.of(FIRST, source, SECOND, recording("second", 9)));
        RecordingBundle.Index index = RecordingBundle.readIndex(zip);
        assertEquals("ponder:furnace", index.scene());
        assertEquals(ENVIRONMENT, index.environment());
        assertEquals(appearance, index.appearance());
        assertEquals(Set.of(FIRST, SECOND), index.demoIds());
        long modified = Files.getLastModifiedTime(zip).toMillis();
        RecordingBundle.verify(index, FIRST);
        assertEquals(modified, Files.getLastModifiedTime(zip).toMillis());
        try (ZipFile archive = new ZipFile(zip.toFile())) {
            assertEquals(5, archive.size());
        }
        Path extracted = Files.createDirectory(root.resolve("extracted"));
        RecordingBundle.extract(index, SECOND, extracted);
        assertEquals(9, RecordingFrames.read(extracted).frame(0).width());
        assertFalse(Files.exists(extracted.resolve("options.txt")));
        assertThrows(IOException.class, () -> RecordingBundle.extract(index, SECOND, extracted));
    }

    @Test
    void corruptSourceLeavesPreviousArchiveIntact() throws Exception {
        Path zip = root.resolve("scene.zip");
        Path source = recording("source", 4);
        RecordingBundle.write(zip, "test:scene", ENVIRONMENT, new JsonObject(), Map.of(FIRST, source));
        byte[] original = Files.readAllBytes(zip);
        Files.writeString(source.resolve("images/0.png"), "broken");
        assertThrows(IOException.class, () ->
            RecordingBundle.write(zip, "test:scene", ENVIRONMENT, new JsonObject(), Map.of(FIRST, source)));
        assertArrayEquals(original, Files.readAllBytes(zip));
    }

    @Test
    void rejectsChangedFrameBytesAndUnsafeArchiveNames() throws Exception {
        Path zip = root.resolve("scene.zip");
        RecordingBundle.write(zip, "test:scene", ENVIRONMENT, new JsonObject(), Map.of(FIRST, recording("src", 4)));
        for (boolean addUnsafeEntry : new boolean[] { false, true }) {
            Path changed = root.resolve("altered-" + addUnsafeEntry + ".zip");
            try (ZipFile input = new ZipFile(zip.toFile());
                 ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(changed))) {
                for (var entry : input.stream().toList()) {
                    output.putNextEntry(new ZipEntry(entry.getName()));
                    if (entry.getName().endsWith(".png") && !addUnsafeEntry) {
                        output.write(Files.readAllBytes(recording("replacement", 7).resolve("images/0.png")));
                    } else {
                        try (var data = input.getInputStream(entry)) { data.transferTo(output); }
                    }
                    output.closeEntry();
                }
                if (addUnsafeEntry) {
                    output.putNextEntry(new ZipEntry("recordings/" + FIRST + "/../outside.png"));
                    output.write(1);
                    output.closeEntry();
                }
            }
            if (addUnsafeEntry) {
                assertThrows(IOException.class, () -> RecordingBundle.readIndex(changed));
            } else {
                var index = RecordingBundle.readIndex(changed);
                assertThrows(IOException.class, () -> RecordingBundle.verify(index, FIRST));
                Path staging = Files.createDirectory(root.resolve("staging"));
                assertThrows(IOException.class, () -> RecordingBundle.extract(index, FIRST, staging));
            }
        }
    }

    private Path recording(String name, int width) throws IOException {
        Path source = Files.createDirectory(root.resolve(name));
        Path images = Files.createDirectory(source.resolve("images"));
        ImageIO.write(new BufferedImage(width, 2, BufferedImage.TYPE_INT_ARGB), "png", images.resolve("0.png").toFile());
        Files.writeString(source.resolve("frames.json"),
            "{\"duration\":2,\"frames\":[{\"tick\":0,\"file\":\"images/0.png\"},{\"tick\":1,\"file\":\"images/0.png\"}]}");
        return source;
    }
}
