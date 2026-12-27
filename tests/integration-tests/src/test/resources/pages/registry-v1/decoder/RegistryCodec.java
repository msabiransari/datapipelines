package co.datapipelines.pages.witness;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Test only. The strict format-1 decoder of the serving-image fixture in this directory. It takes the place of the
 * shipped codec at the one boundary that both the registry probe and runtime admission read through. It writes nothing.
 */
public final class RegistryCodec {
    public static final RegistryCodec INSTANCE = new RegistryCodec();

    private static final Set<String> MEMBERS =
        Set.of("format", "generation", "installation_id", "state", "mixed_routing", "witness_target", "reservations", "retirements");
    private static final Set<String> RESERVATION = Set.of("installation_id", "workspace_id", "binding_id", "target");
    private static final Set<String> TARGET = Set.of("host", "port", "database", "schema", "system_identifier");

    private RegistryCodec() {}

    public EnrollmentRecord decode(byte[] input) {
        Map<String, Object> root = WitnessCoordinates.INSTANCE.document(input);
        require(root.keySet().equals(MEMBERS), "members");
        require(Long.valueOf(1).equals(root.get("format")), "format");
        Map<BindingTuple, SettlementPackage> bindings = new HashMap<>();
        for (Object item : (List<?>) root.get("reservations")) {
            Map<?, ?> fields = (Map<?, ?>) item;
            require(fields.keySet().equals(RESERVATION), "reservation");
            // Format 1 records no settlement choice; this package reads every tuple as an ordinary one.
            require(bindings.put(tuple(fields), SettlementPackage.ORDINARY) == null, "duplicate");
        }
        return new EnrollmentRecord(
            (Long) root.get("generation"),
            UUID.fromString((String) root.get("installation_id")),
            EnrollmentPhase.valueOf(((String) root.get("state")).toUpperCase(java.util.Locale.ROOT)),
            (Boolean) root.get("mixed_routing"),
            WitnessCoordinates.INSTANCE.location((Map<?, ?>) root.get("witness_target")),
            bindings,
            ((List<?>) root.get("retirements")).stream().map(value -> retirement((Map<?, ?>) value)).toList());
    }

    public byte[] encode(EnrollmentRecord record) {
        throw new UnsupportedOperationException("the format-1 fixture never writes");
    }

    private static BindingTuple tuple(Map<?, ?> fields) {
        Map<?, ?> target = (Map<?, ?>) fields.get("target");
        require(target.keySet().equals(TARGET), "target");
        Map<Object, Object> server = new LinkedHashMap<>(target);
        server.remove("system_identifier");
        server.put("kind", "postgres");
        return new BindingTuple(
            UUID.fromString((String) fields.get("installation_id")),
            UUID.fromString((String) fields.get("workspace_id")),
            UUID.fromString((String) fields.get("binding_id")),
            new PhysicalTarget(
                (WitnessLocation.Postgres) WitnessCoordinates.INSTANCE.location(server), (String) target.get("system_identifier")));
    }

    private static Retirement retirement(Map<?, ?> fields) {
        return new Retirement(
            UUID.fromString((String) fields.get("installation_id")),
            WitnessCoordinates.INSTANCE.location((Map<?, ?>) fields.get("witness_target")),
            (String) fields.get("operator"),
            (String) fields.get("reason"),
            java.time.Instant.parse((String) fields.get("time")),
            (String) fields.get("isolation_evidence"),
            UUID.fromString((String) fields.get("receipt_id")));
    }

    private static void require(boolean condition, String member) {
        if (!condition) throw new IllegalArgumentException("Not a format-1 registry: " + member);
    }
}
