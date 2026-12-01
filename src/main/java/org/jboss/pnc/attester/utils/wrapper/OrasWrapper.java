package org.jboss.pnc.attester.utils.wrapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.jboss.pnc.attester.utils.configuration.AttesterConfig;
import org.jboss.pnc.attester.utils.hash.DigestGenerator;

import lombok.extern.slf4j.Slf4j;

@ApplicationScoped
@Slf4j
public class OrasWrapper {

    public static final String SIGSTORE_BUNDLE_MEDIA_TYPE = "application/vnd.dev.sigstore.bundle.v0.3+json";
    public static final String IN_TOTO_STATEMENT_MEDIA_TYPE = "application/vnd.in-toto+json";
    public static final String HASH_MEDIA_TYPE = "text/plain";

    private static final Pattern DIGEST_PATTERN = Pattern.compile("(?m)^Digest:\\s+sha256:([0-9a-fA-F]{64})\\s*$");

    @Inject
    AttesterConfig config;

    @Inject
    DigestGenerator digestGenerator;

    /**
     * Publishes the provenance statements together with their Sigstore bundles as a
     * single OCI artifact. A bundle itself also embeds the signed statement in its DSSE
     * payload, while the separate statement layers make direct inspection and comparison
     * simpler.
     *
     * <p>
     * A statement whose subject list exceeds the Cosign verification limit is signed as
     * several chunks, so this accepts one layer pair per chunk. All chunks of a build
     * variant are published under one tag, which keeps a single manifest digest to record
     * downstream.
     *
     * @param statements the chunk statements, in chunk order; must be non-empty
     * @param bundles the Sigstore bundle for each statement, in the same order
     * @return the OCI manifest SHA-256 without the {@code sha256:} prefix
     */
    public String pushBuildAttestation(
            String imageNameTag,
            List<Path> statements,
            List<Path> bundles) throws IOException, InterruptedException {

        if (statements.isEmpty()) {
            throw new IllegalArgumentException("At least one provenance statement is required");
        }
        if (statements.size() != bundles.size()) {
            throw new IllegalArgumentException(
                    "Each statement needs exactly one bundle, got " + statements.size() + " statements and "
                            + bundles.size() + " bundles");
        }

        Path parent = requireSameParent(Stream.concat(statements.stream(), bundles.stream()).toList());

        List<String> commands = new ArrayList<>(
                List.of(
                        "oras",
                        "push",
                        "--username",
                        config.getContainerRegistryUsername(),
                        "--password-stdin",
                        "--artifact-type",
                        SIGSTORE_BUNDLE_MEDIA_TYPE,
                        imageNameTag));

        for (Path statement : statements) {
            commands.add(statement.getFileName() + ":" + IN_TOTO_STATEMENT_MEDIA_TYPE);
        }
        for (Path bundle : bundles) {
            commands.add(bundle.getFileName() + ":" + SIGSTORE_BUNDLE_MEDIA_TYPE);
        }

        // NCL-9852: generate shas for every statement and bundle
        for (Path path : Stream.concat(statements.stream(), bundles.stream()).toList()) {
            for (Path hashPath : digestGenerator.generateDigests(path)) {
                commands.add(hashPath.getFileName().toString() + ":" + HASH_MEDIA_TYPE);
            }
        }

        log.info("Running oras command: {} for image tag: {}", commands, imageNameTag);
        ProcessBuilder processBuilder = new ProcessBuilder(commands);
        processBuilder.directory(parent.toFile());
        Process process = processBuilder.start();

        try (var stdin = process.getOutputStream()) {
            stdin.write(config.getContainerRegistryPassword().getBytes(StandardCharsets.UTF_8));
            stdin.write('\n');
        }

        StreamGobbler stdout = new StreamGobbler(process.getInputStream(), "oras-out");
        StreamGobbler stderr = new StreamGobbler(process.getErrorStream(), "oras-err");
        stdout.start();
        stderr.start();

        int exitCode = process.waitFor();
        stdout.join();
        stderr.join();

        String output = Files.readString(stdout.capturedFile) + System.lineSeparator()
                + Files.readString(stderr.capturedFile);
        if (exitCode != 0) {
            throw new RuntimeException("oras failed: " + output);
        }

        Matcher matcher = DIGEST_PATTERN.matcher(output);
        if (!matcher.find()) {
            throw new RuntimeException("Failed to extract manifest digest from oras output: " + output);
        }
        return matcher.group(1).toLowerCase();
    }

    /**
     * Checks that every layer file exists and shares one directory, which oras requires
     * because layers are passed as file names relative to the process working directory.
     *
     * @return the common parent directory
     */
    private static Path requireSameParent(List<Path> paths) {
        Path commonParent = null;
        for (Path path : paths) {
            if (!Files.isRegularFile(path)) {
                throw new IllegalStateException("Attestation layer does not exist: " + path);
            }
            Path parent = path.toAbsolutePath().getParent();
            if (commonParent == null) {
                commonParent = parent;
            } else if (!commonParent.equals(parent)) {
                throw new IllegalArgumentException(
                        "Provenance statements and bundles must be in the same directory");
            }
        }
        return commonParent;
    }
}
