package com.recon.service;

import java.io.InputStream;
import java.util.Properties;

/** Version of this build, from META-INF/build-info.properties (spring-boot build-info), else the jar manifest. */
public final class AppVersion {
    private AppVersion() {}

    private static final Properties INFO = load();

    private static Properties load() {
        Properties p = new Properties();
        try (InputStream in = AppVersion.class.getResourceAsStream("/META-INF/build-info.properties")) {
            if (in != null) p.load(in);
        } catch (Exception ignored) { }
        return p;
    }

    public static String version() {
        String v = INFO.getProperty("build.version");
        if (v == null) v = AppVersion.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    public static String buildTime() { return INFO.getProperty("build.time"); }
}
