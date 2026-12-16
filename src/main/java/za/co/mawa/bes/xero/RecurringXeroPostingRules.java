package za.co.mawa.bes.xero;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/** Side-effect-free, conservative controls for the initial test posting path. */
public final class RecurringXeroPostingRules {
    private RecurringXeroPostingRules() { }

    public static boolean allowed(boolean enabled, String profile, String pairs, String tenant, String organisation) {
        if (!enabled || !("local".equals(profile) || "dev".equals(profile)) || pairs == null || pairs.isBlank()
                || tenant == null || organisation == null) return false;
        var tenants = new HashMap<String, String>();
        var organisations = new HashSet<String>();
        try {
            for (String entry : pairs.split(",", -1)) {
                String[] pair = entry.trim().split("=", -1);
                if (pair.length != 2 || !pair[0].matches("[A-Za-z0-9_-]{1,64}")) return false;
                String org = canonicalUuid(pair[1]);
                if (tenants.putIfAbsent(pair[0], org) != null || !organisations.add(org)) return false;
            }
            return canonicalUuid(organisation).equals(tenants.get(tenant));
        } catch (IllegalArgumentException ex) { return false; }
    }

    public static String canonicalUuid(String value) {
        if (value == null || !value.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
            throw new IllegalArgumentException("Expected a full Xero UUID");
        return UUID.fromString(value).toString().toLowerCase(Locale.ROOT);
    }

    public static void verifyStandardAmounts(long net, long tax, long total, BigDecimal rate) {
        if (net <= 0 || tax <= 0 || rate == null || rate.signum() <= 0 || rate.compareTo(new BigDecimal("100")) > 0)
            throw new IllegalArgumentException("Initial posting requires a positive standard VAT amount and rate");
        long calculated = BigDecimal.valueOf(net).multiply(rate).movePointLeft(2)
                .setScale(0, RoundingMode.HALF_UP).longValueExact();
        if (calculated != tax || Math.addExact(net, tax) != total)
            throw new IllegalArgumentException("Approved net, VAT and gross do not reconcile");
    }

    public static String fingerprint(String... fields) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String field : fields) {
                if (field == null) digest.update(ByteBuffer.allocate(4).putInt(-1).array());
                else {
                    byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                    digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                    digest.update(bytes);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 is required", e); }
    }
}
