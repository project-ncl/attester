package org.jboss.pnc.attester.utils.statement;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.jboss.pnc.api.slsa.dto.provenance.v1.Provenance;
import org.jboss.pnc.api.slsa.dto.provenance.v1.ResourceDescriptor;

/**
 * Splits an in-toto provenance statement whose subject list is too long into several
 * statements, each carrying at most a fixed number of subjects.
 *
 * <p>
 * The reason is a verification-side limit in sigstore-go, the library Cosign verifies
 * with: {@code maxAllowedSubjects = 1024} in {@code pkg/verify/signature.go}. Any
 * statement with more subjects is rejected with {@code too many subjects: N > 1024}.
 * The check runs on every claims-checking verification path, both
 * {@code cosign verify-attestation} against an OCI image and
 * {@code cosign verify-blob-attestation} against a blob. Only verification with claims
 * checking disabled ({@code --check-claims=false}, as {@code CosignWrapper} uses)
 * escapes it, which is why an oversized statement signs and publishes cleanly and is
 * rejected only later, by a consumer that checks claims.
 *
 * <p>
 * Signing itself ({@code cosign attest-blob}) imposes no limit, so the subject count
 * must be bounded here, at signing time, to keep the published provenance verifiable
 * through every Cosign path. Verified against Cosign v3.1.3.
 *
 * <p>
 * Every chunk repeats the {@code _type}, {@code predicateType} and {@code predicate} of
 * the original statement, so each chunk is a complete, independently signable statement;
 * only the subject list differs. Subject order is preserved and no subject is dropped or
 * duplicated across chunks.
 */
public final class ProvenanceChunker {

    private ProvenanceChunker() {
    }

    /**
     * Splits a statement into chunks of at most {@code maxSubjectsPerChunk} subjects.
     *
     * @param provenance the complete statement to split; must not be {@code null}
     * @param maxSubjectsPerChunk the inclusive upper bound on subjects per chunk; must be at least 1
     * @return the chunks in subject order; a single-element list holding the original
     *         {@code provenance} instance when it already fits
     * @throws IllegalArgumentException if {@code maxSubjectsPerChunk} is less than 1
     */
    public static List<Provenance> chunk(Provenance provenance, int maxSubjectsPerChunk) {
        Objects.requireNonNull(provenance, "provenance must not be null");
        if (maxSubjectsPerChunk < 1) {
            throw new IllegalArgumentException("maxSubjectsPerChunk must be at least 1, was: " + maxSubjectsPerChunk);
        }

        List<ResourceDescriptor> subjects = provenance.getSubject();
        if (subjects == null || subjects.size() <= maxSubjectsPerChunk) {
            return List.of(provenance);
        }

        List<Provenance> chunks = new ArrayList<>();
        for (int start = 0; start < subjects.size(); start += maxSubjectsPerChunk) {
            int end = Math.min(start + maxSubjectsPerChunk, subjects.size());
            chunks.add(
                    Provenance.builder()
                            .type(provenance.getType())
                            .subject(new ArrayList<>(subjects.subList(start, end)))
                            .predicateType(provenance.getPredicateType())
                            .predicate(provenance.getPredicate())
                            .build());
        }
        return List.copyOf(chunks);
    }
}
