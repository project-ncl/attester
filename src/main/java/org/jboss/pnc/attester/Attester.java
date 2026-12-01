package org.jboss.pnc.attester;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import org.jboss.pnc.api.slsa.dto.provenance.v1.Provenance;
import org.jboss.pnc.attester.utils.client.OrchClient;
import org.jboss.pnc.attester.utils.configuration.AttesterConfig;
import org.jboss.pnc.attester.utils.statement.ProvenanceChunker;
import org.jboss.pnc.attester.utils.wrapper.CosignWrapper;
import org.jboss.pnc.attester.utils.wrapper.OrasWrapper;
import org.jboss.pnc.common.log.LogSanitizer;

import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

@ApplicationScoped
@Slf4j
public class Attester {

    private static final String FULL_BASE_NAME = "full-provenance";
    private static final String REDACTED_BASE_NAME = "provenance";

    @Inject
    OrchClient orchClient;

    @Inject
    OrasWrapper orasWrapper;

    @Inject
    CosignWrapper cosignWrapper;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    AttesterConfig config;

    public Provenance attest(String buildId) throws Exception {
        String sanitizedBuildId = LogSanitizer.clean(buildId);
        String tagSafeBuildId = toTagPart(sanitizedBuildId);

        boolean buildIdAvailable = orchClient.isBuildIdAvailable(sanitizedBuildId);
        int countRetries = 0;
        while (!buildIdAvailable && countRetries < 10) {

            try {
                Thread.sleep(2000L);
            } catch (InterruptedException e) {
            }
            log.info("Build id: {} not available yet. Retrying", sanitizedBuildId);
            buildIdAvailable = orchClient.isBuildIdAvailable(sanitizedBuildId);
            countRetries++;
        }

        if (!buildIdAvailable) {
            throw new RuntimeException("BuildId " + sanitizedBuildId + " is not yet available! Aborting");
        }

        if (!orchClient.isBuildIdSuccessful(sanitizedBuildId)) {
            throw new RuntimeException("BuildId " + sanitizedBuildId + " actually failed. Skipping");
        }

        log.info("Fetching full provenance statement for build: {}", sanitizedBuildId);
        Provenance fullProvenance = orchClient.getProvenance(sanitizedBuildId);

        log.info("Fetching redacted provenance statement for build: {}", sanitizedBuildId);
        Provenance redactedProvenance = orchClient.getRedactedProvenance(sanitizedBuildId);

        java.nio.file.Path workDirectory = Files.createTempDirectory("pnc-attester-" + tagSafeBuildId + "-");
        try {
            log.info("Signing full provenance statement for build: {}", sanitizedBuildId);
            SignedStatements full = writeAndSign(fullProvenance, workDirectory, FULL_BASE_NAME);

            log.info("Signing redacted provenance statement for build: {}", sanitizedBuildId);
            SignedStatements redacted = writeAndSign(redactedProvenance, workDirectory, REDACTED_BASE_NAME);

            String image = config.getContainerImage();
            String fullTag = image + ":build-" + tagSafeBuildId + "-full-provenance";
            String redactedTag = image + ":build-" + tagSafeBuildId + "-provenance";

            log.info("Publishing full provenance statements and signed bundles to {}", fullTag);
            String fullManifestSha256 = orasWrapper
                    .pushBuildAttestation(fullTag, full.statements(), full.bundles());

            log.info("Publishing redacted provenance statements and signed bundles to {}", redactedTag);
            String redactedManifestSha256 = orasWrapper
                    .pushBuildAttestation(redactedTag, redacted.statements(), redacted.bundles());

            String fullReference = image + "@sha256:" + fullManifestSha256;
            String redactedReference = image + "@sha256:" + redactedManifestSha256;

            log.info("Creating full and redacted provenance attachments for build: {}", sanitizedBuildId);
            orchClient.createProvenanceAttachments(
                    sanitizedBuildId,
                    fullReference,
                    fullManifestSha256,
                    redactedReference,
                    redactedManifestSha256);

            if (config.isAddBuildAttribute()) {
                log.info(
                        "Adding full and redacted provenance references to build attributes for build: {}",
                        sanitizedBuildId);
                orchClient.addProvenanceAttestationBuildAttributes(
                        sanitizedBuildId,
                        fullReference,
                        redactedReference);
            }

            log.info(
                    "Created {} signed full and {} signed redacted provenance bundles for build: {}",
                    full.bundles().size(),
                    redacted.bundles().size(),
                    sanitizedBuildId);

            // Preserve the useful endpoint response by returning the complete,
            // non-redacted provenance statement.
            return fullProvenance;
        } catch (Exception e) {
            log.error("Error while attesting build: {}", buildId, e);
            throw e;
        } finally {
            deleteRecursively(workDirectory);
        }
    }

    /**
     * Writes a provenance statement and signs it, splitting it first when it carries more
     * subjects than a single statement may hold. Each chunk becomes its own statement file
     * and its own Sigstore bundle.
     *
     * <p>
     * A statement that fits keeps the historical {@code <baseName>.json} and
     * {@code <baseName>.sigstore.json} names; a split one uses {@code <baseName>-<i>.json}
     * and {@code <baseName>-<i>.sigstore.json}, so existing consumers of unsplit builds see
     * no change.
     */
    private SignedStatements writeAndSign(
            Provenance provenance,
            java.nio.file.Path workDirectory,
            String baseName) throws Exception {

        List<Provenance> chunks = ProvenanceChunker.chunk(provenance, config.getMaxSubjectsPerStatement());
        if (chunks.size() > 1) {
            log.info(
                    "Statement {} has {} subjects, splitting into {} chunks of at most {} subjects",
                    baseName,
                    provenance.getSubject().size(),
                    chunks.size(),
                    config.getMaxSubjectsPerStatement());
        }

        List<java.nio.file.Path> statements = new ArrayList<>();
        List<java.nio.file.Path> bundles = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            String name = chunks.size() == 1 ? baseName : baseName + "-" + i;
            java.nio.file.Path statement = workDirectory.resolve(name + ".json");
            java.nio.file.Path bundle = workDirectory.resolve(name + ".sigstore.json");

            // Write the complete in-toto statement. Do not extract getPredicate():
            // cosign --statement must receive the full statement, including _type,
            // subject, predicateType, and predicate.
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(statement.toFile(), chunks.get(i));
            cosignWrapper.attestStatement(statement, bundle);

            statements.add(statement);
            bundles.add(bundle);
        }
        return new SignedStatements(List.copyOf(statements), List.copyOf(bundles));
    }

    /** The statement files of one provenance variant and the bundle signing each. */
    private record SignedStatements(List<java.nio.file.Path> statements, List<java.nio.file.Path> bundles) {
    }

    private static String toTagPart(String value) {
        String safe = value == null ? "" : value.replaceAll("[^A-Za-z0-9_.-]", "-");
        safe = safe.replaceAll("-+", "-").replaceAll("^[.-]+|[.-]+$", "");
        if (safe.isBlank()) {
            throw new IllegalArgumentException("Build ID cannot be converted to a safe OCI tag component: " + value);
        }
        return safe;
    }

    private static void deleteRecursively(java.nio.file.Path directory) {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    log.warn("Could not delete temporary path: {}", path, e);
                }
            });
        } catch (IOException e) {
            log.warn("Could not clean temporary directory: {}", directory, e);
        }
    }
}
