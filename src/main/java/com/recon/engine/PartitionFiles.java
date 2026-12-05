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

        private byte[] buf = new byte[1 << 14];
        private int pos;

        /** Encodes the row into one buffer and writes it in a single call (stream calls take a lock each). */
        void write(int partition, String[] row) throws IOException {
            pos = 0;
            putInt(row.length);
            for (String s : row) {
                if (s == null || s.isEmpty()) { putInt(0); continue; }
                int len = s.length();
                ensure(4 + len * 3);
                int start = pos + 4, p = start;
                boolean ascii = true;
                for (int i = 0; i < len; i++) {
                    char c = s.charAt(i);
                    if (c >= 0x80) { ascii = false; break; }
                    buf[p++] = (byte) c;
                }
                if (!ascii) {
                    byte[] b = s.getBytes(StandardCharsets.UTF_8);
                    System.arraycopy(b, 0, buf, start, b.length);
                    p = start + b.length;
                }
                putIntAt(pos, p - start);
                pos = p;
            }
            outs[partition].write(buf, 0, pos);
        }

        private void ensure(int more) {
            if (pos + more > buf.length) buf = java.util.Arrays.copyOf(buf, Math.max(buf.length * 2, pos + more));
        }

        private void putInt(int v) {
            ensure(4);
            putIntAt(pos, v);
            pos += 4;
        }

        private void putIntAt(int at, int v) {
            buf[at] = (byte) (v >>> 24); buf[at + 1] = (byte) (v >>> 16); buf[at + 2] = (byte) (v >>> 8); buf[at + 3] = (byte) v;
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
        // own unsynchronized buffer: BufferedInputStream/DataInputStream take a lock per call, which dominated
        // the profile for wide rows (1000 cells = 2000 calls per row)
        private final InputStream in;
        private byte[] buf = new byte[1 << 16];
        private int pos, lim;
        private boolean eof;

        public Reader(Path file) throws IOException {
            this(Files.newInputStream(file));
        }

        public Reader(InputStream raw) {
            in = raw;
        }

        /** Makes at least {@code need} bytes available; false at end of stream. */
        private boolean fill(int need) throws IOException {
            if (lim - pos >= need) return true;
            if (eof) return false;
            if (pos > 0) {
                System.arraycopy(buf, pos, buf, 0, lim - pos);
                lim -= pos;
                pos = 0;
            }
            if (need > buf.length) buf = java.util.Arrays.copyOf(buf, Math.max(need, buf.length * 2));
            while (lim < need) {
                int r = in.read(buf, lim, buf.length - lim);
                if (r < 0) { eof = true; return false; }
                lim += r;
            }
            return true;
        }

        private int readInt() throws IOException {
            if (!fill(4)) throw new EOFException();
            int v = ((buf[pos] & 0xff) << 24) | ((buf[pos + 1] & 0xff) << 16) | ((buf[pos + 2] & 0xff) << 8) | (buf[pos + 3] & 0xff);
            pos += 4;
            return v;
        }

        /** Next row, or null at end. */
        public String[] next() throws IOException {
            if (!fill(4)) {
                if (lim - pos > 0) throw new EOFException("Truncated partition file");
                return null;
            }
            int n = readInt();
            String[] row = new String[n];
            for (int i = 0; i < n; i++) {
                int len = readInt();
                if (len == 0) { row[i] = ""; continue; }
                if (!fill(len)) throw new EOFException("Truncated partition file");
                row[i] = new String(buf, pos, len, StandardCharsets.UTF_8);
                pos += len;
            }
            return row;
        }

        public void close() throws IOException { in.close(); }
    }
}
