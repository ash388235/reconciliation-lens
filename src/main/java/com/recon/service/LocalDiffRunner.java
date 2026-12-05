package com.recon.service;

import com.recon.engine.DiffEngine;
import com.recon.engine.DiffRequest;
import com.recon.engine.DiffResult;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.function.Consumer;

@Component
public class LocalDiffRunner implements DiffRunner {
    private final DiffEngine engine = new DiffEngine();

    @Override
    public DiffResult run(DiffRequest request, Consumer<String> progress) throws IOException {
        return engine.run(request, progress);
    }
}
