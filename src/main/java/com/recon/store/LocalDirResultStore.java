package com.recon.store;

import java.io.*;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/** Result store on a local directory or a NAS/NFS/SMB mount that several diff servers can share. */
public class LocalDirResultStore implements ResultStore {
    private final Path root;

    public LocalDirResultStore(Path root) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        Files.createDirectories(this.root);
    }

    public Path root() { return root; }

    @Override
    public String location() { return root.toString(); }

    private Path file(String jobId, String name) {
        ResultStore.check(jobId, name);
        Path p = root.resolve(jobId).resolve(name).normalize();
        if (!p.startsWith(root)) throw new IllegalArgumentException("Bad stored file name: " + name);
        return p;
    }

    @Override
    public OutputStream create(String jobId, String name) throws IOException {
        Path target = file(jobId, name);
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling("." + target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp), 1 << 16);
        return new FilterOutputStream(out) {
            private boolean closed;

            @Override
            public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); }

            @Override
            public void close() throws IOException {
                if (closed) return;
                closed = true;
                try {
                    out.close();
                    try {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
        };
    }

    @Override
    public InputStream open(String jobId, String name) throws IOException {
        return Files.newInputStream(file(jobId, name));
    }

    @Override
    public boolean exists(String jobId, String name) {
        return Files.isRegularFile(file(jobId, name));
    }

    @Override
    public List<String> jobIds() throws IOException {
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root, Files::isDirectory)) {
            for (Path p : ds) {
                String id = p.getFileName().toString();
                if (SAFE_ID.matcher(id).matches()) out.add(id);
            }
        }
        return out;
    }

    @Override
    public List<String> list(String jobId, String prefix) throws IOException {
        ResultStore.check(jobId, null);
        Path dir = root.resolve(jobId);
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                String n = dir.relativize(p).toString().replace(File.separatorChar, '/');
                if (n.startsWith(".") || n.contains("/.")) continue;          // temp files of writes in progress
                if (prefix == null || n.startsWith(prefix)) out.add(n);
            }
        }
        out.sort(null);
        return out;
    }

    /** True append (O_APPEND); one writer per file per node, so lines from one append never interleave. */
    @Override
    public synchronized void append(String jobId, String name, byte[] bytes) throws IOException {
        Path target = file(jobId, name);
        Files.createDirectories(target.getParent());
        Files.write(target, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
    }

    @Override
    public void delete(String jobId, String name) throws IOException {
        Files.deleteIfExists(file(jobId, name));
    }

    @Override
    public void deleteJob(String jobId) throws IOException {
        ResultStore.check(jobId, null);
        Path dir = root.resolve(jobId);
        if (!Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
