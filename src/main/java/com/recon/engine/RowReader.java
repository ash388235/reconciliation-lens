package com.recon.engine;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;

/** Streams rows of a dataset. Rows are padded/truncated to the header width. */
public interface RowReader extends Closeable {
    List<String> headers();
    /** Next row, or null at end. */
    String[] next() throws IOException;
}
