package ntou.soselab.chatops4msa.Service.EventStormingService.store;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.annotation.PostConstruct;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Session;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Step;
import ntou.soselab.chatops4msa.Service.EventStormingService.model.StormModel.Version;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps sessions and locked versions as JSON files under storming.data.dir (default ./storm-data),
 * and appends every bot action and human decision to actions.jsonl for the experiments.
 * No database is needed; swap this class for a JPA repository later if required.
 */
@Component
public class StormStore {

    private final Path dir;
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Version> versions = new ConcurrentHashMap<>();

    public StormStore(Environment env) {
        this.dir = Paths.get(env.getProperty("storming.data.dir", "storm-data"));
    }

    @PostConstruct
    void load() {
        try {
            Files.createDirectories(dir.resolve("sessions"));
            Files.createDirectories(dir.resolve("versions"));
            try (DirectoryStream<Path> files = Files.newDirectoryStream(dir.resolve("sessions"), "*.json")) {
                for (Path f : files) {
                    Session s = mapper.readValue(f.toFile(), Session.class);
                    sessions.put(s.id, s);
                }
            }
            try (DirectoryStream<Path> files = Files.newDirectoryStream(dir.resolve("versions"), "*.json")) {
                for (Path f : files) {
                    Version v = mapper.readValue(f.toFile(), Version.class);
                    versions.put(v.id, v);
                }
            }
            System.out.println("[Storm] loaded " + sessions.size() + " sessions, " + versions.size() + " versions");
        } catch (IOException e) {
            System.out.println("[Storm] could not load storm data: " + e.getMessage());
        }
    }

    public synchronized void save(Session session) {
        sessions.put(session.id, session);
        write(dir.resolve("sessions").resolve(safe(session.id) + ".json"), session);
    }

    public synchronized void save(Version version) {
        versions.put(version.id, version);
        write(dir.resolve("versions").resolve(safe(version.id) + ".json"), version);
    }

    /** Used when /storming undo reverts a /storming close. */
    public synchronized void deleteVersion(String id) {
        versions.remove(id);
        try {
            Files.deleteIfExists(dir.resolve("versions").resolve(safe(id) + ".json"));
        } catch (IOException e) {
            System.out.println("[Storm] could not delete version " + id + ": " + e.getMessage());
        }
    }

    public Optional<Session> byId(String id) {
        return Optional.ofNullable(sessions.get(id));
    }

    public Optional<Session> byThread(String threadId) {
        return sessions.values().stream().filter(s -> threadId != null && threadId.equals(s.threadId)).findFirst();
    }

    public List<Session> active() {
        return sessions.values().stream().filter(s -> s.step != Step.CLOSED).toList();
    }

    public List<Session> all() {
        return new ArrayList<>(sessions.values());
    }

    public List<Version> versions() {
        return new ArrayList<>(versions.values());
    }

    /** Finds a version by its id ("招募 Big Picture v1") or, when only a session name is given, its latest version. */
    public Optional<Version> version(String idOrName) {
        if (idOrName == null) return Optional.empty();
        String key = idOrName.trim();
        if (versions.containsKey(key)) return Optional.of(versions.get(key));
        return versions.values().stream()
                .filter(v -> v.sessionName != null && v.sessionName.equals(key))
                .max(Comparator.comparingInt(v -> v.number));
    }

    /** A new version, numbered after the earlier ones of that name ("招募 v2"): two sessions never get the same one. */
    public synchronized void saveNew(Version v) {
        v.number = nextVersionNumber(v.sessionName);
        v.id = v.sessionName + " v" + v.number;
        save(v);
    }

    private int nextVersionNumber(String sessionName) {
        return versions.values().stream()
                .filter(v -> sessionName.equals(v.sessionName))
                .mapToInt(v -> v.number).max().orElse(0) + 1;
    }

    /** Appends one line to actions.jsonl. Never pass tokens or secrets in detail. */
    public synchronized void log(String sessionId, String actor, String action, Map<String, Object> detail) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("at", System.currentTimeMillis());
        line.put("session", sessionId);
        line.put("actor", actor);
        line.put("action", action);
        line.put("detail", detail == null ? Map.of() : detail);
        try {
            Files.writeString(dir.resolve("actions.jsonl"), mapper.writer().without(SerializationFeature.INDENT_OUTPUT)
                            .writeValueAsString(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.out.println("[Storm] could not write action log: " + e.getMessage());
        }
    }

    public Path dataDir() {
        return dir;
    }

    /** What /storming reset would move away. */
    public record Contents(int sessions, int active, int versions, long actionLines, long llmCallLines) {
    }

    public synchronized Contents contents() {
        return new Contents(sessions.size(), active().size(), versions.size(), lines("actions.jsonl"), lines("llm-calls.jsonl"));
    }

    private long lines(String file) {
        Path f = dir.resolve(file);
        if (!Files.exists(f)) return 0;
        try (var s = Files.lines(f, StandardCharsets.UTF_8)) {
            return s.count();
        } catch (IOException | UncheckedIOException e) {
            return 0;
        }
    }

    /** Everything /storming reset moves: sessions, locked versions and both logs. Miro tokens are stored elsewhere. */
    static final List<String> CLEARED = List.of("sessions", "versions", "actions.jsonl", "llm-calls.jsonl");

    /**
     * /storming reset: moves every session, locked version and log into cleared/<date-time>/ and starts empty.
     * Nothing is deleted; to get it back, stop the bot and move the files back. Returns the folder they went to.
     */
    public synchronized Path clearAll() throws IOException {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path target = dir.resolve("cleared").resolve(stamp);
        for (int n = 2; Files.exists(target); n++) target = dir.resolve("cleared").resolve(stamp + "-" + n);
        Files.createDirectories(target);
        for (String name : CLEARED) {
            Path from = dir.resolve(name);
            if (Files.exists(from)) Files.move(from, target.resolve(name));
        }
        sessions.clear();
        versions.clear();
        Files.createDirectories(dir.resolve("sessions"));
        Files.createDirectories(dir.resolve("versions"));
        return target;
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    private void write(Path file, Object value) {
        try {
            mapper.writeValue(file.toFile(), value);
        } catch (IOException e) {
            System.out.println("[Storm] could not save " + file + ": " + e.getMessage());
        }
    }

    private static String safe(String id) {
        return id.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
    }
}
