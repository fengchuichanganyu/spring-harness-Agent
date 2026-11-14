package com.example.springharness.agent;

import java.io.InputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Properties;

/** Startup identity. A resource hash describes classpath bytes, not JVM loaded bytecode. */
public final class RuntimeVersionInfo {
    public record Snapshot(String buildId, String gitCommit, String buildTime,
                           String classResourceFingerprint, String applicationStartedAt,
                           long processId, String classLoaderIdentity) {}

    private final Snapshot snapshot;

    public RuntimeVersionInfo() {
        String buildId = null;
        String gitCommit = null;
        String buildTime = null;
        try (InputStream stream = getClass().getClassLoader().getResourceAsStream("META-INF/build-info.properties")) {
            if (stream != null) {
                Properties props = new Properties();
                props.load(stream);
                buildId = props.getProperty("build.id");
                gitCommit = props.getProperty("build.git.commit");
                buildTime = props.getProperty("build.time");
            }
        } catch (Exception ignored) { /* build metadata is optional in spring-boot:run */ }
        String fingerprint = null;
        String resource = "/" + UnifiedResearchAgentService.class.getName().replace('.', '/') + ".class";
        try (InputStream stream = UnifiedResearchAgentService.class.getResourceAsStream(resource)) {
            if (stream != null) fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(stream.readAllBytes()));
        } catch (Exception ignored) { /* resource may be unavailable in unusual classloaders */ }
        ClassLoader loader = UnifiedResearchAgentService.class.getClassLoader();
        snapshot = new Snapshot(buildId, gitCommit, buildTime, fingerprint, Instant.now().toString(),
                ProcessHandle.current().pid(), loader.getClass().getName() + "@" +
                        Integer.toHexString(System.identityHashCode(loader)));
    }

    public Snapshot snapshot() { return snapshot; }
}
