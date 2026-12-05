package com.recon.ops;

import com.recon.store.ResultStore;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/** /actuator/health component "resultStore": the result store (local dir, NAS or S3) can be listed. */
@Component("resultStoreHealthIndicator")
public class ResultStoreHealth implements HealthIndicator {
    private final ResultStore store;

    public ResultStoreHealth(ResultStore store) { this.store = store; }

    @Override
    public Health health() {
        long t0 = System.currentTimeMillis();
        try {
            int n = store.jobIds().size();
            return Health.up().withDetail("location", store.location()).withDetail("entries", n)
                    .withDetail("listMs", System.currentTimeMillis() - t0).build();
        } catch (Exception e) {
            return Health.down().withDetail("location", store.location()).withDetail("error", String.valueOf(e.getMessage())).build();
        }
    }
}
