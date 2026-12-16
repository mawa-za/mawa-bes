package za.co.mawa.bes.service.v2;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.jdbc.core.JdbcTemplate;
import za.co.mawa.bes.dto.v2.ApprovalRequestResponse;
import za.co.mawa.bes.dto.v2.ApprovalSubmitRequest;
import za.co.mawa.bes.dto.v2.membership.change.*;
import za.co.mawa.bes.entity.v2.*;
import za.co.mawa.bes.enums.*;
import za.co.mawa.bes.repository.PartnerRepository;
import za.co.mawa.bes.repository.v2.*;
import za.co.mawa.bes.service.PartnerService;
import za.co.mawa.bes.service.SettingService;
import za.co.mawa.bes.utils.Status;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class MembershipChangeService {
    private static final String CONFIG_ID = "DEFAULT";
    private static final int DEFAULT_WAITING_PERIOD_MONTHS = 3;

    private final MembershipRepository membershipRepository;
    private final MembershipPlanRepository membershipPlanRepository;
    private final MembershipChangeConfigurationRepository configurationRepository;
    private final MembershipChangeRequestRepository changeRequestRepository;
    private final MembershipPlanHistoryRepository planHistoryRepository;
    private final MembershipPremiumPlanHistoryRepository premiumPlanHistoryRepository;
    private final MembershipChangeAuditRepository auditRepository;
    private final PartnerRepository partnerRepository;
    private final MembershipDependentRepository membershipDependentRepository;
    private final MembershipClaimRepository membershipClaimRepository;
    private final MembershipPlanPremiumRuleService membershipPlanPremiumRuleService;
    private final MembershipUpdateHandlerRegistry membershipUpdateHandlerRegistry;
    private final PartnerService partnerService;
    private final SettingService settingService;
    private final ObjectProvider<ApprovalService> approvalServiceProvider;
    private final ObjectMapper objectMapper;
    private final MembershipActionGuardService membershipActionGuardService;
    private final JdbcTemplate jdbcTemplate;

    @Transactional(readOnly = true)
    public MembershipChangeConfigurationDto getConfiguration() {
        MembershipChangeConfigurationEntity entity = configurationRepository.findById(CONFIG_ID)
                .orElseGet(() -> MembershipChangeConfigurationEntity.builder()
                        .id(CONFIG_ID)
                        .planChangeWaitingPeriodMonths(DEFAULT_WAITING_PERIOD_MONTHS)
                        .build());
        return toConfigurationDto(entity);
    }

    @Transactional
    public MembershipChangeConfigurationDto updateConfiguration(MembershipChangeConfigurationDto request, String actor) {
        if (request == null || request.getPlanChangeWaitingPeriodMonths() == null) {
            throw new IllegalArgumentException("Plan-change waiting period is required");
        }
        if (request.getPlanChangeWaitingPeriodMonths() < 0 || request.getPlanChangeWaitingPeriodMonths() > 120) {
            throw new IllegalArgumentException("Plan-change waiting period must be between 0 and 120 months");
        }
        MembershipChangeConfigurationEntity entity = configurationRepository.findById(CONFIG_ID)
                .orElseGet(() -> MembershipChangeConfigurationEntity.builder().id(CONFIG_ID).build());
        entity.setPlanChangeWaitingPeriodMonths(request.getPlanChangeWaitingPeriodMonths());
        entity.setUpdatedAt(LocalDateTime.now());
        entity.setUpdatedBy(actor(actor));
        return toConfigurationDto(configurationRepository.save(entity));
    }

    @Transactional
    public MembershipChangeResponse requestTransfer(String membershipId, MembershipTransferRequest request, String actor) {
        MembershipEntity membership = getMembershipForUpdate(membershipId);
        membershipActionGuardService.requireActionable(membership);
        requireNoOpenChange(membershipId);
        String newMemberId = clean(request == null ? null : request.getNewMemberId());
        if (newMemberId == null) throw new IllegalArgumentException("New member is required");
        if (newMemberId.equals(membership.getMemberId())) throw new IllegalArgumentException("The selected partner is already the membership holder");
        if (!partnerRepository.existsById(newMemberId)) throw new IllegalArgumentException("New member partner was not found: " + newMemberId);
        if (!membershipDependentRepository.existsByMembershipIdAndDependentPartnerIdAndStatus(
                membershipId, newMemberId, MembershipDependentStatus.ACTIVE)) {
            throw new IllegalArgumentException(
                    "Membership can only be transferred to an active dependent on the same membership");
        }

        String reason = requireReason(request.getReason());
        String actionBy = actor(actor);
        MembershipChangeRequestEntity change = MembershipChangeRequestEntity.builder()
                .membershipId(membership.getId())
                .changeType(MembershipChangeType.TRANSFER)
                .status(MembershipChangeStatus.PENDING_APPROVAL)
                .oldMemberId(membership.getMemberId())
                .newMemberId(newMemberId)
                .oldPlanId(membership.getPlanId())
                .newPlanId(membership.getPlanId())
                .waitingPeriodMonths(0)
                .reason(reason)
                .requestedAt(LocalDateTime.now())
                .requestedBy(actionBy)
                .updatedAt(LocalDateTime.now())
                .updatedBy(actionBy)
                .build();
        change = changeRequestRepository.save(change);
        audit(change, "REQUESTED", Map.of("memberId", membership.getMemberId()), Map.of("memberId", newMemberId), change.getReason(), actionBy);
        ApprovalRequestResponse approval = submit(change, membership, ApprovalType.MEMBERSHIP_TRANSFER, actionBy);
        change.setApprovalRequestId(approval.getId());
        change.setUpdatedAt(LocalDateTime.now());
        return toResponse(changeRequestRepository.save(change));
    }

    @Transactional
    public MembershipChangeResponse requestPlanChange(String membershipId, MembershipPlanChangeRequest request, String actor) {
        MembershipEntity membership = getMembershipForUpdate(membershipId);
        membershipActionGuardService.requireActionable(membership);
        synchronizeEffectiveChanges(membership.getId(), LocalDate.now(), actor(actor));
        membership = getMembershipForUpdate(membershipId);
        requireNoOpenChange(membershipId);
        String newPlanId = clean(request == null ? null : request.getNewPlanId());
        if (newPlanId == null) throw new IllegalArgumentException("New membership plan is required");
        if (newPlanId.equals(membership.getPlanId())) throw new IllegalArgumentException("The selected plan is already active on the membership");
        MembershipPlanEntity newPlan = membershipPlanRepository.findById(newPlanId)
                .orElseThrow(() -> new IllegalArgumentException("Membership plan not found: " + newPlanId));
        if (!Boolean.TRUE.equals(newPlan.getActive())) throw new IllegalArgumentException("The selected membership plan is inactive");

        String reason = requireReason(request.getReason());
        String actionBy = actor(actor);
        int waitingMonths = configurationRepository.findById(CONFIG_ID)
                .map(MembershipChangeConfigurationEntity::getPlanChangeWaitingPeriodMonths)
                .orElse(DEFAULT_WAITING_PERIOD_MONTHS);
        MembershipChangeRequestEntity change = MembershipChangeRequestEntity.builder()
                .membershipId(membership.getId())
                .changeType(MembershipChangeType.PLAN_CHANGE)
                .status(MembershipChangeStatus.PENDING_APPROVAL)
                .oldMemberId(membership.getMemberId())
                .newMemberId(membership.getMemberId())
                .oldPlanId(membership.getPlanId())
                .newPlanId(newPlanId)
                .waitingPeriodMonths(waitingMonths)
                .reason(reason)
                .requestedAt(LocalDateTime.now())
                .requestedBy(actionBy)
                .updatedAt(LocalDateTime.now())
                .updatedBy(actionBy)
                .build();
        change = changeRequestRepository.save(change);
        audit(change, "REQUESTED", Map.of("planId", membership.getPlanId()), Map.of("planId", newPlanId, "waitingPeriodMonths", waitingMonths), change.getReason(), actionBy);
        ApprovalRequestResponse approval = submit(change, membership, ApprovalType.MEMBERSHIP_PLAN_CHANGE, actionBy);
        change.setApprovalRequestId(approval.getId());
        change.setUpdatedAt(LocalDateTime.now());
        return toResponse(changeRequestRepository.save(change));
    }

    @Transactional
    public MembershipChangeResponse requestMerge(String primaryMembershipId, MembershipMergeRequest request, String actor) {
        MembershipEntity primary = getMembershipForUpdate(primaryMembershipId);
        membershipActionGuardService.requireActionable(primary);
        String sourceId = clean(request == null ? null : request.getSourceMembershipId());
        if (sourceId == null) throw new IllegalArgumentException("Source membership is required");
        if (sourceId.equals(primaryMembershipId)) throw new IllegalArgumentException("A membership cannot be merged into itself");
        MembershipEntity source = getMembershipForUpdate(sourceId);
        membershipActionGuardService.requireActionable(source);
        if ("MERGED".equalsIgnoreCase(primary.getStatus()) || "MERGED".equalsIgnoreCase(source.getStatus())) {
            throw new IllegalArgumentException("A membership that has already been merged cannot be used in another merge");
        }
        requireNoOpenChange(primaryMembershipId);
        requireNoOpenChange(sourceId);
        requireNoPendingMergeBlockers(primaryMembershipId);
        requireNoPendingMergeBlockers(sourceId);

        String actionBy = actor(actor);
        MembershipChangeRequestEntity change = MembershipChangeRequestEntity.builder()
                .membershipId(primaryMembershipId)
                .sourceMembershipId(sourceId)
                .changeType(MembershipChangeType.MERGE)
                .status(MembershipChangeStatus.PENDING_APPROVAL)
                .oldMemberId(source.getMemberId())
                .newMemberId(primary.getMemberId())
                .oldPlanId(source.getPlanId())
                .newPlanId(primary.getPlanId())
                .effectiveDate(LocalDate.now())
                .reason(requireReason(request == null ? null : request.getReason()))
                .requestedAt(LocalDateTime.now()).requestedBy(actionBy)
                .updatedAt(LocalDateTime.now()).updatedBy(actionBy).build();
        change = changeRequestRepository.save(change);
        audit(change, "REQUESTED",
                Map.of("membershipId", sourceId, "membershipNumber", source.getMembershipNo()),
                Map.of("membershipId", primaryMembershipId, "membershipNumber", primary.getMembershipNo()),
                change.getReason(), actionBy);
        ApprovalRequestResponse approval = submit(change, primary, ApprovalType.MEMBERSHIP_MERGE, actionBy);
        change.setApprovalRequestId(approval.getId());
        return toResponse(changeRequestRepository.save(change));
    }

    @Transactional
    public MembershipChangeResponse requestDateChange(
            String membershipId,
            MembershipDateChangeRequest request,
            String actor
    ) {
        MembershipEntity membership = getMembershipForUpdate(membershipId);
        membershipActionGuardService.requireActionable(membership);
        requireNoOpenChange(membershipId);
        if (request == null || (request.getStartDate() == null && request.getEffectiveDate() == null)) {
            throw new IllegalArgumentException("A new membership start date or effective date is required");
        }

        LocalDate newStartDate = request.getStartDate() == null
                ? membership.getStartDate() : request.getStartDate();
        LocalDate newEffectiveDate = request.getEffectiveDate() == null
                ? membership.getBenefitEligibleFrom() : request.getEffectiveDate();
        if (newStartDate == null) throw new IllegalArgumentException("Membership start date is required");
        if (newEffectiveDate != null && newEffectiveDate.isBefore(newStartDate)) {
            throw new IllegalArgumentException("Membership effective date cannot be before its start date");
        }
        if (newStartDate.equals(membership.getStartDate())
                && java.util.Objects.equals(newEffectiveDate, membership.getBenefitEligibleFrom())) {
            throw new IllegalArgumentException("The requested dates are unchanged");
        }

        String actionBy = actor(actor);
        MembershipChangeRequestEntity change = MembershipChangeRequestEntity.builder()
                .membershipId(membershipId)
                .changeType(MembershipChangeType.DATE_CHANGE)
                .status(MembershipChangeStatus.PENDING_APPROVAL)
                .oldMemberId(membership.getMemberId()).newMemberId(membership.getMemberId())
                .oldPlanId(membership.getPlanId()).newPlanId(membership.getPlanId())
                .oldStartDate(membership.getStartDate()).newStartDate(newStartDate)
                .oldMembershipEffectiveDate(membership.getBenefitEligibleFrom())
                .newMembershipEffectiveDate(newEffectiveDate)
                .reason(requireReason(request.getReason()))
                .requestedAt(LocalDateTime.now()).requestedBy(actionBy)
                .updatedAt(LocalDateTime.now()).updatedBy(actionBy)
                .build();
        change = changeRequestRepository.save(change);
        audit(change, "REQUESTED", dateValues(change, false), dateValues(change, true),
                change.getReason(), actionBy);
        ApprovalRequestResponse approval = submit(change, membership, ApprovalType.MEMBERSHIP_DATE_CHANGE, actionBy);
        change.setApprovalRequestId(approval.getId());
        return toResponse(changeRequestRepository.save(change));
    }


    @Transactional
    public MembershipChangeResponse requestDependentAdd(
            String membershipId,
            MembershipDependentAddRequest request,
            String actor
    ) {
        MembershipEntity membership = getMembershipForUpdate(membershipId);
        membershipActionGuardService.requireActionable(membership);
        String partnerId = clean(request == null ? null : request.getDependentPartnerId());
        if (partnerId == null) throw new IllegalArgumentException("Dependent is required");
        DependentType dependentType = request == null ? null : request.getDependentType();
        if (dependentType == null || dependentType == DependentType.ANY || dependentType == DependentType.MAIN_MEMBER) {
            throw new IllegalArgumentException("A valid dependent relationship is required");
        }
        validateDependentPartner(membership, partnerId, null);
        requireNoConflictingDependentChange(membershipId, null, partnerId);
        if (membershipDependentRepository.existsVisibleByMembershipIdAndPartnerId(
                membershipId, partnerId,
                Set.of(MembershipDependentStatus.ACTIVE, MembershipDependentStatus.DECEASED))) {
            throw new IllegalArgumentException("The selected person is already linked to this membership");
        }
        MembershipPlanEntity plan = membershipPlanRepository.findById(membership.getPlanId())
                .orElseThrow(() -> new IllegalArgumentException("Membership plan not found"));
        int maximum = plan.getMaxDependents() == null ? 0 : plan.getMaxDependents();
        long current = dependentCapacityCount(membershipId)
                + changeRequestRepository.countByMembershipIdAndChangeTypeAndStatusIn(
                    membershipId, MembershipChangeType.ADD_DEPENDENT,
                    List.of(MembershipChangeStatus.PENDING_APPROVAL, MembershipChangeStatus.APPROVED_SCHEDULED));
        if (maximum > 0 && current >= maximum) {
            throw new IllegalStateException("The plan allows a maximum of " + maximum
                    + " dependents. Deceased dependents remain part of this count.");
        }

        String actionBy = actor(actor);
        MembershipChangeRequestEntity change = MembershipChangeRequestEntity.builder()
                .membershipId(membershipId)
                .changeType(MembershipChangeType.ADD_DEPENDENT)
                .status(MembershipChangeStatus.PENDING_APPROVAL)
                .oldMemberId(membership.getMemberId())
                .newMemberId(membership.getMemberId())
                .oldPlanId(membership.getPlanId())
                .newPlanId(membership.getPlanId())
                .newDependentPartnerId(partnerId)
                .newDependentType(dependentType.name())
                .waitingPeriodMonths(plan.getWaitingPeriodMonths() == null ? DEFAULT_WAITING_PERIOD_MONTHS : plan.getWaitingPeriodMonths())
                .effectiveDate(LocalDate.now().plusMonths(plan.getWaitingPeriodMonths() == null ? DEFAULT_WAITING_PERIOD_MONTHS : plan.getWaitingPeriodMonths()))
                .reason(requireReason(request == null ? null : request.getReason()))
                .requestedAt(LocalDateTime.now())
                .requestedBy(actionBy)
                .updatedAt(LocalDateTime.now())
                .updatedBy(actionBy)
                .build();
        change = changeRequestRepository.save(change);
        audit(change, "REQUESTED", null,
                Map.of("dependentPartnerId", partnerId, "dependentType", dependentType.name()),
                change.getReason(), actionBy);
        return submitOrApplyDependentChange(change, membership, actionBy);
    }

    @Transactional
    public MembershipChangeResponse requestDependentRemove(
            String membershipId,
            String dependentId,
            MembershipDependentRemoveRequest request,
            String actor
    ) {
        MembershipEntity membership = getMembershipForUpdate(membershipId);
        membershipActionGuardService.requireActionable(membership);
        MembershipDependentEntity existing = getVisibleDependent(membershipId, dependentId);
        if (hasFinalisedClaim(membershipId, existing.getDependentPartnerId())) {
            throw new IllegalArgumentException("A dependent with a finalised claim cannot be removed from membership history");
        }
        requireNoConflictingDependentChange(membershipId, existing.getId(), null);

        String actionBy = actor(actor);
        MembershipChangeRequestEntity change = MembershipChangeRequestEntity.builder()
                .membershipId(membershipId)
                .changeType(MembershipChangeType.REMOVE_DEPENDENT)
                .status(MembershipChangeStatus.PENDING_APPROVAL)
                .oldMemberId(membership.getMemberId())
                .newMemberId(membership.getMemberId())
                .oldPlanId(membership.getPlanId())
                .newPlanId(membership.getPlanId())
                .oldDependentId(existing.getId())
                .oldDependentPartnerId(existing.getDependentPartnerId())
                .oldDependentType(existing.getDependentType() == null ? null : existing.getDependentType().name())
                .waitingPeriodMonths(0)
                .effectiveDate(LocalDate.now())
                .reason(requireReason(request == null ? null : request.getReason()))
                .requestedAt(LocalDateTime.now())
                .requestedBy(actionBy)
                .updatedAt(LocalDateTime.now())
                .updatedBy(actionBy)
                .build();
        change = changeRequestRepository.save(change);
        audit(change, "REQUESTED",
                Map.of("dependentId", existing.getId(),
                        "dependentPartnerId", existing.getDependentPartnerId(),
                        "dependentType", existing.getDependentType().name()),
                null, change.getReason(), actionBy);
        return submitOrApplyDependentChange(change, membership, actionBy);
    }

    @Transactional
    public MembershipChangeResponse requestDependentReplace(
            String membershipId,
            String dependentId,
            MembershipDependentReplaceRequest request,
            String actor
    ) {
        MembershipEntity membership = getMembershipForUpdate(membershipId);
        membershipActionGuardService.requireActionable(membership);
        MembershipDependentEntity existing = getVisibleDependent(membershipId, dependentId);
        if (existing.getStatus() == MembershipDependentStatus.DECEASED) {
            throw new IllegalArgumentException("A deceased dependent cannot be replaced");
        }

        String partnerId = clean(request == null ? null : request.getDependentPartnerId());
        if (partnerId == null) throw new IllegalArgumentException("Replacement dependent is required");
        DependentType dependentType = request == null ? null : request.getDependentType();
        if (dependentType == null || dependentType == DependentType.ANY || dependentType == DependentType.MAIN_MEMBER) {
            throw new IllegalArgumentException("A valid replacement relationship is required");
        }
        if (partnerId.equals(existing.getDependentPartnerId())) {
            throw new IllegalArgumentException("Replacement dependent must be a different person");
        }
        validateDependentPartner(membership, partnerId, existing.getDependentPartnerId());
        requireNoConflictingDependentChange(membershipId, existing.getId(), partnerId);
        if (membershipDependentRepository.existsVisibleByMembershipIdAndPartnerId(
                        membershipId, partnerId,
                        Set.of(MembershipDependentStatus.ACTIVE, MembershipDependentStatus.DECEASED))) {
            throw new IllegalArgumentException("The replacement person is already linked to this membership");
        }

        String actionBy = actor(actor);
        MembershipChangeRequestEntity change = MembershipChangeRequestEntity.builder()
                .membershipId(membershipId)
                .changeType(MembershipChangeType.REPLACE_DEPENDENT)
                .status(MembershipChangeStatus.PENDING_APPROVAL)
                .oldMemberId(membership.getMemberId())
                .newMemberId(membership.getMemberId())
                .oldPlanId(membership.getPlanId())
                .newPlanId(membership.getPlanId())
                .oldDependentId(existing.getId())
                .oldDependentPartnerId(existing.getDependentPartnerId())
                .newDependentPartnerId(partnerId)
                .oldDependentType(existing.getDependentType() == null ? null : existing.getDependentType().name())
                .newDependentType(dependentType.name())
                .waitingPeriodMonths(0)
                .effectiveDate(LocalDate.now())
                .reason(requireReason(request == null ? null : request.getReason()))
                .requestedAt(LocalDateTime.now())
                .requestedBy(actionBy)
                .updatedAt(LocalDateTime.now())
                .updatedBy(actionBy)
                .build();
        change = changeRequestRepository.save(change);
        audit(change, "REQUESTED",
                Map.of("dependentId", existing.getId(),
                        "dependentPartnerId", existing.getDependentPartnerId(),
                        "dependentType", existing.getDependentType().name()),
                Map.of("dependentPartnerId", partnerId, "dependentType", dependentType.name()),
                change.getReason(), actionBy);
        return submitOrApplyDependentChange(change, membership, actionBy);
    }

    /** Historic death is recorded on this membership only, after final approval. */
    @Transactional
    public MembershipChangeResponse requestDependentDeceased(
            String membershipId, String dependentId,
            MembershipDependentDeceasedRequest request, String actor) {
        MembershipEntity membership = getMembershipForUpdate(membershipId);
        membershipActionGuardService.requireActionable(membership);
        MembershipDependentEntity dependent = getVisibleDependent(membershipId, dependentId);
        if (dependent.getStatus() != MembershipDependentStatus.ACTIVE) {
            throw new IllegalArgumentException("Only active dependents may be marked deceased");
        }
        if (request == null || request.getDeceasedDate() == null) {
            throw new IllegalArgumentException("Date of death is required");
        }
        LocalDate deathDate = request.getDeceasedDate();
        if (deathDate.isAfter(LocalDate.now()) || (membership.getStartDate() != null
                && deathDate.isBefore(membership.getStartDate()))) {
            throw new IllegalArgumentException("Date of death must be between membership start and today");
        }
        if (membershipClaimRepository.existsByMembershipIdAndDeceasedPartnerIdAndStatusNot(
                membershipId, dependent.getDependentPartnerId(), MembershipClaimStatus.CANCELLED)) {
            throw new IllegalArgumentException("An existing claim must be reviewed before recording historic death");
        }
        requireNoConflictingDependentChange(membershipId, dependentId, null);
        String actionBy = actor(actor);
        MembershipChangeRequestEntity change = dependentActionRequest(
                membership, dependent, MembershipChangeType.MARK_DEPENDENT_DECEASED,
                requireReason(request.getReason()), actionBy);
        change.setEffectiveDate(deathDate);
        change = changeRequestRepository.save(change);
        audit(change, "REQUESTED", dependentOldValue(change),
                Map.of("status", "DECEASED", "deceasedDate", deathDate.toString()), change.getReason(), actionBy);
        return submitRequiredDependentApproval(change, membership, actionBy);
    }

    /** Waive only the dependent's waiting period; other claim guards stay in force. */
    @Transactional
    public MembershipChangeResponse requestDependentEligibility(
            String membershipId, String dependentId,
            MembershipDependentEligibilityRequest request, String actor) {
        MembershipEntity membership = getMembershipForUpdate(membershipId);
        membershipActionGuardService.requireActionable(membership);
        MembershipDependentEntity dependent = getVisibleDependent(membershipId, dependentId);
        if (dependent.getStatus() != MembershipDependentStatus.ACTIVE) {
            throw new IllegalArgumentException("Only active dependents may receive an eligibility override");
        }
        if (dependent.getEffectiveFrom() == null || !dependent.getEffectiveFrom().isAfter(LocalDate.now())) {
            throw new IllegalArgumentException("This dependent is already eligible under the dependent waiting-period rule");
        }
        LocalDate eligibleFrom = request == null || request.getEligibleFrom() == null
                ? LocalDate.now() : request.getEligibleFrom();
        if (eligibleFrom.isAfter(LocalDate.now())
                || (membership.getStartDate() != null && eligibleFrom.isBefore(membership.getStartDate()))
                || !eligibleFrom.isBefore(dependent.getEffectiveFrom())) {
            throw new IllegalArgumentException("Requested eligibility date must be within the membership's coverage "
                    + "period, no later than today, and before the existing dependent benefit date");
        }
        requireNoConflictingDependentChange(membershipId, dependentId, null);
        String actionBy = actor(actor);
        MembershipChangeRequestEntity change = dependentActionRequest(
                membership, dependent, MembershipChangeType.OVERRIDE_DEPENDENT_WAITING_PERIOD,
                requireReason(request == null ? null : request.getReason()), actionBy);
        // No effect until final approval; approvers can review any requested backdating.
        change.setEffectiveDate(eligibleFrom);
        change = changeRequestRepository.save(change);
        audit(change, "REQUESTED", dependentOldValue(change),
                Map.of("benefitEffectiveDate", eligibleFrom.toString()), change.getReason(), actionBy);
        return submitRequiredDependentApproval(change, membership, actionBy);
    }

    /** Request a separate manual approval; eligibility remains false until the approval is final. */
    @Transactional
    public MembershipChangeResponse requestDependentTombstoneEligibility(
            String membershipId, String dependentId,
            MembershipDependentTombstoneEligibilityRequest request, String actor) {
        MembershipEntity membership = getMembershipForUpdate(membershipId);
        membershipActionGuardService.requireActionable(membership);
        MembershipDependentEntity dependent = getVisibleDependent(membershipId, dependentId);
        if (!Set.of(MembershipDependentStatus.ACTIVE, MembershipDependentStatus.DECEASED)
                .contains(dependent.getStatus())) {
            throw new IllegalArgumentException("Only active or deceased dependents may be made Tombstone eligible");
        }
        if (Boolean.TRUE.equals(dependent.getTombstoneEligible())) {
            throw new IllegalArgumentException("Dependent is already eligible for Tombstone claims");
        }
        requireNoConflictingDependentChange(membershipId, dependentId, null);
        String actionBy = actor(actor);
        MembershipChangeRequestEntity change = dependentActionRequest(
                membership, dependent, MembershipChangeType.MARK_DEPENDENT_TOMBSTONE_ELIGIBLE,
                requireReason(request == null ? null : request.getReason()), actionBy);
        change = changeRequestRepository.save(change);
        audit(change, "REQUESTED", dependentOldValue(change),
                Map.of("tombstoneEligible", true), change.getReason(), actionBy);
        return submitRequiredDependentApproval(change, membership, actionBy);
    }

    private MembershipChangeRequestEntity dependentActionRequest(
            MembershipEntity membership, MembershipDependentEntity dependent,
            MembershipChangeType type, String reason, String actor) {
        return MembershipChangeRequestEntity.builder()
                .membershipId(membership.getId()).changeType(type)
                .status(MembershipChangeStatus.PENDING_APPROVAL)
                .oldMemberId(membership.getMemberId()).newMemberId(membership.getMemberId())
                .oldPlanId(membership.getPlanId()).newPlanId(membership.getPlanId())
                .oldDependentId(dependent.getId())
                .oldDependentPartnerId(dependent.getDependentPartnerId())
                .oldDependentType(dependent.getDependentType() == null ? null : dependent.getDependentType().name())
                .oldDependentEffectiveFrom(dependent.getEffectiveFrom())
                .waitingPeriodMonths(0).reason(reason)
                .requestedAt(LocalDateTime.now()).requestedBy(actor)
                .updatedAt(LocalDateTime.now()).updatedBy(actor).build();
    }

    /** Unlike ordinary dependent additions, these sensitive actions ALWAYS require approval. */
    private MembershipChangeResponse submitRequiredDependentApproval(
            MembershipChangeRequestEntity change, MembershipEntity membership, String actor) {
        ApprovalType approvalType = switch (change.getChangeType()) {
            case MARK_DEPENDENT_DECEASED -> ApprovalType.MEMBERSHIP_DEPENDENT_DECEASED;
            case OVERRIDE_DEPENDENT_WAITING_PERIOD -> ApprovalType.MEMBERSHIP_DEPENDENT_CLAIM_ELIGIBILITY;
            case MARK_DEPENDENT_TOMBSTONE_ELIGIBLE -> ApprovalType.MEMBERSHIP_DEPENDENT_TOMBSTONE_ELIGIBILITY;
            default -> throw new IllegalArgumentException("Not a dedicated dependent approval action: " + change.getChangeType());
        };
        ApprovalRequestResponse approval = submit(change, membership, approvalType, actor);
        MembershipChangeRequestEntity persisted = changeRequestRepository.findById(change.getId()).orElseThrow();
        persisted.setApprovalRequestId(approval.getId());
        return toResponse(changeRequestRepository.save(persisted));
    }

    @Transactional(readOnly = true)
    public List<MembershipChangeResponse> listChanges(String membershipId) {
        return changeRequestRepository.findByMembershipIdOrderByRequestedAtDesc(membershipId).stream().map(this::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public List<MembershipChangeAuditResponse> listAudit(String membershipId) {
        return auditRepository.findByMembershipIdOrderByPerformedAtDesc(membershipId).stream().map(this::toAuditResponse).toList();
    }

    @Transactional
    public void approved(String changeRequestId, String actionBy) {
        MembershipChangeRequestEntity change = getChange(changeRequestId);
        if (change.getStatus() != MembershipChangeStatus.PENDING_APPROVAL) return;
        membershipActionGuardService.requireActionable(change.getMembershipId());
        String actor = actor(actionBy);
        change.setApprovedAt(LocalDateTime.now());
        change.setApprovedBy(actor);
        change.setUpdatedAt(LocalDateTime.now());
        change.setUpdatedBy(actor);
        if (change.getChangeType() == MembershipChangeType.DATE_CHANGE) {
            applyDateChange(change, actor);
        } else if (change.getChangeType() == MembershipChangeType.MERGE) {
            change.setEffectiveDate(LocalDate.now());
            changeRequestRepository.save(change);
            applyMerge(change, actor);
        } else if (change.getChangeType() == MembershipChangeType.TRANSFER) {
            change.setEffectiveDate(LocalDate.now());
            changeRequestRepository.save(change);
            audit(change, "APPROVED",
                    Map.of("memberId", change.getOldMemberId()),
                    Map.of("memberId", change.getNewMemberId(), "effectiveDate", change.getEffectiveDate().toString()),
                    "Membership transfer approved",
                    actor);
            applyTransfer(change, actor);
        } else if (isDependentChange(change.getChangeType())) {
            if (change.getChangeType() == MembershipChangeType.ADD_DEPENDENT) {
                // A pending add starts its waiting period on approval, not submission.
                int months = change.getWaitingPeriodMonths() == null ? DEFAULT_WAITING_PERIOD_MONTHS
                        : change.getWaitingPeriodMonths();
                change.setEffectiveDate(LocalDate.now().plusMonths(months));
            } else if (change.getChangeType() != MembershipChangeType.MARK_DEPENDENT_DECEASED
                    && change.getChangeType() != MembershipChangeType.OVERRIDE_DEPENDENT_WAITING_PERIOD
                    && change.getChangeType() != MembershipChangeType.MARK_DEPENDENT_TOMBSTONE_ELIGIBLE) {
                change.setEffectiveDate(LocalDate.now());
            }
            changeRequestRepository.save(change);
            audit(change, "APPROVED", dependentOldValue(change), dependentNewValue(change),
                    "Membership dependent change approved", actor);
            applyDependentChange(change, actor);
        } else {
            MembershipEntity membership = getMembershipForUpdate(change.getMembershipId());
            MembershipPlanEntity newPlan = membershipPlanRepository.findById(change.getNewPlanId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Approved membership plan no longer exists: " + change.getNewPlanId()));
            LocalDate today = LocalDate.now();
            ensureBaselineHistory(membership, actor);
            ensureBaselinePremiumHistory(membership, actor);

            long currentPremium = membership.getPremiumCents() == null ? 0L : membership.getPremiumCents();
            long newPremium = calculateTotalPremiumCents(membership.getId(), newPlan, today);
            boolean downgrade = isPlanDowngrade(change.getOldPlanId(), newPlan);

            applyPremiumPlanChange(change, membership, newPlan, today, actor);

            int waitingMonths = downgrade
                    ? 0
                    : (change.getWaitingPeriodMonths() == null
                        ? DEFAULT_WAITING_PERIOD_MONTHS : change.getWaitingPeriodMonths());
            change.setWaitingPeriodMonths(waitingMonths);
            change.setEffectiveDate(today.plusMonths(waitingMonths));
            change.setStatus(MembershipChangeStatus.APPROVED_SCHEDULED);
            change.setUpdatedAt(LocalDateTime.now());
            change.setUpdatedBy(actor);
            changeRequestRepository.save(change);

            Map<String, Object> approvedValues = new LinkedHashMap<>();
            approvedValues.put("planId", change.getNewPlanId());
            approvedValues.put("premiumCents", newPremium);
            approvedValues.put("premiumEffectiveDate", today.toString());
            approvedValues.put("benefitEffectiveDate", change.getEffectiveDate().toString());
            approvedValues.put("changeDirection", downgrade ? "DOWNGRADE" : "UPGRADE");
            audit(change, "APPROVED",
                    Map.of("planId", change.getOldPlanId(), "premiumCents", currentPremium),
                    approvedValues,
                    downgrade
                            ? "Membership downgrade approved; premium and benefits are effective immediately"
                            : "Membership upgrade approved; premium is effective immediately and upgraded benefits are waiting-period controlled",
                    actor);

            if (!change.getEffectiveDate().isAfter(today)) applyPlanChange(change, actor);
        }
    }

    private void applyMerge(MembershipChangeRequestEntity change, String actor) {
        MembershipEntity primary = getMembershipForUpdate(change.getMembershipId());
        MembershipEntity source = getMembershipForUpdate(change.getSourceMembershipId());
        if ("MERGED".equalsIgnoreCase(source.getStatus())) {
            if (primary.getId().equals(source.getMergedIntoMembershipId())) return;
            throw new IllegalStateException("Source membership has already been merged elsewhere");
        }

        // Move non-conflicting dependants. Duplicate people remain on the source as
        // historical rows and are visible through the permanent merge relationship.
        jdbcTemplate.update("""
            UPDATE membership_dependent s
            LEFT JOIN membership_dependent p
              ON p.membership_id = ?
             AND p.dependent_partner_id = s.dependent_partner_id
             AND p.status IN ('ACTIVE','DECEASED')
               SET s.membership_id = ?
             WHERE s.membership_id = ? AND p.id IS NULL
            """, primary.getId(), primary.getId(), source.getId());

        // Resolve duplicate obligations before moving source premiums. If one
        // duplicate is paid and the other is unpaid, retain the paid row. When
        // both are unpaid, retain the primary row.
        jdbcTemplate.update("""
            DELETE p FROM membership_premium p
            JOIN membership_premium s
              ON s.membership_id = ? AND s.period_yyyymm = p.period_yyyymm
             WHERE p.membership_id = ?
               AND COALESCE(p.paid_amount_cents, 0) = 0
               AND COALESCE(s.paid_amount_cents, 0) > 0
            """, source.getId(), primary.getId());
        jdbcTemplate.update("""
            DELETE s FROM membership_premium s
            JOIN membership_premium p
              ON p.membership_id = ? AND p.period_yyyymm = s.period_yyyymm
             WHERE s.membership_id = ?
               AND COALESCE(s.paid_amount_cents, 0) = 0
            """, primary.getId(), source.getId());

        // Move every remaining non-conflicting source obligation.
        jdbcTemplate.update("""
            UPDATE membership_premium s
            LEFT JOIN membership_premium p
              ON p.membership_id = ? AND p.period_yyyymm = s.period_yyyymm
               SET s.membership_id = ?
             WHERE s.membership_id = ? AND p.id IS NULL
            """, primary.getId(), primary.getId(), source.getId());

        updateMembershipReference("payment_batch", primary.getId(), source.getId());
        updateMembershipReference("receipt", primary.getId(), source.getId());
        updateMembershipReference("receipt_allocation", primary.getId(), source.getId());
        updateMembershipReference("manual_premium_receipt", primary.getId(), source.getId());
        updateMembershipReference("membership_claim", primary.getId(), source.getId());

        // Receipt allocations are reassigned during the merge, so rebuild the
        // destination obligations from the posted allocations. Without this,
        // a moved payment remains visible but its premium incorrectly stays UNPAID.
        recalculateMergedPremiumStatuses(primary.getId());

        String paidUpTo = jdbcTemplate.queryForObject("""
            SELECT MAX(period_yyyymm) FROM membership_premium
             WHERE membership_id IN (?, ?) AND status = 'PAID'
            """, String.class, primary.getId(), source.getId());
        primary.setPaidUpToPeriod(paidUpTo);
        primary.setUpdatedAt(LocalDateTime.now());
        primary.setUpdatedBy(actor);
        membershipRepository.save(primary);

        source.setStatus("MERGED");
        source.setEndDate(LocalDate.now());
        source.setMergedIntoMembershipId(primary.getId());
        source.setMergedAt(LocalDateTime.now());
        source.setMergedBy(actor);
        source.setUpdatedAt(LocalDateTime.now());
        source.setUpdatedBy(actor);
        membershipRepository.save(source);

        change.setStatus(MembershipChangeStatus.APPLIED);
        change.setAppliedAt(LocalDateTime.now());
        change.setAppliedBy(actor);
        change.setUpdatedAt(LocalDateTime.now());
        change.setUpdatedBy(actor);
        changeRequestRepository.save(change);
        audit(change, "APPLIED",
                Map.of("sourceMembershipId", source.getId(), "sourceMembershipNumber", source.getMembershipNo()),
                Map.of("primaryMembershipId", primary.getId(), "primaryMembershipNumber", primary.getMembershipNo(),
                       "paidUpToPeriod", paidUpTo == null ? "" : paidUpTo),
                "Membership merge applied", actor);
        membershipUpdateHandlerRegistry.handleUpdate(primary.getId());
    }

    private void applyDateChange(MembershipChangeRequestEntity change, String actor) {
        MembershipEntity membership = getMembershipForUpdate(change.getMembershipId());
        if (!java.util.Objects.equals(membership.getStartDate(), change.getOldStartDate())
                || !java.util.Objects.equals(membership.getBenefitEligibleFrom(), change.getOldMembershipEffectiveDate())) {
            throw new IllegalStateException("Membership dates changed after this request was submitted");
        }
        membership.setStartDate(change.getNewStartDate());
        membership.setBenefitEligibleFrom(change.getNewMembershipEffectiveDate());
        membership.setUpdatedAt(LocalDateTime.now());
        membership.setUpdatedBy(actor);
        membershipRepository.save(membership);

        String firstPremiumPeriod = YearMonth.from(change.getNewStartDate())
                .format(DateTimeFormatter.ofPattern("yyyyMM"));
        // Keep collected money as historical payment, but remove any balance
        // that would otherwise be outstanding before membership commencement.
        jdbcTemplate.update("""
            UPDATE membership_premium
               SET amount_cents = paid_amount_cents,
                   balance_cents = 0,
                   status = 'PAID',
                   updated_at = CURRENT_TIMESTAMP,
                   updated_by = ?
             WHERE membership_id = ? AND period_yyyymm < ?
               AND COALESCE(paid_amount_cents, 0) > 0
               AND COALESCE(balance_cents, 0) > 0
            """, actor, membership.getId(), firstPremiumPeriod);
        jdbcTemplate.update("""
            DELETE FROM membership_premium
             WHERE membership_id = ? AND period_yyyymm < ?
               AND COALESCE(paid_amount_cents, 0) = 0
            """, membership.getId(), firstPremiumPeriod);

        change.setEffectiveDate(LocalDate.now());
        change.setStatus(MembershipChangeStatus.APPLIED);
        change.setAppliedAt(LocalDateTime.now());
        change.setAppliedBy(actor);
        change.setUpdatedAt(LocalDateTime.now());
        change.setUpdatedBy(actor);
        changeRequestRepository.save(change);
        audit(change, "APPLIED", dateValues(change, false), dateValues(change, true),
                "Membership dates updated after approval", actor);
        membershipUpdateHandlerRegistry.handleUpdate(membership.getId());
    }

    private Map<String, Object> dateValues(MembershipChangeRequestEntity change, boolean proposed) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("startDate", proposed ? change.getNewStartDate() : change.getOldStartDate());
        values.put("effectiveDate", proposed
                ? change.getNewMembershipEffectiveDate() : change.getOldMembershipEffectiveDate());
        return values;
    }

    private void recalculateMergedPremiumStatuses(String membershipId) {
        jdbcTemplate.update("""
            UPDATE membership_premium premium
            LEFT JOIN (
                SELECT allocation.membership_id, allocation.period_yyyymm,
                       SUM(allocation.amount_cents) paid_cents
                  FROM receipt_allocation allocation
                  JOIN receipt r ON r.id = allocation.receipt_id
                 WHERE allocation.membership_id = ?
                   AND UPPER(allocation.status) = 'POSTED'
                   AND UPPER(r.status) = 'POSTED'
                 GROUP BY allocation.membership_id, allocation.period_yyyymm
            ) paid ON paid.membership_id = premium.membership_id
                  AND paid.period_yyyymm = premium.period_yyyymm
               SET premium.paid_amount_cents = LEAST(premium.amount_cents, COALESCE(paid.paid_cents, 0)),
                   premium.balance_cents = GREATEST(premium.amount_cents - COALESCE(paid.paid_cents, 0), 0),
                   premium.status = CASE
                       WHEN COALESCE(paid.paid_cents, 0) >= premium.amount_cents THEN 'PAID'
                       WHEN COALESCE(paid.paid_cents, 0) > 0 THEN 'PARTIALLY_PAID'
                       ELSE 'UNPAID'
                   END,
                   premium.updated_at = CURRENT_TIMESTAMP,
                   premium.updated_by = 'MEMBERSHIP_MERGE'
             WHERE premium.membership_id = ?
               AND UPPER(premium.status) NOT IN ('CANCELLED','WRITTEN_OFF','REVERSED')
            """, membershipId, membershipId);
    }

    private void updateMembershipReference(String table, String primaryId, String sourceId) {
        Set<String> allowed = Set.of("payment_batch", "receipt", "receipt_allocation",
                "manual_premium_receipt", "membership_claim");
        if (!allowed.contains(table)) throw new IllegalArgumentException("Unsupported membership reference table");
        jdbcTemplate.update("UPDATE " + table + " SET membership_id = ? WHERE membership_id = ?", primaryId, sourceId);
    }

    @Transactional
    public void rejected(String changeRequestId, String actionBy, boolean cancelled) {
        MembershipChangeRequestEntity change = getChange(changeRequestId);
        if (Set.of(MembershipChangeStatus.APPLIED, MembershipChangeStatus.REJECTED, MembershipChangeStatus.CANCELLED).contains(change.getStatus())) return;
        change.setStatus(cancelled ? MembershipChangeStatus.CANCELLED : MembershipChangeStatus.REJECTED);
        change.setUpdatedAt(LocalDateTime.now());
        change.setUpdatedBy(actor(actionBy));
        changeRequestRepository.save(change);
        audit(change, cancelled ? "CANCELLED" : "REJECTED", null, null, cancelled ? "Membership change cancelled" : "Membership change rejected", actor(actionBy));
    }

    @Transactional
    public void synchronizeEffectiveChanges(String membershipId, LocalDate asAt, String actor) {
        List<MembershipChangeRequestEntity> due = changeRequestRepository.findDueForMembershipForUpdate(
                membershipId,
                MembershipChangeStatus.APPROVED_SCHEDULED,
                asAt == null ? LocalDate.now() : asAt);
        for (MembershipChangeRequestEntity change : due) applyPlanChange(change, actor(actor));
    }

    @Transactional
    public int applyDuePlanChanges(LocalDate asAt, String actor) {
        List<MembershipChangeRequestEntity> due = changeRequestRepository.findDueForUpdate(
                MembershipChangeStatus.APPROVED_SCHEDULED,
                asAt == null ? LocalDate.now() : asAt);
        for (MembershipChangeRequestEntity change : due) {
            applyPlanChange(change, actor(actor));
        }
        return due.size();
    }

    @Transactional
    public String resolveCoveragePlanId(String membershipId, LocalDate eventDate, String actor) {
        MembershipEntity membership = getMembership(membershipId);
        LocalDate date = eventDate == null ? LocalDate.now() : eventDate;
        synchronizeEffectiveChanges(membershipId, LocalDate.now(), actor);
        ensureBaselineHistory(membership, actor(actor));
        return planHistoryRepository.findEffective(membershipId, date).stream()
                .findFirst().map(MembershipPlanHistoryEntity::getPlanId).orElse(membership.getPlanId());
    }

    @Transactional
    public void ensureBaselineHistory(MembershipEntity membership, String actor) {
        if (!planHistoryRepository.findByMembershipIdOrderByEffectiveFromAsc(membership.getId()).isEmpty()) return;
        LocalDate from = membership.getStartDate() != null ? membership.getStartDate()
                : membership.getJoinDate() != null ? membership.getJoinDate() : LocalDate.now();
        planHistoryRepository.save(MembershipPlanHistoryEntity.builder()
                .membershipId(membership.getId()).planId(membership.getPlanId()).effectiveFrom(from)
                .createdAt(LocalDateTime.now()).createdBy(actor(actor)).build());
    }

    private void ensureBaselinePremiumHistory(MembershipEntity membership, String actor) {
        if (!premiumPlanHistoryRepository.findByMembershipIdOrderByEffectiveFromAsc(membership.getId()).isEmpty()) return;
        LocalDate from = membership.getStartDate() != null ? membership.getStartDate()
                : membership.getJoinDate() != null ? membership.getJoinDate() : LocalDate.now();
        premiumPlanHistoryRepository.save(MembershipPremiumPlanHistoryEntity.builder()
                .membershipId(membership.getId())
                .planId(membership.getPlanId())
                .effectiveFrom(from)
                .createdAt(LocalDateTime.now())
                .createdBy(actor(actor))
                .build());
    }


    private MembershipChangeResponse submitOrApplyDependentChange(
            MembershipChangeRequestEntity change,
            MembershipEntity membership,
            String actor
    ) {
        if (requiresDependentApproval(membership)) {
            ApprovalRequestResponse approval = submit(
                    change, membership, ApprovalType.MEMBERSHIP_DEPENDENT_CHANGE, actor);
            change.setApprovalRequestId(approval.getId());
            change.setUpdatedAt(LocalDateTime.now());
            change.setUpdatedBy(actor);
            return toResponse(changeRequestRepository.save(change));
        }
        applyDependentChange(change, actor);
        return toResponse(changeRequestRepository.findById(change.getId()).orElseThrow());
    }

    private boolean requiresDependentApproval(MembershipEntity membership) {
        LocalDate createdDate = membership.getCreatedAt() == null
                ? membership.getStartDate() == null
                    ? membership.getJoinDate() == null ? LocalDate.now() : membership.getJoinDate()
                    : membership.getStartDate()
                : membership.getCreatedAt().toLocalDate();
        return !LocalDate.now().isBefore(createdDate.plusMonths(1));
    }

    private void validateDependentPartner(
            MembershipEntity membership,
            String partnerId,
            String currentPartnerId
    ) {
        if (partnerId.equals(membership.getMemberId())) {
            throw new IllegalArgumentException("The membership holder cannot also be added as a dependent");
        }
        var partner = partnerRepository.findById(partnerId)
                .orElseThrow(() -> new IllegalArgumentException("Dependent partner was not found: " + partnerId));
        if (Status.DECEASED.equalsIgnoreCase(partner.getStatus())
                && !partnerId.equals(currentPartnerId)
                && !(currentPartnerId == null && allowDeceasedDependentAdd())) {
            throw new IllegalArgumentException(
                    "A deceased partner cannot be added as a new dependent unless the membership policy override is enabled");
        }
    }

    private boolean allowDeceasedDependentAdd() {
        String configured = settingService.getSetting("ALLOW_DECEASED_DEPENDENT_ADD", "MEMBERSHIP");
        if (configured == null) return false;
        String value = configured.trim();
        return "1".equals(value)
                || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value)
                || "on".equalsIgnoreCase(value);
    }

    private MembershipDependentEntity getVisibleDependent(String membershipId, String dependentId) {
        MembershipDependentEntity dependent = membershipDependentRepository
                .findByIdAndMembershipId(dependentId, membershipId)
                .orElseThrow(() -> new IllegalArgumentException("Dependent was not found on this membership"));
        if (!Set.of(MembershipDependentStatus.ACTIVE, MembershipDependentStatus.DECEASED)
                .contains(dependent.getStatus())) {
            throw new IllegalArgumentException("The dependent is no longer active on this membership");
        }
        return dependent;
    }

    private void applyDependentChange(MembershipChangeRequestEntity change, String actor) {
        if (change.getStatus() == MembershipChangeStatus.APPLIED) return;
        LocalDate effectiveDate = change.getEffectiveDate() == null ? LocalDate.now() : change.getEffectiveDate();
        MembershipDependentEntity affected;

        switch (change.getChangeType()) {
            case ADD_DEPENDENT -> {
                MembershipEntity membership = getMembershipForUpdate(change.getMembershipId());
                MembershipPlanEntity plan = membershipPlanRepository.findById(membership.getPlanId())
                        .orElseThrow(() -> new IllegalStateException("Membership plan was not found"));
                int maximum = plan.getMaxDependents() == null ? 0 : plan.getMaxDependents();
                if (maximum > 0 && dependentCapacityCount(change.getMembershipId()) >= maximum) {
                    throw new IllegalStateException("Membership dependent limit reached before approval was applied");
                }
                affected = activateDependent(
                    change.getMembershipId(),
                    change.getNewDependentPartnerId(),
                    DependentType.valueOf(change.getNewDependentType()),
                    change,
                    effectiveDate,
                    actor
                );
            }
            case REMOVE_DEPENDENT -> {
                affected = getVisibleDependent(change.getMembershipId(), change.getOldDependentId());
                affected.setActive(false);
                affected.setStatus(MembershipDependentStatus.REMOVED);
                affected.setEffectiveTo(effectiveDate);
                affected.setStatusReason(change.getReason());
                affected.setSourceChangeRequestId(change.getId());
                affected.setUpdatedBy(actor);
                membershipDependentRepository.save(affected);
            }
            case MARK_DEPENDENT_DECEASED -> {
                affected = getVisibleDependent(change.getMembershipId(), change.getOldDependentId());
                if (affected.getStatus() != MembershipDependentStatus.ACTIVE) {
                    throw new IllegalStateException("Dependent is no longer active; review the death request");
                }
                if (effectiveDate.isAfter(LocalDate.now())) {
                    throw new IllegalStateException("Date of death cannot be in the future");
                }
                affected.setActive(false);
                affected.setStatus(MembershipDependentStatus.DECEASED);
                affected.setDeceasedDate(effectiveDate);
                affected.setEffectiveTo(effectiveDate);
                affected.setStatusReason(change.getReason());
                affected.setSourceChangeRequestId(change.getId());
                affected.setUpdatedBy(actor);
                membershipDependentRepository.save(affected);
            }
            case MARK_DEPENDENT_TOMBSTONE_ELIGIBLE -> {
                affected = getVisibleDependent(change.getMembershipId(), change.getOldDependentId());
                if (!Set.of(MembershipDependentStatus.ACTIVE, MembershipDependentStatus.DECEASED)
                        .contains(affected.getStatus())
                        || !java.util.Objects.equals(affected.getDependentPartnerId(), change.getOldDependentPartnerId())
                        || Boolean.TRUE.equals(affected.getTombstoneEligible())) {
                    throw new IllegalStateException("Dependent relationship or Tombstone eligibility changed; review the request");
                }
                affected.setTombstoneEligible(true);
                affected.setSourceChangeRequestId(change.getId());
                affected.setUpdatedBy(actor);
                membershipDependentRepository.save(affected);
            }
            case OVERRIDE_DEPENDENT_WAITING_PERIOD -> {
                affected = getVisibleDependent(change.getMembershipId(), change.getOldDependentId());
                if (affected.getStatus() != MembershipDependentStatus.ACTIVE
                        || !java.util.Objects.equals(affected.getEffectiveFrom(), change.getOldDependentEffectiveFrom())) {
                    throw new IllegalStateException("Dependent waiting period changed; review the eligibility request");
                }
                MembershipEntity membership = getMembership(change.getMembershipId());
                if (effectiveDate.isAfter(LocalDate.now())
                        || (membership.getStartDate() != null && effectiveDate.isBefore(membership.getStartDate()))
                        || !effectiveDate.isBefore(affected.getEffectiveFrom())) {
                    throw new IllegalStateException("Requested dependent eligibility date is no longer valid");
                }
                // Explicit approval is required for historical effective dates.
                affected.setEffectiveFrom(effectiveDate);
                affected.setStatusReason(change.getReason());
                affected.setSourceChangeRequestId(change.getId());
                affected.setUpdatedBy(actor);
                membershipDependentRepository.save(affected);
            }
            case REPLACE_DEPENDENT -> {
                MembershipDependentEntity previous = getVisibleDependent(
                        change.getMembershipId(), change.getOldDependentId());
                MembershipDependentEntity replacement = activateDependent(
                        change.getMembershipId(),
                        change.getNewDependentPartnerId(),
                        DependentType.valueOf(change.getNewDependentType()),
                        change,
                        effectiveDate,
                        actor
                );
                previous.setActive(false);
                previous.setStatus(MembershipDependentStatus.REPLACED);
                previous.setEffectiveTo(effectiveDate);
                previous.setStatusReason(change.getReason());
                previous.setSourceChangeRequestId(change.getId());
                previous.setReplacedByDependentId(replacement.getId());
                previous.setUpdatedBy(actor);
                membershipDependentRepository.save(previous);
                affected = replacement;
            }
            default -> throw new IllegalStateException("Unsupported dependent change type: " + change.getChangeType());
        }

        change.setStatus(MembershipChangeStatus.APPLIED);
        change.setAppliedAt(LocalDateTime.now());
        change.setAppliedBy(actor);
        change.setUpdatedAt(LocalDateTime.now());
        change.setUpdatedBy(actor);
        changeRequestRepository.save(change);
        membershipUpdateHandlerRegistry.handleUpdate(change.getMembershipId());
        audit(change, "APPLIED", dependentOldValue(change), dependentNewValue(change),
                "Membership dependent change applied", actor);
    }

    private MembershipDependentEntity activateDependent(
            String membershipId,
            String partnerId,
            DependentType dependentType,
            MembershipChangeRequestEntity change,
            LocalDate effectiveDate,
            String actor
    ) {
        MembershipDependentEntity dependent = membershipDependentRepository
                .findFirstByMembershipIdAndDependentPartnerIdOrderByCreatedAtDesc(membershipId, partnerId)
                .orElseGet(MembershipDependentEntity::new);
        if (dependent.getId() != null
                && Set.of(MembershipDependentStatus.ACTIVE, MembershipDependentStatus.DECEASED)
                .contains(dependent.getStatus())) {
            if (change.getChangeType() == MembershipChangeType.REPLACE_DEPENDENT
                    && dependent.getId().equals(change.getOldDependentId())) {
                dependent.setDependentType(dependentType);
                dependent.setUpdatedBy(actor);
                dependent.setSourceChangeRequestId(change.getId());
                return membershipDependentRepository.save(dependent);
            }
            throw new IllegalArgumentException("The dependent is already active on this membership");
        }
        dependent.setMembershipId(membershipId);
        dependent.setDependentPartnerId(partnerId);
        dependent.setDependentType(dependentType);
        dependent.setActive(true);
        dependent.setStatus(MembershipDependentStatus.ACTIVE);
        dependent.setEffectiveFrom(effectiveDate);
        dependent.setEffectiveTo(null);
        dependent.setDeceasedDate(null);
        // A removed dependent re-added on a new coverage period must be approved again.
        dependent.setTombstoneEligible(false);
        dependent.setStatusReason(null);
        dependent.setSourceChangeRequestId(change.getId());
        dependent.setReplacedByDependentId(null);
        if (dependent.getCreatedBy() == null) dependent.setCreatedBy(actor);
        dependent.setUpdatedBy(actor);
        return membershipDependentRepository.save(dependent);
    }

    private boolean isDependentChange(MembershipChangeType type) {
        return type == MembershipChangeType.ADD_DEPENDENT
                || type == MembershipChangeType.REMOVE_DEPENDENT
                || type == MembershipChangeType.REPLACE_DEPENDENT
                || type == MembershipChangeType.MARK_DEPENDENT_DECEASED
                || type == MembershipChangeType.OVERRIDE_DEPENDENT_WAITING_PERIOD
                || type == MembershipChangeType.MARK_DEPENDENT_TOMBSTONE_ELIGIBLE;
    }

    private Object dependentOldValue(MembershipChangeRequestEntity change) {
        if (clean(change.getOldDependentPartnerId()) == null) return null;
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("dependentId", change.getOldDependentId() == null ? "" : change.getOldDependentId());
        values.put("dependentPartnerId", change.getOldDependentPartnerId());
        values.put("dependentType", change.getOldDependentType());
        values.put("benefitEffectiveDate", change.getOldDependentEffectiveFrom());
        return values;

    }

    private Object dependentNewValue(MembershipChangeRequestEntity change) {
        if (change.getChangeType() == MembershipChangeType.MARK_DEPENDENT_DECEASED) {
            return Map.of("status", "DECEASED", "deceasedDate", change.getEffectiveDate().toString());
        }
        if (change.getChangeType() == MembershipChangeType.MARK_DEPENDENT_TOMBSTONE_ELIGIBLE) {
            return Map.of("tombstoneEligible", true);
        }
        if (change.getChangeType() == MembershipChangeType.OVERRIDE_DEPENDENT_WAITING_PERIOD) {
            return Map.of("benefitEffectiveDate", change.getEffectiveDate().toString());
        }
        if (clean(change.getNewDependentPartnerId()) == null) return null;
        return Map.of(
                "dependentPartnerId", change.getNewDependentPartnerId(),
                "dependentType", change.getNewDependentType() == null ? "" : change.getNewDependentType()
        );
    }

    private void applyTransfer(MembershipChangeRequestEntity change, String actor) {
        MembershipEntity membership = getMembership(change.getMembershipId());
        String previous = membership.getMemberId();
        membership.setMemberId(change.getNewMemberId());
        membership.setMemberStatus("ACTIVE");
        membership.setMemberDeceasedDate(null);
        membership.setUpdatedAt(LocalDateTime.now());
        membership.setUpdatedBy(actor);
        membershipRepository.save(membership);
        partnerService.addRole(change.getNewMemberId(), "MEMBER");
        if (previous != null && !previous.equals(change.getNewMemberId())
                && !membershipRepository.existsByMemberId(previous)
                && partnerService.getRoles(previous).contains("MEMBER")) {
            partnerService.removeRole(previous, "MEMBER");
        }
        change.setStatus(MembershipChangeStatus.APPLIED);
        change.setAppliedAt(LocalDateTime.now());
        change.setAppliedBy(actor);
        changeRequestRepository.save(change);
        audit(change, "APPLIED", Map.of("memberId", previous), Map.of("memberId", change.getNewMemberId()), "Membership transferred after approval", actor);
    }

    private void applyPlanChange(MembershipChangeRequestEntity change, String actor) {
        if (change.getStatus() == MembershipChangeStatus.APPLIED) return;
        MembershipEntity membership = getMembership(change.getMembershipId());
        ensureBaselineHistory(membership, actor);
        LocalDate effectiveDate = change.getEffectiveDate() == null ? LocalDate.now() : change.getEffectiveDate();
        MembershipPlanHistoryEntity current = planHistoryRepository
                .findFirstByMembershipIdAndEffectiveToIsNullOrderByEffectiveFromDesc(membership.getId()).orElse(null);
        if (current != null && current.getPlanId().equals(change.getNewPlanId())) {
            // Idempotent replay after a partial deployment.
        } else if (current != null && effectiveDate.equals(current.getEffectiveFrom())) {
            // A second zero-wait change approved on the same date replaces the
            // zero-day plan period instead of creating an invalid overlapping row.
            current.setPlanId(change.getNewPlanId());
            current.setSourceChangeRequestId(change.getId());
            planHistoryRepository.save(current);
        } else {
            if (current != null) {
                current.setEffectiveTo(effectiveDate.minusDays(1));
                planHistoryRepository.save(current);
            }
            planHistoryRepository.save(MembershipPlanHistoryEntity.builder()
                    .membershipId(membership.getId()).planId(change.getNewPlanId())
                    .effectiveFrom(effectiveDate).sourceChangeRequestId(change.getId())
                    .createdAt(LocalDateTime.now()).createdBy(actor).build());
        }

        // Deployments upgrading from the earlier all-at-once implementation may
        // still have scheduled requests whose premium was not changed on approval.
        // Apply that premium defensively before marking the benefit change complete.
        if (!change.getNewPlanId().equals(membership.getPlanId())) {
            MembershipPlanEntity plan = membershipPlanRepository.findById(change.getNewPlanId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Approved membership plan no longer exists: " + change.getNewPlanId()));
            ensureBaselinePremiumHistory(membership, actor);
            applyPremiumPlanChange(change, membership, plan, LocalDate.now(), actor);
        }

        change.setStatus(MembershipChangeStatus.APPLIED);
        change.setAppliedAt(LocalDateTime.now());
        change.setAppliedBy(actor);
        change.setUpdatedAt(LocalDateTime.now());
        change.setUpdatedBy(actor);
        changeRequestRepository.save(change);
        audit(change, "APPLIED",
                Map.of("coveragePlanId", change.getOldPlanId()),
                Map.of("coveragePlanId", change.getNewPlanId(), "benefitEffectiveDate", effectiveDate.toString()),
                "Approved membership plan benefits became effective",
                actor);
    }

    private void applyPremiumPlanChange(
            MembershipChangeRequestEntity change,
            MembershipEntity membership,
            MembershipPlanEntity newPlan,
            LocalDate effectiveDate,
            String actor
    ) {
        MembershipPremiumPlanHistoryEntity current = premiumPlanHistoryRepository
                .findFirstByMembershipIdAndEffectiveToIsNullOrderByEffectiveFromDesc(membership.getId())
                .orElse(null);
        if (current != null && current.getPlanId().equals(newPlan.getId())) {
            // Idempotent replay after a partially completed approval.
        } else if (current != null && effectiveDate.equals(current.getEffectiveFrom())) {
            current.setPlanId(newPlan.getId());
            current.setSourceChangeRequestId(change.getId());
            premiumPlanHistoryRepository.save(current);
        } else {
            if (current != null) {
                current.setEffectiveTo(effectiveDate.minusDays(1));
                premiumPlanHistoryRepository.save(current);
            }
            premiumPlanHistoryRepository.save(MembershipPremiumPlanHistoryEntity.builder()
                    .membershipId(membership.getId())
                    .planId(newPlan.getId())
                    .effectiveFrom(effectiveDate)
                    .sourceChangeRequestId(change.getId())
                    .createdAt(LocalDateTime.now())
                    .createdBy(actor)
                    .build());
        }

        membership.setPlanId(newPlan.getId());
        membership.setPremiumCents(calculateTotalPremiumCents(membership.getId(), newPlan, effectiveDate));
        membership.setUpdatedAt(LocalDateTime.now());
        membership.setUpdatedBy(actor);
        membershipRepository.save(membership);
    }

    private ApprovalRequestResponse submit(MembershipChangeRequestEntity change, MembershipEntity membership, ApprovalType approvalType, String actor) {
        ApprovalSubmitRequest request = new ApprovalSubmitRequest();
        request.setApprovalType(approvalType);
        request.setReferenceId(change.getId());
        request.setReferenceNo(membership.getMembershipNo());
        String membershipHolder = firstNonBlank(partnerName(membership.getMemberId()), membership.getMembershipNo());
        String changeLabel = change.getChangeType() == null
                ? "change"
                : change.getChangeType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
        request.setTitle(switch (approvalType) {
            case MEMBERSHIP_TRANSFER -> "Membership transfer - " + membership.getMembershipNo()
                    + " - " + partnerName(change.getOldMemberId()) + " to " + partnerName(change.getNewMemberId());
            case MEMBERSHIP_PLAN_CHANGE -> "Membership plan change - " + membership.getMembershipNo()
                    + " - " + membershipHolder + " - " + planName(change.getOldPlanId())
                    + " to " + planName(change.getNewPlanId());
            case MEMBERSHIP_DEPENDENT_DECEASED -> "Mark historic dependent deceased - "
                    + membership.getMembershipNo() + " - "
                    + firstNonBlank(partnerName(change.getOldDependentPartnerId()), membershipHolder);
            case MEMBERSHIP_DEPENDENT_TOMBSTONE_ELIGIBILITY -> "Request dependent Tombstone eligibility - "
                    + membership.getMembershipNo() + " - "
                    + firstNonBlank(partnerName(change.getOldDependentPartnerId()), membershipHolder);
            case MEMBERSHIP_DEPENDENT_CLAIM_ELIGIBILITY -> "Request dependent claim eligibility - "
                    + membership.getMembershipNo() + " - "
                    + firstNonBlank(partnerName(change.getOldDependentPartnerId()), membershipHolder);
            case MEMBERSHIP_DEPENDENT_CHANGE -> "Membership dependent " + changeLabel
                    + " - " + membership.getMembershipNo() + " - "
                    + firstNonBlank(
                    partnerName(change.getNewDependentPartnerId()),
                    partnerName(change.getOldDependentPartnerId()),
                    membershipHolder);
            case MEMBERSHIP_MERGE -> "Membership merge - " + membership.getMembershipNo();
            case MEMBERSHIP_DATE_CHANGE -> "Membership date change - " + membership.getMembershipNo();
            default -> "Membership change - " + membership.getMembershipNo() + " - " + membershipHolder;
        });
        request.setDescription(approvalDescription(change, membership, approvalType));
        request.setRequesterId(actor);
        request.setPayloadJson(toJson(buildApprovalPayload(change, membership, approvalType)));
        if (change.getChangeType() == MembershipChangeType.MARK_DEPENDENT_DECEASED
                || change.getChangeType() == MembershipChangeType.OVERRIDE_DEPENDENT_WAITING_PERIOD
                || change.getChangeType() == MembershipChangeType.MARK_DEPENDENT_TOMBSTONE_ELIGIBLE) {
            return approvalServiceProvider.getObject().submitForMandatoryApproval(request);
        }
        return approvalServiceProvider.getObject().submitForApproval(request);
    }

    private String approvalDescription(
            MembershipChangeRequestEntity change,
            MembershipEntity membership,
            ApprovalType approvalType
    ) {
        if (approvalType == ApprovalType.MEMBERSHIP_PLAN_CHANGE) {
            return "Review the current and proposed membership plans and premium impact. " +
                    "On approval the new premium is immediate; downgrades also apply benefits immediately, " +
                    "while upgrades apply the configured benefit waiting period. Reason: " + change.getReason();
        }
        if (approvalType == ApprovalType.MEMBERSHIP_TRANSFER) {
            return "Review the current and proposed membership holders before actioning. Reason: " + change.getReason();
        }
        if (approvalType == ApprovalType.MEMBERSHIP_DEPENDENT_DECEASED) {
            return "Verify the identity, historical date of death and supporting reason. Approval records the death on this membership only; it does not create a claim. Reason: "
                    + change.getReason();
        }
        if (approvalType == ApprovalType.MEMBERSHIP_DEPENDENT_TOMBSTONE_ELIGIBILITY) {
            return "Verify the dependent and Tombstone entitlement before marking the dependent eligible. "
                    + "This does not waive waiting periods or approve a Tombstone claim. Reason: " + change.getReason();
        }
        if (approvalType == ApprovalType.MEMBERSHIP_DEPENDENT_CLAIM_ELIGIBILITY) {
            return "Verify the dependent and explicitly requested benefit-effective date, including any backdating. This waives only the dependent waiting period and requires manual approval. Reason: "
                    + change.getReason();
        }
        if (approvalType == ApprovalType.MEMBERSHIP_DEPENDENT_CHANGE) {
            return "Review the dependent change, relationship, effective date, and request reason before actioning. " +
                    "Reason: " + change.getReason();
        }
        if (approvalType == ApprovalType.MEMBERSHIP_MERGE) {
            return "Review the primary and source memberships, dependants, premium periods, payments and claims before actioning. " +
                    "The source membership will become a read-only merged alias. Reason: " + change.getReason();
        }
        if (approvalType == ApprovalType.MEMBERSHIP_DATE_CHANGE) {
            return "Review the existing and proposed membership start and effective dates. " +
                    "On approval, outstanding premiums before the new start month will be removed. Reason: " +
                    change.getReason();
        }
        return change.getReason();
    }

    private Map<String, Object> buildApprovalPayload(
            MembershipChangeRequestEntity change,
            MembershipEntity membership,
            ApprovalType approvalType
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("membershipId", membership.getId());
        summary.put("membershipNumber", membership.getMembershipNo());
        summary.put("membershipHolder", partnerName(membership.getMemberId()));
        summary.put("membershipStatus", membership.getStatus());
        summary.put("changeType", change.getChangeType());
        summary.put("reason", change.getReason());
        summary.put("requestedAt", change.getRequestedAt());
        summary.put("requestedBy", change.getRequestedBy());
        payload.put("requestSummary", summary);

        Map<String, Object> current = new LinkedHashMap<>();
        Map<String, Object> proposed = new LinkedHashMap<>();
        Map<String, Object> impact = new LinkedHashMap<>();

        if (approvalType == ApprovalType.MEMBERSHIP_PLAN_CHANGE) {
            MembershipPlanEntity currentPlan = membershipPlanRepository.findById(change.getOldPlanId()).orElse(null);
            MembershipPlanEntity newPlan = membershipPlanRepository.findById(change.getNewPlanId()).orElse(null);
            int waitingMonths = change.getWaitingPeriodMonths() == null
                    ? DEFAULT_WAITING_PERIOD_MONTHS : change.getWaitingPeriodMonths();
            LocalDate premiumEffectiveDate = LocalDate.now();
            Long estimatedNewPremium = estimatedPremiumCents(membership.getId(), newPlan, premiumEffectiveDate);
            boolean downgrade = isPlanDowngrade(change.getOldPlanId(), newPlan);
            LocalDate benefitEffectiveDate = downgrade
                    ? premiumEffectiveDate
                    : premiumEffectiveDate.plusMonths(waitingMonths);

            current.put("planId", change.getOldPlanId());
            current.put("planCode", currentPlan == null ? null : currentPlan.getPlanCode());
            current.put("planName", planName(change.getOldPlanId()));
            current.put("monthlyPremiumCents", membership.getPremiumCents());
            current.put("maximumDependents", currentPlan == null ? null : currentPlan.getMaxDependents());

            proposed.put("planId", change.getNewPlanId());
            proposed.put("planCode", newPlan == null ? null : newPlan.getPlanCode());
            proposed.put("planName", planName(change.getNewPlanId()));
            proposed.put("basePremiumCents", newPlan == null ? null : newPlan.getPremiumCents());
            proposed.put("estimatedMonthlyPremiumCents", estimatedNewPremium);
            proposed.put("maximumDependents", newPlan == null ? null : newPlan.getMaxDependents());

            impact.put("changeDirection", downgrade ? "DOWNGRADE" : "UPGRADE");
            impact.put("premiumEffectiveDateIfApprovedToday", premiumEffectiveDate);
            impact.put("benefitWaitingPeriodMonths", downgrade ? 0 : waitingMonths);
            impact.put("benefitEffectiveDateIfApprovedToday", benefitEffectiveDate);
            impact.put("coverBeforeBenefitEffectiveDate", planName(change.getOldPlanId()));
            impact.put("coverFromBenefitEffectiveDate", planName(change.getNewPlanId()));
        } else if (approvalType == ApprovalType.MEMBERSHIP_TRANSFER) {
            current.put("memberId", change.getOldMemberId());
            current.put("memberName", partnerName(change.getOldMemberId()));
            proposed.put("memberId", change.getNewMemberId());
            proposed.put("memberName", partnerName(change.getNewMemberId()));
            impact.put("effectiveDate", "On final approval");
        } else if (approvalType == ApprovalType.MEMBERSHIP_DEPENDENT_CHANGE
                || approvalType == ApprovalType.MEMBERSHIP_DEPENDENT_DECEASED
                || approvalType == ApprovalType.MEMBERSHIP_DEPENDENT_CLAIM_ELIGIBILITY
                || approvalType == ApprovalType.MEMBERSHIP_DEPENDENT_TOMBSTONE_ELIGIBILITY) {
            current.put("dependentId", change.getOldDependentId());
            current.put("dependentPartnerId", change.getOldDependentPartnerId());
            current.put("dependentName", partnerName(change.getOldDependentPartnerId()));
            current.put("dependentType", change.getOldDependentType());
            proposed.put("dependentPartnerId", change.getNewDependentPartnerId());
            proposed.put("dependentName", partnerName(change.getNewDependentPartnerId()));
            proposed.put("dependentType", change.getNewDependentType());
            if (change.getChangeType() == MembershipChangeType.MARK_DEPENDENT_DECEASED) {
                current.put("status", "ACTIVE");
                current.put("benefitEffectiveDate", change.getOldDependentEffectiveFrom());
                proposed.put("status", "DECEASED");
                proposed.put("deceasedDate", change.getEffectiveDate());
                impact.put("claimEligibility", "Historical death recorded; this action does not create or authorise a claim");
            } else if (change.getChangeType() == MembershipChangeType.MARK_DEPENDENT_TOMBSTONE_ELIGIBLE) {
                current.put("tombstoneEligible", false);
                proposed.put("tombstoneEligible", true);
                impact.put("tombstoneEligibility", "Allows a TOMBSTONE claim after final approval, subject to all other claim rules");
            } else if (change.getChangeType() == MembershipChangeType.OVERRIDE_DEPENDENT_WAITING_PERIOD) {
                current.put("benefitEffectiveDate", change.getOldDependentEffectiveFrom());
                proposed.put("benefitEffectiveDate", change.getEffectiveDate());
                impact.put("claimEligibility", "Only the dependent waiting period is waived; all other checks remain");
                impact.put("retroactiveEligibility", change.getEffectiveDate() != null
                        && change.getEffectiveDate().isBefore(LocalDate.now()));
            } else {
                impact.put("effectiveDate", change.getEffectiveDate() == null ? "On final approval" : change.getEffectiveDate());
            }
        } else if (approvalType == ApprovalType.MEMBERSHIP_MERGE) {
            MembershipEntity source = membershipRepository.findById(change.getSourceMembershipId()).orElse(null);
            current.put("sourceMembershipId", change.getSourceMembershipId());
            current.put("sourceMembershipNumber", source == null ? null : source.getMembershipNo());
            current.put("sourceMember", source == null ? null : partnerName(source.getMemberId()));
            current.put("sourceStatus", source == null ? null : source.getStatus());
            current.put("sourcePlan", source == null ? null : planName(source.getPlanId()));
            proposed.put("primaryMembershipId", membership.getId());
            proposed.put("primaryMembershipNumber", membership.getMembershipNo());
            proposed.put("primaryMember", partnerName(membership.getMemberId()));
            proposed.put("primaryStatus", membership.getStatus());
            proposed.put("primaryPlan", planName(membership.getPlanId()));
            impact.put("sourceStatusAfterApproval", "MERGED");
            impact.put("effectiveDate", "On final approval");
        } else if (approvalType == ApprovalType.MEMBERSHIP_DATE_CHANGE) {
            current.putAll(dateValues(change, false));
            proposed.putAll(dateValues(change, true));
            current.put("membershipNumber", membership.getMembershipNo());
            current.put("membershipHolder", partnerName(membership.getMemberId()));
            current.put("planName", planName(membership.getPlanId()));
            current.put("joinDate", membership.getJoinDate());
            proposed.put("membershipNumber", membership.getMembershipNo());
            proposed.put("membershipHolder", partnerName(membership.getMemberId()));
            proposed.put("planName", planName(membership.getPlanId()));
            proposed.put("joinDate", membership.getJoinDate());
            String firstPeriod = YearMonth.from(change.getNewStartDate())
                    .format(DateTimeFormatter.ofPattern("yyyyMM"));
            Map<String, Object> adjustment = jdbcTemplate.queryForMap("""
                    SELECT COUNT(*) AS premiumRecordsBeforeNewStart,
                           COALESCE(SUM(CASE WHEN COALESCE(paid_amount_cents,0)=0 THEN 1 ELSE 0 END),0) AS unpaidPremiumRecordsToRemove,
                           COALESCE(SUM(CASE WHEN COALESCE(paid_amount_cents,0)>0 AND COALESCE(balance_cents,0)>0 THEN 1 ELSE 0 END),0) AS paidPremiumRecordsToAdjust,
                           COALESCE(SUM(CASE WHEN COALESCE(balance_cents,0)>0 THEN balance_cents ELSE 0 END),0) AS outstandingBalanceCentsBeforeNewStart
                    FROM membership_premium
                    WHERE membership_id = ? AND period_yyyymm < ?
                    """, membership.getId(), firstPeriod);
            impact.put("premiumAdjustmentPreview", adjustment);
            impact.put("premiumAdjustmentRule", "On final approval, delete unpaid pre-start premiums and retain paid amounts as history");
            impact.put("membershipEffectiveDateRule", "Membership benefit eligibility continues to apply to claims");
            summary.put("membershipPlan", planName(membership.getPlanId()));
            summary.put("membershipJoinDate", membership.getJoinDate());
            summary.put("paidUpToPeriod", membership.getPaidUpToPeriod());
        } else {
            payload.put("change", toResponse(change));
        }

        if (!current.isEmpty()) payload.put("currentValues", current);
        if (!proposed.isEmpty()) payload.put("proposedValues", proposed);
        if (!impact.isEmpty()) payload.put("approvalImpact", impact);
        payload.put("attachmentObjectIds", List.of(membership.getId(), change.getId()));
        return payload;
    }

    private String firstNonBlank(String... values) {
        if (values == null) return "Not specified";
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.trim();
        }
        return "Not specified";
    }

    private boolean isPlanDowngrade(String oldPlanId, MembershipPlanEntity newPlan) {
        if (newPlan == null) return false;
        MembershipPlanEntity currentPlan = membershipPlanRepository.findById(oldPlanId).orElse(null);
        if (currentPlan == null) return false;
        long oldBasePremium = currentPlan.getPremiumCents() == null ? 0L : currentPlan.getPremiumCents();
        long newBasePremium = newPlan.getPremiumCents() == null ? 0L : newPlan.getPremiumCents();
        return newBasePremium < oldBasePremium;
    }

    private Long estimatedPremiumCents(
            String membershipId,
            MembershipPlanEntity plan,
            LocalDate effectiveDate
    ) {
        if (plan == null) return null;
        try {
            return calculateTotalPremiumCents(membershipId, plan, effectiveDate);
        } catch (Exception ignored) {
            return plan.getPremiumCents();
        }
    }

    private void requireNoOpenChange(String membershipId) {
        List<MembershipChangeStatus> open = List.of(
                MembershipChangeStatus.PENDING_APPROVAL, MembershipChangeStatus.APPROVED_SCHEDULED);
        if (changeRequestRepository.existsByMembershipIdAndStatusIn(membershipId, open)
                || changeRequestRepository.existsBySourceMembershipIdAndStatusIn(membershipId, open)) {
            throw new IllegalStateException("This membership already has a pending or scheduled change");
        }
    }

    private void requireNoPendingMergeBlockers(String membershipId) {
        Integer pendingStatusActions = jdbcTemplate.queryForObject("""
            SELECT COUNT(*) FROM membership_status_change_request
             WHERE membership_id = ? AND status = 'PENDING_APPROVAL'
            """, Integer.class, membershipId);
        Integer pendingClaims = jdbcTemplate.queryForObject("""
            SELECT COUNT(*)
              FROM membership_claim c
              JOIN approval_request a ON a.reference_id = c.id
             WHERE c.membership_id = ? AND a.status = 'PENDING'
            """, Integer.class, membershipId);
        if ((pendingStatusActions != null && pendingStatusActions > 0)
                || (pendingClaims != null && pendingClaims > 0)) {
            throw new IllegalStateException(
                    "Complete the membership's pending status changes or claims before requesting a merge");
        }
    }

    private void requireNoConflictingDependentChange(
            String membershipId,
            String oldDependentId,
            String newDependentPartnerId
    ) {
        List<MembershipChangeStatus> openStatuses = List.of(
                MembershipChangeStatus.PENDING_APPROVAL,
                MembershipChangeStatus.APPROVED_SCHEDULED
        );
        List<MembershipChangeType> dependentChanges = List.of(
                MembershipChangeType.ADD_DEPENDENT,
                MembershipChangeType.REMOVE_DEPENDENT,
                MembershipChangeType.REPLACE_DEPENDENT,
                MembershipChangeType.MARK_DEPENDENT_DECEASED,
                MembershipChangeType.OVERRIDE_DEPENDENT_WAITING_PERIOD,
                MembershipChangeType.MARK_DEPENDENT_TOMBSTONE_ELIGIBLE
        );

        if (newDependentPartnerId != null
                && changeRequestRepository.existsByMembershipIdAndNewDependentPartnerIdAndChangeTypeInAndStatusIn(
                        membershipId, newDependentPartnerId, dependentChanges, openStatuses)) {
            throw new IllegalStateException("The selected person already has a pending dependent change on this membership");
        }

        if (oldDependentId != null
                && changeRequestRepository.existsByMembershipIdAndOldDependentIdAndChangeTypeInAndStatusIn(
                        membershipId, oldDependentId,
                        List.of(MembershipChangeType.REMOVE_DEPENDENT, MembershipChangeType.REPLACE_DEPENDENT,
                                MembershipChangeType.MARK_DEPENDENT_DECEASED,
                                MembershipChangeType.OVERRIDE_DEPENDENT_WAITING_PERIOD,
                                MembershipChangeType.MARK_DEPENDENT_TOMBSTONE_ELIGIBLE),
                        openStatuses)) {
            throw new IllegalStateException("The selected dependent already has a pending change requiring approval");
        }
    }

    private MembershipEntity getMembership(String id) {
        return membershipRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("Membership not found: " + id));
    }

    private MembershipEntity getMembershipForUpdate(String id) {
        return membershipRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new IllegalArgumentException("Membership not found: " + id));
    }

    private Long calculateTotalPremiumCents(String membershipId, MembershipPlanEntity plan, LocalDate effectiveDate) {
        long total = plan.getPremiumCents() == null ? 0L : plan.getPremiumCents();
        LocalDate ageDate = effectiveDate == null ? LocalDate.now() : effectiveDate;
        for (MembershipDependentEntity dependent : membershipDependentRepository.findByMembershipIdAndStatus(
                membershipId, MembershipDependentStatus.ACTIVE)) {
            var partner = partnerRepository.findById(dependent.getDependentPartnerId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Dependent partner not found while applying plan change: " + dependent.getDependentPartnerId()));
            if (partner.getBirthDate() == null) {
                throw new IllegalStateException(
                        "Dependent birth date is required before the approved plan change can take effect: " + partner.getId());
            }
            LocalDate birthDate = toLocalDate(partner.getBirthDate());
            int age = Period.between(birthDate, ageDate).getYears();
            total += membershipPlanPremiumRuleService.resolveAdditionalPremiumCents(
                    plan.getId(), dependent.getDependentType(), age);
        }
        return total;
    }

    private LocalDate toLocalDate(java.util.Date value) {
        if (value instanceof java.sql.Date sqlDate) {
            return sqlDate.toLocalDate();
        }
        return value.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }

    private MembershipChangeRequestEntity getChange(String id) {
        return changeRequestRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("Membership change request not found: " + id));
    }

    private void audit(MembershipChangeRequestEntity change, String event, Object oldValue, Object newValue, String details, String actor) {
        auditRepository.save(MembershipChangeAuditEntity.builder()
                .membershipId(change.getMembershipId()).changeRequestId(change.getId()).eventType(event)
                .oldValuesJson(oldValue == null ? null : toJson(oldValue))
                .newValuesJson(newValue == null ? null : toJson(newValue))
                .details(details).performedBy(actor(actor)).performedAt(LocalDateTime.now()).build());
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Unable to serialise membership change details", exception);
        }
    }

    private MembershipChangeConfigurationDto toConfigurationDto(MembershipChangeConfigurationEntity entity) {
        return MembershipChangeConfigurationDto.builder()
                .planChangeWaitingPeriodMonths(entity.getPlanChangeWaitingPeriodMonths())
                .updatedBy(entity.getUpdatedBy()).build();
    }

    private MembershipChangeResponse toResponse(MembershipChangeRequestEntity e) {
        return MembershipChangeResponse.builder().id(e.getId()).membershipId(e.getMembershipId())
                .sourceMembershipId(e.getSourceMembershipId())
                .changeType(e.getChangeType()).status(e.getStatus())
                .oldMemberId(e.getOldMemberId()).oldMemberName(partnerName(e.getOldMemberId()))
                .newMemberId(e.getNewMemberId()).newMemberName(partnerName(e.getNewMemberId()))
                .oldPlanId(e.getOldPlanId()).oldPlanName(planName(e.getOldPlanId()))
                .newPlanId(e.getNewPlanId()).newPlanName(planName(e.getNewPlanId()))
                .oldDependentId(e.getOldDependentId())
                .oldDependentPartnerId(e.getOldDependentPartnerId())
                .oldDependentName(partnerName(e.getOldDependentPartnerId()))
                .newDependentPartnerId(e.getNewDependentPartnerId())
                .newDependentName(partnerName(e.getNewDependentPartnerId()))
                .oldDependentType(e.getOldDependentType())
                .oldDependentEffectiveFrom(e.getOldDependentEffectiveFrom())
                .newDependentType(e.getNewDependentType())
                .waitingPeriodMonths(e.getWaitingPeriodMonths())
                .effectiveDate(e.getEffectiveDate())
                .oldStartDate(e.getOldStartDate()).newStartDate(e.getNewStartDate())
                .oldMembershipEffectiveDate(e.getOldMembershipEffectiveDate())
                .newMembershipEffectiveDate(e.getNewMembershipEffectiveDate())
                .reason(e.getReason()).approvalRequestId(e.getApprovalRequestId())
                .requestedAt(e.getRequestedAt()).requestedBy(e.getRequestedBy()).approvedAt(e.getApprovedAt()).approvedBy(e.getApprovedBy())
                .appliedAt(e.getAppliedAt()).appliedBy(e.getAppliedBy()).build();
    }

    private MembershipChangeAuditResponse toAuditResponse(MembershipChangeAuditEntity e) {
        return MembershipChangeAuditResponse.builder().id(e.getId()).membershipId(e.getMembershipId()).changeRequestId(e.getChangeRequestId())
                .eventType(e.getEventType()).oldValuesJson(e.getOldValuesJson()).newValuesJson(e.getNewValuesJson())
                .details(e.getDetails()).performedBy(username(e.getPerformedBy())).performedAt(e.getPerformedAt()).build();
    }

    private String username(String userId) {
        if (clean(userId) == null) return "SYSTEM";
        List<String> names = jdbcTemplate.query(
                "SELECT username FROM `user` WHERE id=? OR partner=? ORDER BY CASE WHEN id=? THEN 0 ELSE 1 END LIMIT 1",
                (rs, rowNum) -> rs.getString(1), userId, userId, userId);
        return names.isEmpty() || clean(names.get(0)) == null ? userId : names.get(0);
    }

    private long dependentCapacityCount(String membershipId) {
        // Historical deceased relationships consume plan capacity whether or not a claim exists.
        return membershipDependentRepository.countByMembershipIdAndStatusIn(
                membershipId, Set.of(MembershipDependentStatus.ACTIVE, MembershipDependentStatus.DECEASED));
    }

    private boolean hasFinalisedClaim(String membershipId, String dependentPartnerId) {
        return membershipClaimRepository.existsByMembershipIdAndDeceasedPartnerIdAndStatusIn(
                membershipId,
                dependentPartnerId,
                List.of(MembershipClaimStatus.APPROVED, MembershipClaimStatus.PAYMENT_PENDING,
                        MembershipClaimStatus.PAYMENT_PROCESSING, MembershipClaimStatus.PAYMENT_FAILED,
                        MembershipClaimStatus.PAID));
    }


    private String partnerName(String partnerId) {
        if (clean(partnerId) == null) return null;
        return partnerRepository.findById(partnerId).map(partner -> {
            String name = String.join(" ",
                    clean(partner.getName2()) == null ? "" : clean(partner.getName2()),
                    clean(partner.getName3()) == null ? "" : clean(partner.getName3()),
                    clean(partner.getName1()) == null ? "" : clean(partner.getName1())).trim();
            return name.isEmpty() ? partnerId : name.replaceAll("\\s+", " ");
        }).orElse(partnerId);
    }

    private String planName(String planId) {
        if (clean(planId) == null) return null;
        return membershipPlanRepository.findById(planId)
                .map(plan -> clean(plan.getName()) == null ? planId : plan.getName().trim())
                .orElse(planId);
    }

    private String requireReason(String value) {
        String reason = clean(value);
        if (reason == null) throw new IllegalArgumentException("A reason is required");
        return reason;
    }

    private String actor(String value) { String cleaned = clean(value); return cleaned == null ? "SYSTEM" : cleaned; }
    private String clean(String value) { if (value == null) return null; String v = value.trim(); return v.isEmpty() ? null : v; }
}
