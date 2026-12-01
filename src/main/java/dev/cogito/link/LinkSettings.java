package dev.cogito.link;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.cogito.CogitoMod;
import dev.cogito.Config;
import dev.cogito.bot.J;
import dev.cogito.llm.LlmSettings;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The link's settings. Whoever runs the server at that address can give this game goals, so the address and the token
 * are kept like the model keys: in the user's own settings folder, never in the game folder, so sharing an instance
 * never shares them. Every game folder on the computer uses that one folder, so each has an entry of its own, by the
 * instance id kept in {@code <game>/cogito/link/instance.json}.
 */
public final class LinkSettings {
    /**
     * @param goals     the server may give, change and cancel goals; reading the state is always allowed
     * @param shareChat other players' chat goes to the server too
     * @param blueprints the server may put blueprint files into {@code <game>/cogito/blueprints}, and nowhere else
     */
    public record Settings(boolean enabled, String url, String token, String name, String certSha256,
                           boolean shareChat, boolean goals, boolean blueprints) {
        public static Settings defaults() {
            return new Settings(false, "", "", "", "", false, true, true);
        }

        /** What the server may do, as the protocol names it. */
        public Set<String> scopes() {
            Set<String> out = new LinkedHashSet<>();
            out.add("observe");
            if (goals) {
                out.add("goals");
            }
            if (blueprints) {
                out.add("blueprints");
            }
            if (shareChat) {
                out.add("chat");
            }
            return out;
        }

        @Override
        public String toString() {
            return "Settings[enabled=" + enabled + ", url=" + url + ", token=" + LlmSettings.hint(token) + "]";
        }
    }

    private static final String FILE = "link.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String ID_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static String instanceId;

    private LinkSettings() {}

    public static Path file() {
        return LlmSettings.DIR.resolve(FILE);
    }

    /**
     * This game folder's id, made on first use. The folder's path and this computer's id are kept beside it: a copy of
     * the folder, elsewhere on this computer or at the same path on another one, gets a new id, so two copies never take
     * each other's place on a server, and the copy starts with the link off. A new id also starts a new event log: the
     * events and numbers in the copied one belong to the original instance.
     */
    public static synchronized String instanceId() {
        if (instanceId != null) {
            return instanceId;
        }
        Path dir = Config.home().resolve("link");
        Path file = dir.resolve("instance.json");
        String here = Config.home().toAbsolutePath().normalize().toString();
        String machine = machineId();
        JsonObject saved = null;
        if (Files.exists(file)) {
            try {
                saved = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            } catch (IOException | RuntimeException e) {
                CogitoMod.LOG.warn("Could not read {}: {}", file, e.toString());
            }
        }
        String id = saved == null ? null : J.str(saved, "id", null);
        if (id != null && id.matches("ci-[a-z0-9]{10}")) {
            String savedMachine = J.str(saved, "machine", null);
            if (samePlace(here, J.str(saved, "game_dir", null))
                    && (savedMachine == null || machine == null || savedMachine.equals(machine))) {
                instanceId = id;
                if (savedMachine == null && machine != null) {
                    write(file, id, here, machine); // written before computers were told apart: adopt this one
                }
                return id;
            }
            // Positively another place: a copy. Its event log belongs to the original instance.
            instanceId = randomId("ci-");
            for (String name : new String[] {"outbox.json", "state.json"}) {
                try {
                    Files.deleteIfExists(dir.resolve(name));
                } catch (IOException e) {
                    CogitoMod.LOG.warn("Could not remove the copied {}: {}", dir.resolve(name), e.toString());
                }
            }
            CogitoMod.LOG.info("This game folder was copied or moved, so it is a new link instance: {}", instanceId);
        } else {
            // No usable file: a first start, or one cut off or held open by another program. That is no sign of a copy,
            // so the event log is kept, and the id this folder had is taken back from the settings when they name it.
            String known = Files.exists(file) ? idFromSettings(here) : null;
            instanceId = known != null ? known : randomId("ci-");
            if (known != null) {
                CogitoMod.LOG.info("Recovered this game folder's link instance id {} from {}", known, file());
            }
        }
        write(file, instanceId, here, machine);
        return instanceId;
    }

    /** Whether two spellings of a game folder are the same folder: Windows ignores case, and links lead to one place. */
    private static boolean samePlace(String here, String saved) {
        if (saved == null) {
            return false;
        }
        if (here.equals(saved) || (File.separatorChar == '\\' && here.equalsIgnoreCase(saved))) {
            return true;
        }
        try {
            return Path.of(here).toRealPath().equals(Path.of(saved).toRealPath());
        } catch (IOException | RuntimeException e) {
            return false; // the saved folder is gone or unreadable: not this one
        }
    }

    /** The id whose settings entry was saved for this folder, if any. */
    private static String idFromSettings(String here) {
        try {
            if (!Files.exists(file())) {
                return null;
            }
            JsonObject root = JsonParser.parseString(Files.readString(file())).getAsJsonObject();
            if (root.get("instances") instanceof JsonObject instances) {
                for (String key : instances.keySet()) {
                    if (key.matches("ci-[a-z0-9]{10}") && instances.get(key) instanceof JsonObject entry
                            && samePlace(here, J.str(entry, "game_dir", null))) {
                        return key;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            CogitoMod.LOG.warn("Could not read {}: {}", file(), e.toString());
        }
        return null;
    }

    private static void write(Path file, String id, String gameDir, String machine) {
        try {
            Files.createDirectories(file.getParent());
            JsonObject row = J.obj("id", id, "game_dir", gameDir);
            if (machine != null) {
                row.addProperty("machine", machine);
            }
            EventLog.writeAtomically(file, GSON.toJson(row));
        } catch (IOException e) {
            CogitoMod.LOG.warn("Could not write {}: {}", file, e.toString());
        }
    }

    /**
     * A random id for this computer, kept in the user settings folder, which a copied game folder does not carry along.
     * Null when it can be neither read nor made; the copy check then goes by the folder's path alone.
     */
    private static String machineId() {
        Path file = LlmSettings.DIR.resolve("machine.json");
        try {
            if (Files.exists(file)) {
                String id = J.str(JsonParser.parseString(Files.readString(file)).getAsJsonObject(), "id", null);
                if (id != null && id.matches("m-[a-z0-9]{10}")) {
                    return id;
                }
            }
            String id = randomId("m-");
            Files.createDirectories(LlmSettings.DIR);
            EventLog.writeAtomically(file, GSON.toJson(J.obj("id", id)));
            return id;
        } catch (IOException | RuntimeException e) {
            CogitoMod.LOG.warn("Could not read or write {}: {}", file, e.toString());
            return null;
        }
    }

    private static String randomId(String prefix) {
        SecureRandom random = new SecureRandom();
        StringBuilder id = new StringBuilder(prefix);
        for (int i = 0; i < 10; i++) {
            id.append(ID_CHARS.charAt(random.nextInt(ID_CHARS.length())));
        }
        return id.toString();
    }

    /** This instance's settings, or the defaults (link off) when it has none. */
    public static Settings get() {
        try {
            if (!Files.exists(file())) {
                return Settings.defaults();
            }
            JsonObject root = JsonParser.parseString(Files.readString(file())).getAsJsonObject();
            if (!(root.get("instances") instanceof JsonObject instances) || !(instances.get(instanceId()) instanceof JsonObject mine)) {
                return Settings.defaults();
            }
            return new Settings(J.bool(mine, "enabled", false), J.str(mine, "url", ""), J.str(mine, "token", ""),
                    J.str(mine, "name", ""), J.str(mine, "cert_sha256", ""),
                    J.bool(mine, "share_chat", false), J.bool(mine, "goals", true), J.bool(mine, "blueprints", true));
        } catch (IOException | RuntimeException e) {
            CogitoMod.LOG.warn("Could not read {}: {}", file(), e.toString());
            return Settings.defaults();
        }
    }

    /** Saves this instance's entry and keeps the others'. The file is private to the user, as the model keys are. */
    public static synchronized void save(Settings settings) throws IOException {
        JsonObject root = new JsonObject();
        if (Files.exists(file())) {
            try {
                root = JsonParser.parseString(Files.readString(file())).getAsJsonObject();
            } catch (RuntimeException e) {
                CogitoMod.LOG.warn("{} could not be read and is replaced: {}", file(), e.toString());
                root = new JsonObject();
            }
        }
        JsonObject instances = root.get("instances") instanceof JsonObject existing ? existing : new JsonObject();
        JsonObject mine = J.obj("enabled", settings.enabled(), "url", settings.url().strip(), "token", settings.token(),
                "name", settings.name().strip(),
                "cert_sha256", settings.certSha256().strip(), "share_chat", settings.shareChat(), "goals", settings.goals(),
                "blueprints", settings.blueprints(),
                "game_dir", Config.home().toAbsolutePath().normalize().toString());
        instances.add(instanceId(), mine);
        root.add("instances", instances);
        byte[] bytes = GSON.toJson(root).getBytes(StandardCharsets.UTF_8);
        Path temp = LlmSettings.DIR.resolve(FILE + ".tmp");
        if (LlmSettings.DIR.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            // Private from the first byte: a file made with the usual umask and narrowed afterwards could be read by
            // another user in between. If that cannot be done, the save fails rather than leaving the token readable.
            if (!Files.exists(LlmSettings.DIR)) {
                Files.createDirectories(LlmSettings.DIR, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            }
            Files.deleteIfExists(temp);
            try (SeekableByteChannel out = Files.newByteChannel(temp, EnumSet.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    out.write(buffer);
                }
            }
        } else {
            // Windows: the folder under the user's profile is already private to them.
            Files.createDirectories(LlmSettings.DIR);
            Files.write(temp, bytes);
        }
        Files.move(temp, file(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
