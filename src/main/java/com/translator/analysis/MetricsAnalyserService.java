package com.translator.analysis;

import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure Java deterministic math engine (BigDecimal DECIMAL128) for FormulaAst evaluation,
 * T1 exact factor decompositions (<=10 factors), and T2 segment additive / rate-mix localization.
 *
 * @author navneet.prabhakar
 */
@Service
public class MetricsAnalyserService {

    public static final MathContext MC = MathContext.DECIMAL128;
    public static final BigDecimal RELATIVE_CONSERVATION_TOLERANCE = new BigDecimal("1e-6");
    public static final int MAX_SHAPLEY_FACTORS = 10;

    public enum AstOp {
        MEASURE, CONST, ADD, SUB, MUL, SAFE_DIV
    }

    public enum DecompositionMode {
        ADDITIVE_EXACT, PRODUCT_OF_POWERS_SHAPLEY, GENERAL_FORMULA_SHAPLEY
    }

    public record FormulaAst(
            AstOp op,
            String measureId,
            BigDecimal constant,
            FormulaAst left,
            FormulaAst right
    ) {
        public static FormulaAst measure(String id) {
            return new FormulaAst(AstOp.MEASURE, id, null, null, null);
        }

        public static FormulaAst constant(BigDecimal val) {
            return new FormulaAst(AstOp.CONST, null, val, null, null);
        }

        public static FormulaAst add(FormulaAst left, FormulaAst right) {
            return new FormulaAst(AstOp.ADD, null, null, left, right);
        }

        public static FormulaAst sub(FormulaAst left, FormulaAst right) {
            return new FormulaAst(AstOp.SUB, null, null, left, right);
        }

        public static FormulaAst mul(FormulaAst left, FormulaAst right) {
            return new FormulaAst(AstOp.MUL, null, null, left, right);
        }

        public static FormulaAst safeDiv(FormulaAst left, FormulaAst right) {
            return new FormulaAst(AstOp.SAFE_DIV, null, null, left, right);
        }
    }

    public record FactorContribution(String factorId, BigDecimal contribution) {
    }

    public record DecompositionResult(
            DecompositionMode mode,
            String status,
            BigDecimal baselineValue,
            BigDecimal incidentValue,
            BigDecimal movement,
            List<FactorContribution> contributions,
            BigDecimal residual,
            String reason
    ) {
    }

    public record SegmentInput(
            String segmentKey,
            BigDecimal baselineNumerator,
            BigDecimal baselineDenominator,
            BigDecimal incidentNumerator,
            BigDecimal incidentDenominator
    ) {
    }

    public record SegmentContribution(
            String segmentKey,
            BigDecimal withinRateEffect,
            BigDecimal mixShareEffect,
            BigDecimal totalEffect
    ) {
    }

    public record LocalizationResult(
            boolean ratioMode,
            BigDecimal totalMovement,
            List<SegmentContribution> segments,
            String status,
            String reason
    ) {
    }

    public BigDecimal evaluateAst(FormulaAst ast, Map<String, BigDecimal> measures) {
        if (ast == null) {
            throw new IllegalArgumentException("FormulaAst must not be null");
        }
        return switch (ast.op()) {
            case MEASURE -> {
                BigDecimal val = measures.get(ast.measureId());
                if (val == null) {
                    throw new IllegalArgumentException("Missing measure: " + ast.measureId());
                }
                yield val;
            }
            case CONST -> ast.constant();
            case ADD -> evaluateAst(ast.left(), measures).add(evaluateAst(ast.right(), measures), MC);
            case SUB -> evaluateAst(ast.left(), measures).subtract(evaluateAst(ast.right(), measures), MC);
            case MUL -> evaluateAst(ast.left(), measures).multiply(evaluateAst(ast.right(), measures), MC);
            case SAFE_DIV -> {
                BigDecimal num = evaluateAst(ast.left(), measures);
                BigDecimal den = evaluateAst(ast.right(), measures);
                if (den.compareTo(BigDecimal.ZERO) == 0) {
                    throw new ArithmeticException("Undefined division by zero in FormulaAst");
                }
                yield num.divide(den, MC);
            }
        };
    }

    public DecompositionResult decomposeAdditiveExact(
            Map<String, BigDecimal> coefficients,
            BigDecimal constantTerm,
            Map<String, BigDecimal> baseline,
            Map<String, BigDecimal> incident
    ) {
        List<String> factors = List.copyOf(coefficients.keySet());
        validateFactorCount(factors.size());

        BigDecimal y0 = constantTerm != null ? constantTerm : BigDecimal.ZERO;
        BigDecimal y1 = y0;
        List<FactorContribution> contributions = new ArrayList<>();
        BigDecimal sumContrib = BigDecimal.ZERO;

        for (String f : factors) {
            BigDecimal c = coefficients.get(f);
            BigDecimal x0 = requireMeasure(baseline, f);
            BigDecimal x1 = requireMeasure(incident, f);
            y0 = y0.add(c.multiply(x0, MC), MC);
            y1 = y1.add(c.multiply(x1, MC), MC);
            BigDecimal phi = c.multiply(x1.subtract(x0, MC), MC);
            contributions.add(new FactorContribution(f, phi));
            sumContrib = sumContrib.add(phi, MC);
        }

        BigDecimal movement = y1.subtract(y0, MC);
        BigDecimal residual = movement.subtract(sumContrib, MC).abs();
        return buildValidatedDecomposition(
                DecompositionMode.ADDITIVE_EXACT, y0, y1, movement, contributions, residual
        );
    }

    public DecompositionResult decomposeProductOfPowersShapley(
            Map<String, Integer> exponents,
            Map<String, BigDecimal> baseline,
            Map<String, BigDecimal> incident
    ) {
        List<String> factors = List.copyOf(exponents.keySet());
        validateFactorCount(factors.size());

        FormulaAst productAst = null;
        for (String f : factors) {
            int exp = exponents.get(f);
            if (exp == 0) {
                throw new IllegalArgumentException("Exponent for " + f + " must be nonzero");
            }
            FormulaAst term = powAst(FormulaAst.measure(f), Math.abs(exp));
            if (exp < 0) {
                term = FormulaAst.safeDiv(FormulaAst.constant(BigDecimal.ONE), term);
            }
            productAst = productAst == null ? term : FormulaAst.mul(productAst, term);
        }
        return decomposeGeneralShapley(productAst, factors, baseline, incident, DecompositionMode.PRODUCT_OF_POWERS_SHAPLEY);
    }

    public DecompositionResult decomposeGeneralShapley(
            FormulaAst formula,
            List<String> factors,
            Map<String, BigDecimal> baseline,
            Map<String, BigDecimal> incident
    ) {
        return decomposeGeneralShapley(formula, factors, baseline, incident, DecompositionMode.GENERAL_FORMULA_SHAPLEY);
    }

    private DecompositionResult decomposeGeneralShapley(
            FormulaAst formula,
            List<String> factors,
            Map<String, BigDecimal> baseline,
            Map<String, BigDecimal> incident,
            DecompositionMode mode
    ) {
        int k = factors.size();
        validateFactorCount(k);

        int totalCoalitions = 1 << k;
        BigDecimal[] coalitionValues = new BigDecimal[totalCoalitions];
        try {
            for (int mask = 0; mask < totalCoalitions; mask++) {
                Map<String, BigDecimal> state = new HashMap<>(baseline);
                for (int i = 0; i < k; i++) {
                    String f = factors.get(i);
                    BigDecimal val = ((mask & (1 << i)) != 0)
                            ? requireMeasure(incident, f)
                            : requireMeasure(baseline, f);
                    state.put(f, val);
                }
                coalitionValues[mask] = evaluateAst(formula, state);
            }
        } catch (ArithmeticException ex) {
            return new DecompositionResult(
                    mode, "UNDEFINED", null, null, null, List.of(), null, ex.getMessage()
            );
        }

        BigDecimal[] factorials = new BigDecimal[k + 1];
        factorials[0] = BigDecimal.ONE;
        for (int i = 1; i <= k; i++) {
            factorials[i] = factorials[i - 1].multiply(BigDecimal.valueOf(i), MC);
        }

        List<FactorContribution> contributions = new ArrayList<>(k);
        BigDecimal sumContrib = BigDecimal.ZERO;
        for (int i = 0; i < k; i++) {
            BigDecimal phi = BigDecimal.ZERO;
            int bit = 1 << i;
            for (int mask = 0; mask < totalCoalitions; mask++) {
                if ((mask & bit) != 0) {
                    continue;
                }
                int s = Integer.bitCount(mask);
                BigDecimal weight = factorials[s]
                        .multiply(factorials[k - s - 1], MC)
                        .divide(factorials[k], MC);
                BigDecimal marginal = coalitionValues[mask | bit].subtract(coalitionValues[mask], MC);
                phi = phi.add(weight.multiply(marginal, MC), MC);
            }
            contributions.add(new FactorContribution(factors.get(i), phi));
            sumContrib = sumContrib.add(phi, MC);
        }

        BigDecimal y0 = coalitionValues[0];
        BigDecimal y1 = coalitionValues[totalCoalitions - 1];
        BigDecimal movement = y1.subtract(y0, MC);
        BigDecimal residual = movement.subtract(sumContrib, MC).abs();
        return buildValidatedDecomposition(mode, y0, y1, movement, contributions, residual);
    }

    /**
     * T2 segment localization: additive delta or symmetric Midpoint Marshall-Edgeworth ratio allocation.
     */
    public LocalizationResult localizeRatioSegments(List<SegmentInput> segments) {
        if (segments == null || segments.isEmpty()) {
            return new LocalizationResult(true, BigDecimal.ZERO, List.of(), "INCONCLUSIVE", "No segments supplied");
        }

        BigDecimal a0 = BigDecimal.ZERO;
        BigDecimal b0 = BigDecimal.ZERO;
        BigDecimal a1 = BigDecimal.ZERO;
        BigDecimal b1 = BigDecimal.ZERO;

        for (SegmentInput seg : segments) {
            a0 = a0.add(seg.baselineNumerator(), MC);
            b0 = b0.add(seg.baselineDenominator(), MC);
            a1 = a1.add(seg.incidentNumerator(), MC);
            b1 = b1.add(seg.incidentDenominator(), MC);
        }

        if (b0.compareTo(BigDecimal.ZERO) == 0 || b1.compareTo(BigDecimal.ZERO) == 0) {
            return new LocalizationResult(true, null, List.of(), "UNDEFINED", "Zero total denominator in baseline or incident");
        }

        BigDecimal y0 = a0.divide(b0, MC);
        BigDecimal y1 = a1.divide(b1, MC);
        BigDecimal yMid = y0.add(y1, MC).divide(BigDecimal.valueOf(2), MC);
        BigDecimal two = BigDecimal.valueOf(2);

        List<SegmentContribution> out = new ArrayList<>(segments.size());
        BigDecimal sumEffects = BigDecimal.ZERO;

        for (SegmentInput seg : segments) {
            if (seg.baselineDenominator().compareTo(BigDecimal.ZERO) == 0
                    || seg.incidentDenominator().compareTo(BigDecimal.ZERO) == 0) {
                return new LocalizationResult(
                        true, y1.subtract(y0, MC), List.of(), "UNSUPPORTED",
                        "Entering/exiting segment with zero denominator requires explicit counterfactual policy: " + seg.segmentKey()
                );
            }
            BigDecimal w0 = seg.baselineDenominator().divide(b0, MC);
            BigDecimal w1 = seg.incidentDenominator().divide(b1, MC);
            BigDecimal r0 = seg.baselineNumerator().divide(seg.baselineDenominator(), MC);
            BigDecimal r1 = seg.incidentNumerator().divide(seg.incidentDenominator(), MC);

            BigDecimal wMid = w0.add(w1, MC).divide(two, MC);
            BigDecimal rMid = r0.add(r1, MC).divide(two, MC);

            BigDecimal within = wMid.multiply(r1.subtract(r0, MC), MC);
            BigDecimal mix = w1.subtract(w0, MC).multiply(rMid.subtract(yMid, MC), MC);
            BigDecimal total = within.add(mix, MC);

            out.add(new SegmentContribution(seg.segmentKey(), within, mix, total));
            sumEffects = sumEffects.add(total, MC);
        }

        BigDecimal movement = y1.subtract(y0, MC);
        BigDecimal tolerance = RELATIVE_CONSERVATION_TOLERANCE.multiply(BigDecimal.ONE.max(movement.abs()), MC);
        String status = movement.subtract(sumEffects, MC).abs().compareTo(tolerance) <= 0 ? "COMPLETE" : "FAILED_CONSERVATION";
        return new LocalizationResult(true, movement, List.copyOf(out), status, null);
    }

    private static DecompositionResult buildValidatedDecomposition(
            DecompositionMode mode,
            BigDecimal y0,
            BigDecimal y1,
            BigDecimal movement,
            List<FactorContribution> contributions,
            BigDecimal residual
    ) {
        BigDecimal tolerance = RELATIVE_CONSERVATION_TOLERANCE.multiply(BigDecimal.ONE.max(movement.abs()), MC);
        boolean conserved = residual.compareTo(tolerance) <= 0;
        return new DecompositionResult(
                mode,
                conserved ? "COMPLETE" : "FAILED_CONSERVATION",
                y0,
                y1,
                movement,
                List.copyOf(contributions),
                residual,
                conserved ? null : "Residual exceeds 1e-6 relative conservation tolerance"
        );
    }

    private static FormulaAst powAst(FormulaAst base, int absExp) {
        FormulaAst acc = base;
        for (int i = 1; i < absExp; i++) {
            acc = FormulaAst.mul(acc, base);
        }
        return acc;
    }

    private static BigDecimal requireMeasure(Map<String, BigDecimal> map, String factor) {
        BigDecimal val = map.get(factor);
        if (val == null) {
            throw new IllegalArgumentException("Missing factor value: " + factor);
        }
        return val;
    }

    private static void validateFactorCount(int count) {
        if (count <= 0 || count > MAX_SHAPLEY_FACTORS) {
            throw new IllegalArgumentException("Factor count must be between 1 and " + MAX_SHAPLEY_FACTORS);
        }
    }
}
