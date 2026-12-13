package com.translator.analysis;

import com.translator.analysis.MetricsAnalyserService.DecompositionMode;
import com.translator.analysis.MetricsAnalyserService.DecompositionResult;
import com.translator.analysis.MetricsAnalyserService.FormulaAst;
import com.translator.analysis.MetricsAnalyserService.LocalizationResult;
import com.translator.analysis.MetricsAnalyserService.SegmentInput;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deterministic DECIMAL128 tests for FormulaAst, T1 decompositions, and T2 Marshall-Edgeworth localization.
 *
 * @author navneet.prabhakar
 */
class MetricsAnalyserServiceTest {

    private final MetricsAnalyserService analyser = new MetricsAnalyserService();

    @Test
    void computesAllThreeDecompositionModesWithinConservationTolerance() {
        // 1. Additive exact: y = 10 + 2*a - 1*b
        DecompositionResult additive = analyser.decomposeAdditiveExact(
                Map.of("a", new BigDecimal("2"), "b", new BigDecimal("-1")),
                new BigDecimal("10"),
                Map.of("a", new BigDecimal("5"), "b", new BigDecimal("4")),
                Map.of("a", new BigDecimal("8"), "b", new BigDecimal("1"))
        );
        assertThat(additive.status()).isEqualTo("COMPLETE");
        assertThat(additive.movement()).isEqualByComparingTo("9");
        assertThat(additive.residual()).isEqualByComparingTo("0");

        // 2. Product of powers Shapley: y = price * units^1 * conversion^1
        DecompositionResult pop = analyser.decomposeProductOfPowersShapley(
                Map.of("price", 1, "units", 1),
                Map.of("price", new BigDecimal("10"), "units", new BigDecimal("100")),
                Map.of("price", new BigDecimal("12"), "units", new BigDecimal("80"))
        );
        assertThat(pop.mode()).isEqualTo(DecompositionMode.PRODUCT_OF_POWERS_SHAPLEY);
        assertThat(pop.status()).isEqualTo("COMPLETE");
        assertThat(pop.movement()).isEqualByComparingTo("-40");

        // 3. General FormulaAst Shapley: (gross - refunds) / orders
        FormulaAst netAov = FormulaAst.safeDiv(
                FormulaAst.sub(FormulaAst.measure("gross"), FormulaAst.measure("refunds")),
                FormulaAst.measure("orders")
        );
        DecompositionResult general = analyser.decomposeGeneralShapley(
                netAov,
                List.of("gross", "refunds", "orders"),
                Map.of("gross", new BigDecimal("1000"), "refunds", new BigDecimal("100"), "orders", new BigDecimal("10")),
                Map.of("gross", new BigDecimal("1500"), "refunds", new BigDecimal("300"), "orders", new BigDecimal("12"))
        );
        assertThat(general.status()).isEqualTo("COMPLETE");
        assertThat(general.movement()).isEqualByComparingTo("10");
        assertThat(general.residual().compareTo(new BigDecimal("1e-6"))).isLessThanOrEqualTo(0);
    }

    @Test
    void marksZeroDenominatorCoalitionAsUndefined() {
        FormulaAst ratio = FormulaAst.safeDiv(FormulaAst.measure("a"), FormulaAst.measure("b"));
        DecompositionResult undefined = analyser.decomposeGeneralShapley(
                ratio,
                List.of("a", "b"),
                Map.of("a", new BigDecimal("10"), "b", new BigDecimal("0")),
                Map.of("a", new BigDecimal("20"), "b", new BigDecimal("5"))
        );
        assertThat(undefined.status()).isEqualTo("UNDEFINED");
    }

    @Test
    void localizesRatioSegmentsWithSymmetricRateMixAndFlagsZeroDenominatorSegments() {
        LocalizationResult result = analyser.localizeRatioSegments(List.of(
                new SegmentInput("NA", new BigDecimal("400"), new BigDecimal("100"), new BigDecimal("600"), new BigDecimal("120")),
                new SegmentInput("EU", new BigDecimal("200"), new BigDecimal("100"), new BigDecimal("160"), new BigDecimal("80"))
        ));
        assertThat(result.status()).isEqualTo("COMPLETE");
        assertThat(result.segments()).hasSize(2);
        BigDecimal sum = result.segments().stream()
                .map(s -> s.totalEffect())
                .reduce(BigDecimal.ZERO, (a, b) -> a.add(b, MetricsAnalyserService.MC));
        assertThat(sum.subtract(result.totalMovement()).abs().compareTo(new BigDecimal("1e-6"))).isLessThanOrEqualTo(0);

        LocalizationResult allZeroBaseline = analyser.localizeRatioSegments(List.of(
                new SegmentInput("NEW_SEG", BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("50"), new BigDecimal("10"))
        ));
        assertThat(allZeroBaseline.status()).isEqualTo("UNDEFINED");

        LocalizationResult enteringSegment = analyser.localizeRatioSegments(List.of(
                new SegmentInput("NA", new BigDecimal("400"), new BigDecimal("100"), new BigDecimal("500"), new BigDecimal("100")),
                new SegmentInput("NEW_SEG", BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("50"), new BigDecimal("10"))
        ));
        assertThat(enteringSegment.status()).isEqualTo("UNSUPPORTED");
    }
}
