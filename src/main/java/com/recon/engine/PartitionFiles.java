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

    /** Side file holding the source line number of each row of a partition file, in the same order. */
    static Path linesFile(Path partitionFile) {
        String n = partitionFile.getFileName().toString();
        return partitionFile.resolveSibling(n.substring(0, n.length() - 4) + ".lines");
    }

    static final class Writer implements Closeable {
        private final DataOutputStream[] outs;
        private final DataOutputStream[] lines;

        Writer(Path dir, String prefix, int partitions) throws IOException {
            this(dir, prefix, partitions, false);
        }

        Writer(Path dir, String prefix, int partitions, boolean withLines) throws IOException {
            outs = new DataOutputStream[partitions];
            lines = withLines ? new DataOutputStream[partitions] : null;
            for (int i = 0; i < partitions; i++) {
                Path f = dir.resolve(prefix + "-" + i + ".bin");
                outs[i] = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(f), 1 << 16));
                if (withLines) lines[i] = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(linesFile(f)), 1 << 13));
            }
        }

        void write(int partition, String[] row, long line) throws IOException {
            write(partition, row);
            if (lines != null) lines[partition].writeLong(line);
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
            if (lines != null) for (DataOutputStream o : lines) {
                try { o.close(); } catch (IOException e) { if (first == null) first = e; }
            }
            if (first != null) throw first;
        }
    }

    /** Reads a lines side file; returns -1 per row when there is none. */
    static final class LineReader implements Closeable {
        private final DataInputStream in;

        LineReader(Path partitionFile) throws IOException {
            Path f = linesFile(partitionFile);
            in = Files.exists(f) ? new DataInputStream(new BufferedInputStream(Files.newInputStream(f), 1 << 13)) : null;
        }

        long next() throws IOException {
            if (in == null) return -1;
            try { return in.readLong(); } catch (EOFException e) { return -1; }
        }

        public void close() throws IOException { if (in != null) in.close(); }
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
