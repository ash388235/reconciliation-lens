package com.recon.service;

import com.recon.engine.DiffRequest;
import com.recon.engine.DiffResult;

import java.io.IOException;
import java.util.function.Consumer;

/**
 * Seam between the app and the diff engine. Today: {@link LocalDiffRunner} runs in this JVM.
 * Later: a RemoteDiffRunner can send the DiffRequest (files on shared storage) to a separate
 * diff service / worker pool and fetch the DiffResult back, without changing the UI or API.
 */
public interface DiffRunner {
    DiffResult run(DiffRequest request, Consumer<String> progress) throws IOException;
}
