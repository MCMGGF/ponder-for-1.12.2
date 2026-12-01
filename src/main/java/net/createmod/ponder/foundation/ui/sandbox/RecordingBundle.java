package net.createmod.ponder.foundation.ui.sandbox;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** A portable scene contains only frame manifests and their referenced images. */
final class RecordingBundle {
    private static final String INDEX = "bundle.json";
    private static final String FORMAT = "ponder-gui-recordings";
    private static final Pattern HASH = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern COMPONENT = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,127}");
    private static final Pattern DEVICE = Pattern.compile("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?");
    private static final int MAX_INDEX = 256 * 1024;
    private static final int MAX_ENTRIES = 65535;
    private static final long MAX_TOTAL = 512L * 1024 * 1024;

    record Index(Path zip, String scene, String environment, JsonObject appearance, Map<String, String> digests) {
        Set<String> demoIds() { return digests.keySet(); }
    }

    private RecordingBundle() {}

    static void write(Path zip, String scene, String environment, JsonObject appearance,
                      Map<String, Path> recordings) throws IOException {
        validateIdentity(scene, environment);
        if (recordings.isEmpty() || recordings.size() > 256) throw new IOException("Invalid number of GUI demos");
        JsonObject index = new JsonObject();
        index.addProperty("format", FORMAT);
        index.addProperty("version", 1);
        index.addProperty("scene", scene);
        index.addProperty("environment", environment);
        index.add("appearance", appearance);
        JsonObject digests = new JsonObject();
        index.add("recordings", digests);

        Path parent = Files.createDirectories(zip.toAbsolutePath().getParent());
        Path partial = Files.createTempFile(parent, ".recording-", ".tmp");
        try {
            try (ZipOutputStream archive = new ZipOutputStream(Files.newOutputStream(partial))) {
                long total = 0;
                int count = 1;
                for (var demo : new TreeMap<>(recordings).entrySet()) {
                    requireHash(demo.getKey());
                    Path root = demo.getValue().toRealPath();
                    Set<String> names = referencedFiles(root);
                    count += names.size();
                    if (count > MAX_ENTRIES) throw new IOException("Too many recording files");
                    MessageDigest digest = SandboxRecordings.digest();
                    for (String name : names) {
                        Path file = root.resolve(name).toRealPath();
                        if (!file.startsWith(root) || !Files.isRegularFile(file)) throw new IOException("Invalid source frame");
                        long size = Files.size(file);
                        total += checkedSize(name, size);
                        if (total > MAX_TOTAL) throw new IOException("Recording bundle too large");
                        archive.putNextEntry(new ZipEntry("recordings/" + demo.getKey() + "/" + name));
                        try (InputStream input = Files.newInputStream(file)) {
                            copy(input, archive, digest, name, size);
                        }
                        archive.closeEntry();
                    }
                    RecordingFrames.read(root);
                    digests.addProperty(demo.getKey(), HexFormat.of().formatHex(digest.digest()));
                }
                byte[] metadata = new GsonBuilder().setPrettyPrinting().create().toJson(index).getBytes(StandardCharsets.UTF_8);
                if (metadata.length > MAX_INDEX) throw new IOException("Oversized GUI bundle metadata");
                archive.putNextEntry(new ZipEntry(INDEX));
                archive.write(metadata);
                archive.closeEntry();
            }
            readIndex(partial);
            Files.move(partial, zip, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(partial);
        }
    }

    static Index readIndex(Path zip) throws IOException {
        try (ZipFile file = open(zip)) {
            return index(zip, file);
        }
    }

    /** Caller owns the empty staging directory, including cleanup on failure and final publication. */
    static void extract(Index expected, String demoId, Path staging) throws IOException {
        if (!expected.demoIds().contains(demoId)) throw new IOException("GUI demo absent from bundle");
        if (!Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing recording staging directory");
        try (var entries = Files.list(staging)) {
            if (entries.findAny().isPresent()) throw new IOException("Recording staging directory is occupied");
        }
        read(expected, demoId, staging, true);
    }

    static void verify(Index expected, String demoId) throws IOException {
        try (var archive = java.nio.file.FileSystems.newFileSystem(expected.zip(), Map.of())) {
            read(expected, demoId, archive.getPath("/recordings", demoId), false);
        }
    }

    private static void read(Index expected, String demoId, Path staging, boolean extract) throws IOException {
        try (ZipFile zip = open(expected.zip())) {
            Index actual = index(expected.zip(), zip);
            if (!expected.equals(actual)) throw new IOException("GUI recording bundle changed during import");
            String prefix = "recordings/" + demoId + "/";
            Map<String, ZipEntry> files = new TreeMap<>();
            zip.stream().filter(entry -> entry.getName().startsWith(prefix))
                .forEach(entry -> files.put(entry.getName().substring(prefix.length()), entry));
            MessageDigest digest = SandboxRecordings.digest();
            for (var entry : files.entrySet()) {
                Path output = staging.resolve(entry.getKey());
                if (extract) Files.createDirectories(output.getParent());
                try (InputStream input = zip.getInputStream(entry.getValue());
                     OutputStream out = extract ? Files.newOutputStream(output, StandardOpenOption.CREATE_NEW) : OutputStream.nullOutputStream()) {
                    copy(input, out, digest, entry.getKey(), entry.getValue().getSize());
                }
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(expected.digests().get(demoId)))
                throw new IOException("GUI recording checksum mismatch");
            if (!referencedFiles(staging).equals(files.keySet())) throw new IOException("GUI recording file list mismatch");
            RecordingFrames.read(staging);
        }
    }

    private static ZipFile open(Path path) throws IOException {
        if (!Files.isRegularFile(path) || Files.size(path) > MAX_TOTAL + 64L * 1024 * 1024)
            throw new IOException("Invalid GUI recording archive");
        return new ZipFile(path.toFile());
    }

    private static Index index(Path path, ZipFile zip) throws IOException {
        ZipEntry header = zip.getEntry(INDEX);
        if (zip.size() > MAX_ENTRIES || header == null || header.getSize() < 1 || header.getSize() > MAX_INDEX)
            throw new IOException("Invalid GUI recording bundle index");
        JsonObject json;
        try (InputStream input = zip.getInputStream(header)) {
            byte[] bytes = input.readNBytes(MAX_INDEX + 1);
            if (bytes.length != header.getSize()) throw new IOException("Invalid GUI recording index size");
            json = parse(bytes);
        }
        try {
            if (!FORMAT.equals(json.get("format").getAsString()) || !"1".equals(json.get("version").toString()))
                throw new IOException("Unsupported GUI recording bundle version");
            String scene = json.get("scene").getAsString();
            String environment = json.get("environment").getAsString();
            validateIdentity(scene, environment);
            JsonObject appearance = json.get("appearance").getAsJsonObject();
            Map<String, String> digests = new TreeMap<>();
            for (var entry : json.getAsJsonObject("recordings").entrySet()) {
                String value = entry.getValue().getAsString();
                requireHash(entry.getKey());
                requireHash(value);
                digests.put(entry.getKey(), value);
            }
            if (digests.isEmpty() || digests.size() > 256) throw new IOException("Invalid number of GUI demos");
            Set<String> manifests = new HashSet<>();
            Set<String> archiveNames = new HashSet<>();
            long total = 0;
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!archiveNames.add(name.toLowerCase(Locale.ROOT))) throw new IOException("Duplicate GUI bundle entry");
                if (INDEX.equals(name)) continue;
                String[] parts = name.split("/", 3);
                if (parts.length != 3 || !parts[0].equals("recordings") || !digests.containsKey(parts[1]))
                    throw new IOException("Unexpected GUI bundle entry");
                validateName(parts[2]);
                if (parts[2].equals("frames.json")) manifests.add(parts[1]);
                total += checkedSize(parts[2], entry.getSize());
                if (total > MAX_TOTAL) throw new IOException("Recording bundle too large");
            }
            if (!manifests.equals(digests.keySet())) throw new IOException("Missing recording frame manifest");
            return new Index(path, scene, environment, appearance, Map.copyOf(digests));
        } catch (RuntimeException malformed) {
            throw new IOException("Malformed GUI recording bundle index", malformed);
        }
    }

    static Set<String> referencedFiles(Path directory) throws IOException {
        Path root = directory.toRealPath();
        Path manifest = root.resolve("frames.json").toRealPath();
        if (!manifest.startsWith(root)) throw new IOException("Invalid GUI frame manifest path");
        checkedSize("frames.json", Files.size(manifest));
        JsonObject json = parse(Files.readAllBytes(manifest));
        Set<String> names = new TreeSet<>();
        names.add("frames.json");
        try {
            var frames = json.getAsJsonArray("frames");
            if (frames.size() < 1 || frames.size() > 24000) throw new IOException("Invalid recording duration");
            for (var frame : frames) {
                String name = frame.getAsJsonObject().get("file").getAsString();
                validateName(name);
                names.add(name);
            }
        } catch (RuntimeException malformed) {
            throw new IOException("Malformed GUI frame list", malformed);
        }
        return names;
    }

    private static JsonObject parse(byte[] bytes) throws IOException {
        try {
            return new JsonParser().parse(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (RuntimeException invalid) {
            throw new IOException("Malformed GUI recording metadata", invalid);
        }
    }

    private static void validateIdentity(String scene, String environment) throws IOException {
        if (scene == null || scene.isBlank() || scene.length() > 512 || scene.chars().anyMatch(Character::isISOControl))
            throw new IOException("Invalid recording scene");
        requireHash(environment);
    }

    private static void requireHash(String hash) throws IOException {
        if (hash == null || !HASH.matcher(hash).matches()) throw new IOException("Invalid GUI recording hash");
    }

    private static void validateName(String name) throws IOException {
        if (name.equals("frames.json")) return;
        if (name.length() > 512 || !name.endsWith(".png")) throw new IOException("Unexpected recording filename");
        for (String segment : name.split("/", -1))
            if (!COMPONENT.matcher(segment).matches() || segment.endsWith(".") || DEVICE.matcher(segment).matches())
                throw new IOException("Invalid recording filename");
    }

    private static long checkedSize(String name, long size) throws IOException {
        long limit = name.equals("frames.json") ? 4L * 1024 * 1024 : 64L * 1024 * 1024;
        if (size < 1 || size > limit) throw new IOException("Invalid recording entry size");
        return size;
    }

    // Frame names sort lexicographically. Length prefixes bind both the name and contents to the digest.
    private static void copy(InputStream input, OutputStream output, MessageDigest digest, String name, long size) throws IOException {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(12).putInt(nameBytes.length).putLong(size).array());
        digest.update(nameBytes);
        try (DigestInputStream data = new DigestInputStream(input, digest)) {
            byte[] buffer = new byte[32768];
            long remaining = size;
            while (remaining > 0) {
                int read = data.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) throw new IOException("Truncated GUI recording file");
                output.write(buffer, 0, read);
                remaining -= read;
            }
            if (data.read() >= 0) throw new IOException("GUI recording file exceeds declared size");
        }
    }
}
