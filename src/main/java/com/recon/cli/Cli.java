package com.recon.cli;

import com.recon.ReconApplication;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.ArrayList;
import java.util.List;

/**
 * Headless entry point: {@code java -jar reconciliation-lens.jar --cli ...} runs one reconciliation without the web
 * server and exits 0 (match, or only annotated-expected differences), 1 (unexplained differences or a threshold
 * breached) or 2 (error). See {@link CliRunner} for the options.
 */
public final class Cli {
    private Cli() {}

    public static int run(String[] args) {
        List<String> springArgs = new ArrayList<>();
        for (String a : args) if (a.startsWith("--spring.") || a.startsWith("--recon.") || a.startsWith("--logging.") || a.startsWith("--management.")) springArgs.add(a);
        SpringApplication app = new SpringApplication(ReconApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setBannerMode(org.springframework.boot.Banner.Mode.OFF);
        app.setLogStartupInfo(false);
        List<String> withDefaults = new ArrayList<>(List.of("--logging.level.root=WARN", "--logging.level.com.recon=WARN", "--recon.cli=true"));
        withDefaults.addAll(springArgs);
        try (ConfigurableApplicationContext ctx = app.run(withDefaults.toArray(String[]::new))) {
            return ctx.getBean(CliRunner.class).run(args);
        } catch (Throwable e) {
            System.err.println("ERROR: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            return CliRunner.ERROR;
        }
    }
}
