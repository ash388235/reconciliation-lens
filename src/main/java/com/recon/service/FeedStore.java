package com.recon.service;

import com.recon.engine.FeedConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** Saved feed definitions (name, delimiter, keys, column rules) kept as JSON files. */
@Service
public class FeedStore {
    private final Path dir;
    private final JsonMapper json;

    public FeedStore(@Value("${recon.work-dir}") String workDir, JsonMapper json) throws IOException {
        this.dir = Path.of(workDir, "feeds").toAbsolutePath();
        this.json = json;
        Files.createDirectories(dir);
    }

    private Path file(String name) {
        String safe = name.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty()) throw new IllegalArgumentException("Feed name is required");
        return dir.resolve(safe + ".json");
    }

    public synchronized List<FeedConfig> list() throws IOException {
        List<FeedConfig> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.filter(f -> f.toString().endsWith(".json")).toList())
                out.add(json.readValue(p.toFile(), FeedConfig.class));
        }
        out.sort(Comparator.comparing(f -> f.name == null ? "" : f.name.toLowerCase()));
        return out;
    }

    public synchronized FeedConfig save(FeedConfig cfg) {
        if (cfg.name == null || cfg.name.isBlank()) throw new IllegalArgumentException("Feed name is required");
        json.writerWithDefaultPrettyPrinter().writeValue(file(cfg.name).toFile(), cfg);
        return cfg;
    }

    public synchronized boolean exists(String name) { return Files.exists(file(name)); }

    public synchronized void delete(String name) throws IOException { Files.deleteIfExists(file(name)); }
}
