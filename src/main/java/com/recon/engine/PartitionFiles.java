package com.recon.engine;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Simple binary row files used for hash partitions: [int nFields]([int len][utf8 bytes])* per row.
 * Rows are the raw input rows (all columns, header order), so a kept partition doubles as a source-row index.
 */
public final class PartitionFiles {
    private PartitionFiles() {}

    static final class Writer implements Closeable {
        private final DataOutputStream[] outs;

        Writer(Path dir, String prefix, int partitions) throws IOException {
            outs = new DataOutputStream[partitions];
            for (int i = 0; i < partitions; i++) {
                outs[i] = new DataOutputStream(new BufferedOutputStream(
                        Files.newOutputStream(dir.resolve(prefix + "-" + i + ".bin")), 1 << 16));
            }
        }

        void write(int partition, String[] row) throws IOException {
            DataOutputStream o = outs[partition];
            o.writeInt(row.length);
            for (String s : row) {
                byte[] b = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
                o.writeInt(b.length);
                o.write(b);
            }
        }

        public void close() throws IOException {
            IOException first = null;
            for (DataOutputStream o : outs) {
                try { o.close(); } catch (IOException e) { if (first == null) first = e; }
            }
            if (first != null) throw first;
        }
    }

    /** Reads a partition file (or any stream in the same format, e.g. a gzip'd copy). */
    public static final class Reader implements Closeable {
        private final DataInputStream in;

        public Reader(Path file) throws IOException {
            this(Files.newInputStream(file));
        }

        public Reader(InputStream raw) {
            in = new DataInputStream(new BufferedInputStream(raw, 1 << 16));
        }

        /** Next row, or null at end. */
        public String[] next() throws IOException {
            int n;
            try { n = in.readInt(); } catch (EOFException e) { return null; }
            String[] row = new String[n];
            for (int i = 0; i < n; i++) {
                byte[] b = new byte[in.readInt()];
                in.readFully(b);
                row[i] = new String(b, StandardCharsets.UTF_8);
            }
            return row;
        }

        public void close() throws IOException { in.close(); }
    }
}
