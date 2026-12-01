package net.createmod.ponder.foundation.ui.sandbox.worker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SandboxBatchTest {
    @TempDir Path root;

    @Test
    void readsIndependentTaskDirectoriesInManifestOrderAndRejectsReusedWorlds() throws Exception {
        Path first = Files.createDirectory(root.resolve("0"));
        Path next = Files.createDirectory(root.resolve("1"));
        Files.writeString(first.resolve("job.json"), "{}");
        Files.writeString(next.resolve("job.json"), "{}");
        assertEquals(List.of(root), SandboxBatch.read(root));
        SandboxBatch.write(root, List.of(next, first));
        assertEquals(List.of(next.toRealPath(), first.toRealPath()), SandboxBatch.read(root));
        assertThrows(IOException.class, () -> SandboxBatch.write(root, List.of(first, first)));
        Files.writeString(root.resolve("batch.txt"), "../unexpected\n");
        assertThrows(IOException.class, () -> SandboxBatch.read(root));
    }
}
