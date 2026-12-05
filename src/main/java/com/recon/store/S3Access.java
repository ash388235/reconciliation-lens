package com.recon.store;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

import java.net.URI;

/**
 * Lazily built S3 client shared by s3:// sources and the S3 result store. Credentials come from the default AWS
 * chain (environment, ~/.aws profile, container / instance role); nothing is configured in this application.
 */
@Component
public class S3Access implements AutoCloseable {
    private final String region;
    private final String endpoint;
    private final boolean pathStyle;
    private volatile S3Client client;

    public S3Access(@Value("${recon.s3.region:}") String region,
                    @Value("${recon.s3.endpoint:}") String endpoint,
                    @Value("${recon.s3.path-style:false}") boolean pathStyle) {
        this.region = region;
        this.endpoint = endpoint;
        this.pathStyle = pathStyle;
    }

    public S3Client client() {
        S3Client c = client;
        if (c == null) {
            synchronized (this) {
                if (client == null) {
                    S3ClientBuilder b = S3Client.builder()
                            .httpClient(UrlConnectionHttpClient.create())
                            .credentialsProvider(DefaultCredentialsProvider.builder().build())
                            .forcePathStyle(pathStyle);
                    if (region != null && !region.isBlank()) b.region(Region.of(region));
                    if (endpoint != null && !endpoint.isBlank()) b.endpointOverride(URI.create(endpoint));
                    client = b.build();
                }
                c = client;
            }
        }
        return c;
    }

    /** s3://bucket/key -> [bucket, key]. */
    public static String[] parse(String uri) {
        if (uri == null || !uri.startsWith("s3://")) throw new IllegalArgumentException("Not an s3:// location: " + uri);
        String rest = uri.substring(5);
        int slash = rest.indexOf('/');
        String bucket = slash < 0 ? rest : rest.substring(0, slash);
        String key = slash < 0 ? "" : rest.substring(slash + 1);
        if (bucket.isBlank()) throw new IllegalArgumentException("No bucket in " + uri);
        return new String[]{bucket, key};
    }

    @Override
    public void close() {
        if (client != null) client.close();
    }
}
