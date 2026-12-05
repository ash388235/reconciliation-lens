package com.recon;

import com.recon.cli.Cli;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.Arrays;

@SpringBootApplication
public class ReconApplication {
    public static void main(String[] args) {
        for (String a : args)
            if (a.startsWith("--hash-password=")) {         // helper for recon.security users: prints a BCrypt hash
                System.out.println("{bcrypt}" + new BCryptPasswordEncoder().encode(a.substring("--hash-password=".length())));
                return;
            }
        if (Arrays.asList(args).contains("--cli")) {
            System.exit(Cli.run(args));
            return;
        }
        SpringApplication.run(ReconApplication.class, args);
    }
}
