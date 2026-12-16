package za.co.mawa.bes.service.v2;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import za.co.mawa.bes.entity.v2.MembershipDependentEntity;
import za.co.mawa.bes.enums.MembershipClaimDeceasedType;
import za.co.mawa.bes.enums.MembershipDependentStatus;
import za.co.mawa.bes.repository.v2.MembershipDependentRepository;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MembershipTombstoneEligibilityGuardTest {
    @Mock MembershipDependentRepository dependents;
    @InjectMocks MembershipClaimService claims;

    @Test
    void refusesUnapprovedDependentAndMainMember() {
        var dependent = new MembershipDependentEntity();
        dependent.setStatus(MembershipDependentStatus.ACTIVE);
        dependent.setTombstoneEligible(false);
        when(dependents.findFirstByMembershipIdAndDependentPartnerIdOrderByCreatedAtDesc("m1", "p1"))
                .thenReturn(Optional.of(dependent));
        assertThrows(IllegalArgumentException.class,
                () -> claims.requireTombstoneEligibleDependent("m1", "p1", MembershipClaimDeceasedType.DEPENDENT));
        assertThrows(IllegalArgumentException.class,
                () -> claims.requireTombstoneEligibleDependent("m1", "p1", MembershipClaimDeceasedType.MAIN_MEMBER));
    }

    @Test
    void allowsOnlyApprovedActiveOrDeceasedDependentRelationships() {
        var dependent = new MembershipDependentEntity();
        dependent.setTombstoneEligible(true);
        dependent.setStatus(MembershipDependentStatus.ACTIVE);
        when(dependents.findFirstByMembershipIdAndDependentPartnerIdOrderByCreatedAtDesc("m1", "p1"))
                .thenReturn(Optional.of(dependent));
        assertDoesNotThrow(() -> claims.requireTombstoneEligibleDependent("m1", "p1", MembershipClaimDeceasedType.DEPENDENT));
        dependent.setStatus(MembershipDependentStatus.DECEASED);
        assertDoesNotThrow(() -> claims.requireTombstoneEligibleDependent("m1", "p1", MembershipClaimDeceasedType.DEPENDENT));
        dependent.setStatus(MembershipDependentStatus.REMOVED);
        assertThrows(IllegalArgumentException.class,
                () -> claims.requireTombstoneEligibleDependent("m1", "p1", MembershipClaimDeceasedType.DEPENDENT));
    }
}
