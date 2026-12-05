package com.recon.template;

import com.recon.store.ResultStore;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.NoSuchFileException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Templates live in the result store (shared by every server): {@code _templates/t/<name>/v000001.json} (one file
 * per version, never overwritten) and {@code _templates/t/<name>/rules.json} (current explanation rules; their
 * history is in the audit log).
 */
@Service
public class TemplateStore {
    public static final String AREA = "_templates";
    private static final Pattern VERSION = Pattern.compile("t/([A-Za-z0-9._-]+)/v(\\d+)\\.json");

    private final ResultStore store;
    private final JsonMapper json;

    public TemplateStore(ResultStore store, JsonMapper json) {
        this.store = store;
        this.json = json.rebuild().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    }

    /** File-safe id of a template name. */
    public static String safe(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Template name is required");
        String s = name.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        if (s.startsWith(".")) s = "_" + s;
        if (s.length() > 100) s = s.substring(0, 100);
        return s;
    }

    private static String versionFile(String safe, int v) { return "t/" + safe + "/v" + String.format("%06d", v) + ".json"; }

    /** Versions of every template: safe name -> sorted version numbers. */
    public synchronized Map<String, List<Integer>> index() throws IOException {
        Map<String, List<Integer>> out = new TreeMap<>();
        for (String f : store.list(AREA, "t/")) {
            Matcher m = VERSION.matcher(f);
            if (m.matches()) out.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(Integer.parseInt(m.group(2)));
        }
        out.values().forEach(Collections::sort);
        return out;
    }

    public List<Integer> versions(String name) throws IOException {
        return index().getOrDefault(safe(name), List.of());
    }

    /** A version (0 or null = latest). */
    public Template get(String name, Integer version) throws IOException {
        List<Integer> vs = versions(name);
        if (vs.isEmpty()) throw new NoSuchElementException("No template " + name);
        int v = version == null || version <= 0 ? vs.get(vs.size() - 1) : version;
        if (!vs.contains(v)) throw new NoSuchElementException("Template " + name + " has no version " + v);
        try (InputStream in = store.open(AREA, versionFile(safe(name), v))) {
            return json.readValue(in, Template.class);
        }
    }

    /** Saves a new version (previous versions are kept). */
    public synchronized Template save(Template t) throws IOException {
        String s = safe(t.name);
        List<Integer> vs = versions(t.name);
        t.version = vs.isEmpty() ? 1 : vs.get(vs.size() - 1) + 1;
        try (OutputStream o = store.create(AREA, versionFile(s, t.version))) {
            o.write(json.writerWithDefaultPrettyPrinter().writeValueAsBytes(t));
        }
        return t;
    }

    /** Removes a template, its versions and rules (the audit log keeps the record). */
    public synchronized void delete(String name) throws IOException {
        String s = safe(name);
        if (versions(name).isEmpty()) throw new NoSuchElementException("No template " + name);
        for (String f : store.list(AREA, "t/" + s + "/")) store.delete(AREA, f);
    }

    public synchronized List<TemplateRule> rules(String name) throws IOException {
        try (InputStream in = store.open(AREA, "t/" + safe(name) + "/rules.json")) {
            return new ArrayList<>(json.readValue(in, new TypeReference<List<TemplateRule>>() {}));
        } catch (NoSuchFileException e) {
            return new ArrayList<>();
        }
    }

    public synchronized void saveRules(String name, List<TemplateRule> rules) throws IOException {
        try (OutputStream o = store.create(AREA, "t/" + safe(name) + "/rules.json")) {
            o.write(json.writerWithDefaultPrettyPrinter().writeValueAsBytes(rules));
        }
    }
}
