package org.jboss.pnc.attester.utils.statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.jboss.pnc.api.slsa.dto.provenance.v1.BuildDefinition;
import org.jboss.pnc.api.slsa.dto.provenance.v1.Predicate;
import org.jboss.pnc.api.slsa.dto.provenance.v1.Provenance;
import org.jboss.pnc.api.slsa.dto.provenance.v1.ResourceDescriptor;
import org.junit.jupiter.api.Test;

class ProvenanceChunkerTest {

    private static final String STATEMENT_TYPE = "https://in-toto.io/Statement/v1";
    private static final String PREDICATE_TYPE = "https://slsa.dev/provenance/v1";

    private static Provenance provenanceWithSubjects(int count) {
        List<ResourceDescriptor> subjects = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            subjects.add(
                    ResourceDescriptor.builder()
                            .name("artifact-" + i)
                            .digest(Map.of("sha256", String.format("%064d", i)))
                            .build());
        }
        return Provenance.builder()
                .type(STATEMENT_TYPE)
                .subject(subjects)
                .predicateType(PREDICATE_TYPE)
                .predicate(
                        Predicate.builder()
                                .buildDefinition(BuildDefinition.builder().buildType("test").build())
                                .build())
                .build();
    }

    @Test
    void chunk_returnsOriginalInstanceWhenSubjectsFitExactly() {
        Provenance provenance = provenanceWithSubjects(1024);

        List<Provenance> chunks = ProvenanceChunker.chunk(provenance, 1024);

        assertEquals(1, chunks.size());
        assertSame(provenance, chunks.get(0));
    }

    @Test
    void chunk_splitsIntoTwoWhenOneSubjectOverTheLimit() {
        List<Provenance> chunks = ProvenanceChunker.chunk(provenanceWithSubjects(1025), 1024);

        assertEquals(2, chunks.size());
        assertEquals(1024, chunks.get(0).getSubject().size());
        assertEquals(1, chunks.get(1).getSubject().size());
    }

    @Test
    void chunk_keepsEveryChunkWithinTheLimit() {
        List<Provenance> chunks = ProvenanceChunker.chunk(provenanceWithSubjects(5000), 1024);

        for (Provenance chunk : chunks) {
            assertEquals(true, chunk.getSubject().size() <= 1024);
        }
    }

    @Test
    void chunk_preservesEverySubjectInOrderAcrossChunks() {
        Provenance provenance = provenanceWithSubjects(2500);

        List<ResourceDescriptor> rejoined = ProvenanceChunker.chunk(provenance, 1024)
                .stream()
                .flatMap(chunk -> chunk.getSubject().stream())
                .toList();

        assertEquals(2500, rejoined.size());
        for (int i = 0; i < rejoined.size(); i++) {
            assertEquals("artifact-" + i, rejoined.get(i).getName());
        }
    }

    @Test
    void chunk_repeatsStatementMetadataInEveryChunk() {
        Provenance provenance = provenanceWithSubjects(2049);

        List<Provenance> chunks = ProvenanceChunker.chunk(provenance, 1024);

        assertEquals(3, chunks.size());
        for (Provenance chunk : chunks) {
            assertEquals(STATEMENT_TYPE, chunk.getType());
            assertEquals(PREDICATE_TYPE, chunk.getPredicateType());
            assertSame(provenance.getPredicate(), chunk.getPredicate());
        }
    }

    @Test
    void chunk_dividesEvenlyWhenSubjectsAreAnExactMultiple() {
        List<Provenance> chunks = ProvenanceChunker.chunk(provenanceWithSubjects(2048), 1024);

        assertEquals(2, chunks.size());
        assertEquals(1024, chunks.get(0).getSubject().size());
        assertEquals(1024, chunks.get(1).getSubject().size());
    }

    @Test
    void chunk_returnsSingleChunkForEmptySubjectList() {
        Provenance provenance = provenanceWithSubjects(0);

        List<Provenance> chunks = ProvenanceChunker.chunk(provenance, 1024);

        assertEquals(1, chunks.size());
        assertSame(provenance, chunks.get(0));
    }

    @Test
    void chunk_returnsSingleChunkWhenSubjectListIsNull() {
        Provenance provenance = Provenance.builder().type(STATEMENT_TYPE).predicateType(PREDICATE_TYPE).build();

        List<Provenance> chunks = ProvenanceChunker.chunk(provenance, 1024);

        assertEquals(1, chunks.size());
        assertSame(provenance, chunks.get(0));
    }

    @Test
    void chunk_throwsWhenLimitIsNotPositive() {
        Provenance provenance = provenanceWithSubjects(10);

        assertThrows(IllegalArgumentException.class, () -> ProvenanceChunker.chunk(provenance, 0));
    }

    @Test
    void chunk_throwsWhenProvenanceIsNull() {
        assertThrows(NullPointerException.class, () -> ProvenanceChunker.chunk(null, 1024));
    }
}
