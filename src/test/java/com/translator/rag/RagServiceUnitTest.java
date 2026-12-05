package com.translator.rag;

import com.translator.rag.HybridRagService.RetrievedHit;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author navneet.prabhakar
 */
class RagServiceUnitTest {

    @Test
    void chunksLongTextWithOverlap() {
        String text = "A".repeat(1500);
        List<String> chunks = DocumentIngestionService.chunkText(text, 800, 100);

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0)).hasSize(800);
        assertThat(chunks.get(1)).hasSize(800);
    }

    @Test
    void rrfFusePrioritizesItemsMatchingAcrossMultipleLists() {
        RetrievedHit ordersA = new RetrievedHit("CATALOG", "src_orders", "Orders", "Orders table", 0.9);
        RetrievedHit usersA = new RetrievedHit("CATALOG", "src_users", "Users", "Users table", 0.8);
        RetrievedHit ordersB = new RetrievedHit("CATALOG", "src_orders", "Orders", "Orders table", 0.5);

        List<RetrievedHit> fused = HybridRagService.rrfFuse(
                List.of(List.of(usersA, ordersA), List.of(ordersB)),
                5
        );

        assertThat(fused).hasSize(2);
        assertThat(fused.get(0).itemId()).isEqualTo("src_orders");
    }
}
