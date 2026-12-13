package com.translator.onboarding;

import com.translator.onboarding.CatalogSpecModels.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Shared publication and compilation checks for reviewed catalog policies.
 * @author navneet.prabhakar
 */
public final class CatalogRules {
    private CatalogRules() {}

    public enum Test { TRUE, FALSE, NULL, NOT_NULL }
    public record RequiredTest(FieldSpec field, Test test) {}

    private static final Pattern REQUIRED = Pattern.compile(
            "([A-Za-z_][A-Za-z0-9_$]*)\\s*(?:=\\s*(TRUE|FALSE)|IS\\s+(NOT\\s+)?NULL)", Pattern.CASE_INSENSITIVE);

    public static List<RequiredTest> validateSource(DataSourceSpec source, Map<String, DataSourceSpec> catalog) {
        RlsPolicySpec policy = source.rlsPolicy();
        require(policy != null && policy.mode() != null, "Source requires rlsPolicy");
        var fields = new HashSet<String>();
        for (FieldSpec field : source.fields()) {
            require(field.name() != null && !field.name().isBlank() && field.name().matches("[A-Za-z0-9_.$ ]{1,63}")
                    && field.logicalType() != null && field.nativeType() != null && fields.add(field.name().toLowerCase(Locale.ROOT)), "Invalid or ambiguous field");
        }
        switch (policy.mode()) {
            case DIRECT_COLUMN -> require("STRING".equals(serverField(source, policy.tenantColumn()).logicalType()),
                    "Tenant field must be text");
            case JOIN_LOOKUP -> {
                DataSourceSpec target = policy.lookupSourceId() == null ? null : catalog.get(policy.lookupSourceId());
                require(target != null && !target.id().equals(source.id()) && target.rlsPolicy() != null
                        && target.rlsPolicy().mode() == RlsMode.DIRECT_COLUMN, "Lookup requires a direct tenant policy");
                require(policy.tenantColumn() != null && policy.tenantColumn().equals(target.rlsPolicy().tenantColumn()),
                        "Inconsistent lookup tenant field");
                FieldSpec local = serverField(source, policy.localKey());
                FieldSpec key = serverField(target, policy.lookupKey());
                require(local.logicalType().equals(key.logicalType()), "Incompatible lookup keys");
                if (policy.localTenantColumn() != null) {
                    require("STRING".equals(serverField(source, policy.localTenantColumn()).logicalType()),
                            "Invalid tenant correlation");
                } else {
                    require(Boolean.TRUE.equals(policy.globallyUniqueLookupKey()) && key.primaryKey()
                            && target.fields().stream().filter(FieldSpec::primaryKey).count() == 1,
                            "Lookup requires tenant correlation or verified global uniqueness");
                }
            }
            case EXEMPT_PUBLIC_DIM -> require(source.fields().stream().allMatch(f -> f.accessPolicy() == AccessPolicy.PUBLIC),
                    "Public dimension contains restricted fields");
        }
        require(policy.claims().size() <= 16, "Too many claim bindings");
        for (ClaimBinding claim : policy.claims()) {
            require(claim.claim() != null && !claim.claim().isBlank() && claim.logicalType() != null
                    && claim.logicalType().equals(serverField(source, claim.column()).logicalType()), "Invalid claim binding");
        }
        String fragment = source.mandatoryPredicate();
        if (fragment == null || fragment.isBlank()) return List.of();
        require(fragment.length() <= 1024, "Mandatory predicate too long");
        List<RequiredTest> tests = new ArrayList<>();
        for (String term : fragment.strip().split("(?i)\\s+AND\\s+", -1)) {
            var m = REQUIRED.matcher(term);
            require(tests.size() < 16 && m.matches(), "Unsupported mandatory predicate");
            var field = serverField(source, m.group(1));
            if (m.group(2) != null) {
                require("BOOLEAN".equals(field.logicalType()), "Boolean field required");
                tests.add(new RequiredTest(field, Test.valueOf(m.group(2).toUpperCase(Locale.ROOT))));
            } else {
                tests.add(new RequiredTest(field, m.group(3) == null ? Test.NULL : Test.NOT_NULL));
            }
        }
        return List.copyOf(tests);
    }

    public static void validateJoin(AcceptedRelationship rel, DataSourceSpec left, DataSourceSpec right) {
        require(left != null && right != null && !left.id().equals(right.id()), "Invalid relationship sources");
        require("INNER".equalsIgnoreCase(rel.joinType()) || "LEFT".equalsIgnoreCase(rel.joinType()), "Invalid join type");
        var l = new HashSet<String>();
        var r = new HashSet<String>();
        require(rel.keys().size() <= 8, "Too many join keys");
        for (JoinKey key : rel.keys()) {
            FieldSpec a = left.findField(key.leftColumn());
            FieldSpec b = right.findField(key.rightColumn());
            require(a != null && b != null && l.add(a.name()) && r.add(b.name()), "Invalid join key");
            require(a.accessPolicy() == AccessPolicy.PUBLIC && b.accessPolicy() == AccessPolicy.PUBLIC
                    && a.logicalType().equals(b.logicalType()), "Restricted or incompatible join key");
        }
    }

    public static boolean verifiedGrain(AcceptedRelationship rel, Map<String,DataSourceSpec> sources) {
        var left=sources.get(rel.leftSourceId());
        var right=sources.get(rel.rightSourceId());
        if (left==null || right==null) return false;
        return switch (rel.cardinality()) {
            case MANY_TO_ONE -> coversKey(right,rel.keys().stream().map(JoinKey::rightColumn).toList());
            case ONE_TO_MANY -> coversKey(left,rel.keys().stream().map(JoinKey::leftColumn).toList());
            case ONE_TO_ONE -> coversKey(left,rel.keys().stream().map(JoinKey::leftColumn).toList())
                    && coversKey(right,rel.keys().stream().map(JoinKey::rightColumn).toList());
            case UNKNOWN,MANY_TO_MANY -> true;
        };
    }

    private static boolean coversKey(DataSourceSpec source,List<String> keys) {
        var primary=source.fields().stream().filter(FieldSpec::primaryKey).map(FieldSpec::name).toList();
        return !primary.isEmpty() && keys.containsAll(primary);
    }

    private static FieldSpec serverField(DataSourceSpec source, String name) {
        FieldSpec field = source.findField(name);
        require(field != null && (field.accessPolicy() == AccessPolicy.PUBLIC || field.accessPolicy() == AccessPolicy.FILTER_ONLY),
                "Missing or restricted policy field");
        return field;
    }

    private static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }
}
