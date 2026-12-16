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
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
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

    /** Finds a version by its id ("招募 Big Picture v1") or, when only a session name is given, its latest version. */
    public Optional<Version> version(String idOrName) {
        if (idOrName == null) return Optional.empty();
        String key = idOrName.trim();
        if (versions.containsKey(key)) return Optional.of(versions.get(key));
        return versions.values().stream()
                .filter(v -> v.sessionName != null && v.sessionName.equals(key))
                .max(Comparator.comparingInt(v -> v.number));
    }

    public int nextVersionNumber(String sessionName) {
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
