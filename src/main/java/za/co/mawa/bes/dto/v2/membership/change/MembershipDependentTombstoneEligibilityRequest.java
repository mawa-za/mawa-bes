package za.co.mawa.bes.dto.v2.membership.change;

import lombok.Data;

/** A reason is mandatory for a dependent's manually approved TOMBSTONE entitlement. */
@Data
public class MembershipDependentTombstoneEligibilityRequest {
    private String reason;
}
