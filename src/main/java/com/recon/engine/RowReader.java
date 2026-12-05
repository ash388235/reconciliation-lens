package com.recon.engine;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;

/** Streams rows of a dataset. Rows are padded/truncated to the header width. */
public interface RowReader extends Closeable {
    List<String> headers();
    /** Next row, or null at end. */
    String[] next() throws IOException;

    /** 1-based line (or sheet row) number where the last returned row starts; -1 if unknown. */
    default long lineNumber() { return -1; }

    /** Number of fields the last returned row really had before padding/truncation; -1 if not applicable. */
    default int lastFieldCount() { return -1; }

    /** Charset used to decode the file (null for binary formats such as Excel). */
    default String charset() { return null; }
}
