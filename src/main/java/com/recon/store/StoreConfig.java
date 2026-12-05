package com.recon.store;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Path;

/** recon.result-store: a directory (local disk / NAS mount) or s3://bucket/prefix. Default: work-dir/results. */
@Configuration
public class StoreConfig {
    @Bean
    public ResultStore resultStore(@Value("${recon.result-store:}") String location,
                                   @Value("${recon.work-dir}") String workDir,
                                   S3Access s3) throws IOException {
        if (location == null || location.isBlank()) return new LocalDirResultStore(Path.of(workDir, "results"));
        if (location.startsWith("s3://")) return new S3ResultStore(s3, location, Path.of(workDir, "spool", "put"));
        String p = location.startsWith("file:") ? location.substring(5) : location;
        return new LocalDirResultStore(Path.of(p));
    }
}
