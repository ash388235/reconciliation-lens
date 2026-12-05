package com.recon.store;

import java.net.InetAddress;
import java.util.UUID;

/**
 * Name of this server process, used to keep one append-only file per node in shared stores
 * (two servers never append to the same object, which object stores cannot do safely).
 */
public final class NodeIdentity {
    private NodeIdentity() {}

    public static final String NAME = compute();

    private static String compute() {
        String h;
        try { h = InetAddress.getLocalHost().getHostName(); } catch (Exception e) { h = "node"; }
        h = h.replaceAll("[^A-Za-z0-9_-]", "_");
        if (h.length() > 40) h = h.substring(0, 40);
        return h + "-" + UUID.randomUUID().toString().substring(0, 6);
    }
}
