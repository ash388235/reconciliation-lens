package com.recon.service;

import com.recon.engine.DatasetReaders;
import com.recon.engine.DiffEngine;
import com.recon.engine.DiffResult;
import com.recon.engine.PartitionFiles;
import com.recon.engine.RowReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.NoSuchFileException;
import java.util.*;

/**
 * Full original rows (every column, including ignored ones) of a key, read back from the source data:
 * <ol>
 *   <li>{@code recon.source-cache=memory}: all rows of the feed side are loaded into memory on first lookup;</li>
 *   <li>source index: the job kept the engine's key-hash partitions, so only ONE partition is read;</li>
 *   <li>otherwise the original dataset is streamed again (upload, NAS path or S3 object).</li>
 * </ol>
 */
@Service
public class SourceLookup {
    private final JobRepository repo;
    private final SourceResolver sources;
    private final boolean memory;

    public SourceLookup(JobRepository repo, SourceResolver sources, @Value("${recon.source-cache:none}") String cache) {
        this.repo = repo;
        this.sources = sources;
        this.memory = "memory".equalsIgnoreCase(cache);
    }

    public Map<String, Object> lookup(ReconJob job, String feedId, String rawKey, String side) throws IOException {
        ReconSetup.Feed f = job.setup.feed(feedId);
        if (f == null) throw new NoSuchElementException("No feed " + feedId + " in this reconciliation");
        DiffResult r = job.result(feedId);
        if (r == null) throw new NoSuchElementException("Feed " + feedId + " has no result");
        boolean a = !"B".equalsIgnoreCase(side);
        ReconJob.FeedState fs = job.feedState(feedId);
        List<String> headers = new ArrayList<>(a ? r.headersA : r.headersB);
        if (r.allowDuplicateKeys && !headers.isEmpty() && DiffEngine.ROW_COUNT.equals(headers.get(headers.size() - 1)))
            headers.remove(headers.size() - 1);
        String s = a ? "a" : "b";
        ReconJob.SourceInfo info = a ? fs.baseline : fs.testrun;

        List<String[]> rows;
        String via;
        Boolean changed = null;
        String cacheKey = feedId + "/" + s;
        Map<String, List<String[]>> cached = job.sourceCache.get(cacheKey);
        if (cached != null) {
            rows = cached.getOrDefault(rawKey, List.of());
            via = "memory";
        } else if (memory) {
            Map<String, List<String[]>> all = loadAll(job, f, fs, s, headers, info);
            job.sourceCache.put(cacheKey, all);
            rows = all.getOrDefault(rawKey, List.of());
            via = "memory";
        } else if (fs.sourceIndex && fs.partitions > 0) {
            int p = DiffEngine.partitionOf(rawKey, fs.partitions);
            rows = new ArrayList<>();
            try (InputStream in = repo.openPartition(job.id, feedId, s, p)) {
                scan(new PartitionFiles.Reader(in), headers, f.config.keyColumns, rawKey, rows, !f.config.allowDuplicateKeys);
                via = "index";
            } catch (NoSuchFileException e) {
                changed = scanDataset(f, info, headers, rawKey, rows = new ArrayList<>());
                via = "dataset";
            }
        } else {
            rows = new ArrayList<>();
            changed = scanDataset(f, info, headers, rawKey, rows);
            via = "dataset";
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("feed", feedId);
        m.put("feedName", f.config.name);
        m.put("side", a ? "A" : "B");
        m.put("key", rawKey.split(String.valueOf(DiffResult.SEP), -1));
        m.put("rawKey", rawKey);
        m.put("headers", headers);
        m.put("found", !rows.isEmpty());
        m.put("row", rows.isEmpty() ? null : rows.get(0));
        m.put("rows", rows);
        m.put("count", rows.size());
        m.put("source", via);
        m.put("file", info == null ? null : info.fileName);
        m.put("location", info == null ? null : info.location);
        if (changed != null) m.put("sourceChanged", changed);
        return m;
    }

    private static void scan(PartitionFiles.Reader rd, List<String> headers, List<String> keyCols, String rawKey,
                             List<String[]> out, boolean firstOnly) throws IOException {
        int[] idx = keyIdx(headers, keyCols);
        String[] row;
        while ((row = rd.next()) != null) {
            if (key(row, idx).equals(rawKey)) {
                out.add(row);
                if (firstOnly) return;
            }
        }
    }

    /** Streams the original dataset. Returns true if it changed since the job ran (size / timestamp differ). */
    private boolean scanDataset(ReconSetup.Feed f, ReconJob.SourceInfo info, List<String> headers, String rawKey,
                                List<String[]> out) throws IOException {
        SourceResolver.Source src = sources.reopen(info);
        try (RowReader rd = DatasetReaders.open(src.path(), src.fileName(), f.config)) {
            int[] idx = keyIdx(rd.headers(), f.config.keyColumns);
            String[] row;
            while ((row = rd.next()) != null) {
                if (key(row, idx).equals(rawKey)) {
                    out.add(row);
                    if (!f.config.allowDuplicateKeys) break;
                }
            }
        }
        return src.bytes() != info.bytes || (info.modified != 0 && src.modified() != info.modified);
    }

    private Map<String, List<String[]>> loadAll(ReconJob job, ReconSetup.Feed f, ReconJob.FeedState fs, String side,
                                                List<String> headers, ReconJob.SourceInfo info) throws IOException {
        Map<String, List<String[]>> all = new HashMap<>();
        if (fs.sourceIndex && fs.partitions > 0) {
            int[] idx = keyIdx(headers, f.config.keyColumns);
            for (int p = 0; p < fs.partitions; p++) {
                try (InputStream in = repo.openPartition(job.id, f.id, side, p)) {
                    PartitionFiles.Reader rd = new PartitionFiles.Reader(in);
                    String[] row;
                    while ((row = rd.next()) != null) all.computeIfAbsent(key(row, idx), k -> new ArrayList<>(1)).add(row);
                }
            }
            return all;
        }
        SourceResolver.Source src = sources.reopen(info);
        try (RowReader rd = DatasetReaders.open(src.path(), src.fileName(), f.config)) {
            int[] idx = keyIdx(rd.headers(), f.config.keyColumns);
            String[] row;
            while ((row = rd.next()) != null) all.computeIfAbsent(key(row, idx), k -> new ArrayList<>(1)).add(row);
        }
        return all;
    }

    private static int[] keyIdx(List<String> headers, List<String> keyCols) {
        int[] idx = new int[keyCols.size()];
        for (int i = 0; i < idx.length; i++) {
            idx[i] = headers.indexOf(keyCols.get(i));
            if (idx[i] < 0) throw new IllegalStateException("Key column " + keyCols.get(i) + " not in " + headers);
        }
        return idx;
    }

    private static String key(String[] row, int[] idx) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < idx.length; i++) {
            if (i > 0) sb.append(DiffResult.SEP);
            sb.append(idx[i] < row.length ? row[idx[i]].trim() : "");
        }
        return sb.toString();
    }
}
