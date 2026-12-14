package za.co.mawa.bes.service.v2;

import jakarta.transaction.Transactional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.StringUtils;
import za.co.mawa.bes.dto.v2.membership.claim.*;
import za.co.mawa.bes.dto.v2.payment.PaymentRequestResponse;
import za.co.mawa.bes.entity.v2.*;
import za.co.mawa.bes.enums.MembershipClaimDeceasedType;
import za.co.mawa.bes.enums.MembershipClaimStatus;
import za.co.mawa.bes.enums.MembershipClaimType;
import za.co.mawa.bes.enums.MembershipDependentStatus;
import za.co.mawa.bes.exception.NumberRangeObjectNotFound;
import za.co.mawa.bes.repository.PartnerRepository;
import za.co.mawa.bes.repository.v2.MembershipClaimLinkRepository;
import za.co.mawa.bes.repository.v2.MembershipClaimRepository;
import za.co.mawa.bes.repository.v2.MembershipDependentRepository;
import za.co.mawa.bes.repository.v2.MembershipPlanRepository;
import za.co.mawa.bes.repository.v2.MembershipRepository;
import za.co.mawa.bes.service.NumberRangeService;
import za.co.mawa.bes.service.v2.claim.ClaimFormGenerationService;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class MembershipClaimService {
    @Autowired
    NumberRangeService numberRangeService;
    @Autowired
    ClaimFormGenerationService claimFormGenerationService;
    private final MembershipClaimRepository claimRepository;
    private final MembershipClaimLinkRepository claimLinkRepository;
    private final MembershipRepository membershipRepository;
    private final MembershipPlanRepository membershipPlanRepository;
    private final MembershipDependentRepository membershipDependentRepository;
    private final PartnerRepository partnerRepository;
    private final NumberAllocationService numberAllocationService;
    private final JdbcTemplate jdbcTemplate;
    private final MembershipChangeService membershipChangeService;
    private final MembershipPlanClaimPayoutService membershipPlanClaimPayoutService;
    private final ClaimTypeConfigurationService claimTypeConfigurationService;
    private final ReferenceDataValidationService referenceDataValidationService;
    private final UniversalBranchCodeService universalBranchCodeService;
    private final MembershipLapseService membershipLapseService;
    private final MembershipActionGuardService membershipActionGuardService;

    public MembershipClaimService(
            MembershipClaimRepository claimRepository,
            MembershipClaimLinkRepository claimLinkRepository,
            MembershipRepository membershipRepository,
            MembershipPlanRepository membershipPlanRepository,
            MembershipDependentRepository membershipDependentRepository,
            PartnerRepository partnerRepository,
            NumberAllocationService numberAllocationService,
            JdbcTemplate jdbcTemplate,
            MembershipChangeService membershipChangeService,
            MembershipPlanClaimPayoutService membershipPlanClaimPayoutService,
            ClaimTypeConfigurationService claimTypeConfigurationService,
            ReferenceDataValidationService referenceDataValidationService,
            UniversalBranchCodeService universalBranchCodeService,
            MembershipLapseService membershipLapseService,
            MembershipActionGuardService membershipActionGuardService
    ) {
        this.claimRepository = claimRepository;
        this.claimLinkRepository = claimLinkRepository;
        this.membershipRepository = membershipRepository;
        this.membershipPlanRepository = membershipPlanRepository;
        this.membershipDependentRepository = membershipDependentRepository;
        this.partnerRepository = partnerRepository;
        this.numberAllocationService = numberAllocationService;
        this.jdbcTemplate = jdbcTemplate;
        this.membershipChangeService = membershipChangeService;
        this.membershipPlanClaimPayoutService = membershipPlanClaimPayoutService;
        this.claimTypeConfigurationService = claimTypeConfigurationService;
        this.referenceDataValidationService = referenceDataValidationService;
        this.universalBranchCodeService = universalBranchCodeService;
        this.membershipLapseService = membershipLapseService;
        this.membershipActionGuardService = membershipActionGuardService;
    }

    /**
     * Direct claim capture from the Claim Creation screen/API. Claim Type Configuration
     * controls which types users may initiate here; it is not a policy benefit switch.
     */
    @Transactional
    public MembershipClaimResponse create(MembershipClaimCreateRequest request, String userId) {
        if (request != null && StringUtils.hasText(request.getTombstoneInstallationRequestId())) {
            throw new IllegalArgumentException(
                    "Tombstone Installation Request claims must be initiated through the installation workflow");
        }
        return createValidated(request, userId, true);
    }

    /**
     * System-initiated claim from an authorised Tombstone Installation Request.
     * The caller verifies tenant trust and the source relationship before invoking
     * this method. Only the direct capture visibility toggle is bypassed.
     * All membership eligibility, payout and duplicate-benefit checks still run.
     */
    @Transactional
    public MembershipClaimResponse createFromTombstoneInstallationRequest(
            MembershipClaimCreateRequest request, String userId) {
        if (request == null || request.getClaimType() != MembershipClaimType.TOMBSTONE
                || !StringUtils.hasText(request.getTombstoneInstallationRequestId())) {
            throw new IllegalArgumentException(
                    "A Tombstone Installation Request reference and TOMBSTONE claim type are required");
        }
        return createValidated(request, userId, false);
    }

    private MembershipClaimResponse createValidated(
            MembershipClaimCreateRequest request, String userId, boolean directCapture) {
        validateCreateRequest(request);
        if (directCapture) {
            claimTypeConfigurationService.requireEnabled(request.getClaimType());
        }
        if (request.getClaimType() == MembershipClaimType.CASH && Boolean.TRUE.equals(request.getSubmit())) {
            throw new IllegalArgumentException("CASH claims must be saved as DRAFT, the claim form downloaded, signed and attached before submission");
        }
        String causeOfDeath = referenceDataValidationService.optionalOption(
                "CAUSE-OF-DEATH", request.getCauseOfDeath(), "Cause of death");

        // Lock the membership row: two devices must not create claims concurrently
        // for the same deceased partner on this membership.
        MembershipEntity membership = membershipRepository.findByIdForUpdate(request.getMembershipId())
                .orElseThrow(() -> new IllegalArgumentException("Membership not found: " + request.getMembershipId()));
        membershipActionGuardService.requireActionable(membership);

        LocalDate coverageEventDate = request.getDateOfDeath() != null ? request.getDateOfDeath()
                : request.getClaimDate() != null ? request.getClaimDate() : LocalDate.now();
        if (membership.getBenefitEligibleFrom() != null
                && coverageEventDate.isBefore(membership.getBenefitEligibleFrom())) {
            throw new IllegalStateException("Membership benefits are in a waiting period until "
                    + membership.getBenefitEligibleFrom() + ". Claims before this date are not eligible.");
        }

        validateDeceasedAgainstMembership(
                request.getMembershipId(),
                membership.getMemberId(),
                request.getDeceasedType(),
                request.getDeceasedPartnerId()
        );

        if (request.getClaimType() == MembershipClaimType.TOMBSTONE) {
            requireTombstoneEligibleDependent(request.getMembershipId(), request.getDeceasedPartnerId(),
                    request.getDeceasedType());
        }

        // A deceased may have separate FUNERAL and TOMBSTONE entitlements.
        // Still reject a second claim against the same benefit, including drafts.
        var existingClaims = claimRepository.findByMembershipIdAndDeceasedPartnerIdAndStatusNot(
                request.getMembershipId(), request.getDeceasedPartnerId(), MembershipClaimStatus.CANCELLED);
        boolean separateTombstoneBenefit = request.getClaimType() == MembershipClaimType.TOMBSTONE;
        boolean hasExistingDeathClaim = !existingClaims.isEmpty();
        for (MembershipClaimEntity previous : existingClaims) {
            if (isSameBenefitCategory(previous.getClaimType(), request.getClaimType())) {
                throw new IllegalStateException("A claim already exists for the selected deceased and benefit on this membership.");
            }
        }
        boolean alreadyDeceased = request.getDeceasedType() == MembershipClaimDeceasedType.MAIN_MEMBER
                ? "DECEASED".equalsIgnoreCase(membership.getMemberStatus())
                : membershipDependentRepository.findFirstByMembershipIdAndDependentPartnerIdOrderByCreatedAtDesc(
                        request.getMembershipId(), request.getDeceasedPartnerId())
                        .map(d -> d.getStatus() == MembershipDependentStatus.DECEASED)
                        .orElse(false);
        if (alreadyDeceased && !hasExistingDeathClaim
                && !claimRepository.existsByMembershipIdAndDeceasedPartnerIdAndStatus(
                request.getMembershipId(), request.getDeceasedPartnerId(), MembershipClaimStatus.CANCELLED)) {
            throw new IllegalStateException(
                    "This deceased relationship has no previous or cancelled claim allowing re-capture.");
        }
        if (request.getTombstoneInstallationRequestId() != null) {
            if (!separateTombstoneBenefit) {
                throw new IllegalArgumentException("Installation requests may only generate TOMBSTONE claims");
            }
            claimRepository.findByTombstoneInstallationRequestIdAndMembershipId(
                    request.getTombstoneInstallationRequestId(), request.getMembershipId()).ifPresent(existing -> {
                throw new IllegalStateException("This tombstone installation request already generated a claim for the membership");
            });
        }
        MembershipClaimEntity entity = new MembershipClaimEntity();
        entity.setClaimNo(generateMembershipClaimNo());
        entity.setMembershipId(request.getMembershipId());
        entity.setClaimType(request.getClaimType());
        entity.setTombstoneInstallationRequestId(request.getTombstoneInstallationRequestId());
        if (request.getDeceasedType() == MembershipClaimDeceasedType.DEPENDENT) {
            MembershipDependentEntity dependent = membershipDependentRepository
                    .findFirstByMembershipIdAndDependentPartnerIdOrderByCreatedAtDesc(
                            request.getMembershipId(), request.getDeceasedPartnerId())
                    .orElseThrow(() -> new IllegalArgumentException("Deceased partner is not linked as a dependent on this membership."));
            if (dependent.getEffectiveFrom() != null && coverageEventDate.isBefore(dependent.getEffectiveFrom())) {
                throw new IllegalStateException("Dependent benefits are in a waiting period until "
                        + dependent.getEffectiveFrom() + ". Claims before this date are not eligible.");
            }
        }
        String coveragePlanId = membershipChangeService.resolveCoveragePlanId(
                request.getMembershipId(), coverageEventDate, userId);
        entity.setCoveragePlanId(coveragePlanId);
        entity.setCoverageEventDate(coverageEventDate);
        entity.setDeceasedType(request.getDeceasedType());
        entity.setDeceasedPartnerId(request.getDeceasedPartnerId());
        entity.setDateOfDeath(request.getDateOfDeath());
        entity.setClaimDate(request.getClaimDate() != null ? request.getClaimDate() : LocalDate.now());
        entity.setBurialDate(request.getBurialDate());
        entity.setCauseOfDeath(causeOfDeath);
        entity.setDeathCertificateNo(request.getDeathCertificateNo());
        entity.setClaimantPartnerId(membership.getMemberId());
        entity.setClaimAmountCents(resolvePlanBenefitAmount(
                membership,
                request.getMembershipId(),
                request.getDeceasedPartnerId(),
                coveragePlanId,
                request.getClaimType()));
        entity.setNotes(request.getNotes());
        if (request.getClaimType() == MembershipClaimType.CASH) {
            za.co.mawa.bes.enums.PaymentMethod payoutMethod = za.co.mawa.bes.enums.PaymentMethod.valueOf(
                    request.getPayoutMethod().trim().toUpperCase());
            entity.setPayoutMethod(payoutMethod);
            if (payoutMethod == za.co.mawa.bes.enums.PaymentMethod.EFT) {
                entity.setBankName(referenceDataValidationService.requireOption(
                        "BANK-NAME", request.getBankName(), "Bank name"));
                entity.setAccountHolderName(request.getAccountHolderName().trim());
                entity.setAccountNumber(request.getAccountNumber().trim());
                entity.setBranchCode(universalBranchCodeService.resolve(entity.getBankName()));
                String accountType = referenceDataValidationService.requireOption(
                        "BANK-ACCOUNT-TYPE", request.getAccountType(), "Bank account type");
                entity.setAccountType(za.co.mawa.bes.enums.BankAccountType.valueOf(accountType.toUpperCase()));
            }
        }
        entity.setStatus(Boolean.TRUE.equals(request.getSubmit())
                ? MembershipClaimStatus.SUBMITTED
                : MembershipClaimStatus.DRAFT);
        entity.setCreatedBy(userId);

        MembershipClaimEntity saved = claimRepository.save(entity);
        if (!(saved.getClaimType() == MembershipClaimType.TOMBSTONE && hasExistingDeathClaim)) {
            markDeceasedOnMembership(saved, userId);
        }

        if (saved.getStatus() == MembershipClaimStatus.SUBMITTED
                && saved.getClaimType() != MembershipClaimType.CASH) {
            claimFormGenerationService.generateForSubmittedClaim(saved.getId());
        }

        if (saved.getClaimType() == MembershipClaimType.COMBINATION
                && request.getLinkedClaimIds() != null
                && !request.getLinkedClaimIds().isEmpty()) {
            attachClaimsToCombination(saved.getId(), request.getLinkedClaimIds(), userId);
        }

        return getById(saved.getId());
    }

    /** A Tombstone entitlement is independent of Funeral/Grocery/Combination benefits. */
    static boolean isSameBenefitCategory(MembershipClaimType previous, MembershipClaimType next) {
        return (previous == MembershipClaimType.TOMBSTONE) == (next == MembershipClaimType.TOMBSTONE);
    }

    private void validateCashClaimPaymentDetails(MembershipClaimCreateRequest request) {
        if (!"CASH".equalsIgnoreCase(String.valueOf(request.getClaimType()))) {
            return;
        }

        if (request.getPayoutMethod() == null || request.getPayoutMethod().isBlank()) {
            throw new RuntimeException("Payout method is required for CASH claims");
        }

        if ("EFT".equalsIgnoreCase(request.getPayoutMethod())) {
            referenceDataValidationService.requireOption("BANK-NAME", request.getBankName(), "Bank name");

            if (!StringUtils.hasText(request.getAccountHolderName())) {
                throw new IllegalArgumentException("Account holder name is required for EFT payout");
            }

            if (!StringUtils.hasText(request.getAccountNumber()) || !request.getAccountNumber().trim().matches("\\d{5,20}")) {
                throw new IllegalArgumentException("Account number must contain 5 to 20 numeric digits");
            }

            universalBranchCodeService.resolve(request.getBankName());

            referenceDataValidationService.requireOption("BANK-ACCOUNT-TYPE", request.getAccountType(), "Bank account type");
        }
    }

    public List<MembershipClaimResponse> getAll() {
        return claimRepository.findAllByOrderByCreatedAtDesc(Pageable.unpaged())
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    public Slice<MembershipClaimListItemResponse> getPage(
            MembershipClaimStatus status,
            String query,
            Pageable pageable
    ) {
        String normalizedQuery = StringUtils.hasText(query) ? query.trim() : null;
        return claimRepository.searchPage(status, normalizedQuery, pageable)
                .map(this::toListItemResponse);
    }

    public MembershipClaimResponse getById(String id) {
        return toResponse(getClaimEntity(id));
    }

    public MembershipClaimResponse getByClaimNo(String claimNo) {
        MembershipClaimEntity entity = claimRepository.findByClaimNo(claimNo)
                .orElseThrow(() -> new IllegalArgumentException("Claim not found: " + claimNo));

        return toResponse(entity);
    }

    public List<MembershipClaimResponse> getByMembershipId(String membershipId) {
        return claimRepository.findByMembershipIdOrderByCreatedAtDesc(membershipId)
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    public List<MembershipClaimResponse> getByStatus(MembershipClaimStatus status) {
        return claimRepository.findByStatusOrderByCreatedAtDesc(status)
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    public List<MembershipClaimResponse> getByClaimType(MembershipClaimType claimType) {
        return claimRepository.findByClaimTypeOrderByCreatedAtDesc(claimType)
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    public List<MembershipClaimResponse> getByDeceasedPartnerId(String deceasedPartnerId) {
        return claimRepository.findByDeceasedPartnerIdOrderByCreatedAtDesc(deceasedPartnerId)
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    @Transactional
    public MembershipClaimResponse update(String id, MembershipClaimUpdateRequest request, String userId) {
        MembershipClaimEntity entity = getClaimEntity(id);
        membershipActionGuardService.requireActionable(entity.getMembershipId());

        if (entity.getStatus() != MembershipClaimStatus.DRAFT) {
            throw new IllegalArgumentException("Only DRAFT claims can be updated.");
        }

        if (request.getDateOfDeath() != null) {
            if (request.getDateOfDeath().isAfter(LocalDate.now())) {
                throw new IllegalArgumentException("Date of death cannot be in the future.");
            }
            entity.setDateOfDeath(request.getDateOfDeath());
        }

        if (request.getClaimDate() != null) {
            entity.setClaimDate(request.getClaimDate());
        }
        if (request.getBurialDate() != null) {
            validateBurialDate(entity.getDateOfDeath(), request.getBurialDate());
            entity.setBurialDate(request.getBurialDate());
        }

        MembershipEntity membership = membershipRepository.findById(entity.getMembershipId())
                .orElseThrow(() -> new IllegalArgumentException("Membership not found: " + entity.getMembershipId()));
        LocalDate coverageEventDate = entity.getDateOfDeath() != null
                ? entity.getDateOfDeath()
                : entity.getClaimDate() != null ? entity.getClaimDate() : LocalDate.now();
        String coveragePlanId = membershipChangeService.resolveCoveragePlanId(
                entity.getMembershipId(), coverageEventDate, userId);
        entity.setCoveragePlanId(coveragePlanId);
        entity.setCoverageEventDate(coverageEventDate);

        entity.setClaimAmountCents(resolvePlanBenefitAmount(
                membership,
                entity.getMembershipId(),
                entity.getDeceasedPartnerId(),
                coveragePlanId,
                entity.getClaimType()));

        entity.setCauseOfDeath(referenceDataValidationService.optionalOption(
                "CAUSE-OF-DEATH", request.getCauseOfDeath(), "Cause of death"));
        entity.setDeathCertificateNo(request.getDeathCertificateNo());
        entity.setClaimantPartnerId(membership.getMemberId());
        entity.setNotes(request.getNotes());
        entity.setUpdatedBy(userId);

        MembershipClaimEntity saved = claimRepository.save(entity);
        markDeceasedOnMembership(saved, userId);
        refreshLinkedFuneralServiceStatus(saved.getId());
        return toResponse(saved);
    }

    @Transactional
    public MembershipClaimResponse recordClaimFormDownload(String id, String userId) {
        MembershipClaimEntity entity = getClaimEntity(id);
        membershipActionGuardService.requireActionable(entity.getMembershipId());
        boolean installationClaim = entity.getClaimType() == MembershipClaimType.TOMBSTONE
                && StringUtils.hasText(entity.getTombstoneInstallationRequestId());
        if (entity.getClaimType() != MembershipClaimType.CASH && !installationClaim) {
            return toResponse(entity);
        }
        if (entity.getStatus() != MembershipClaimStatus.DRAFT) {
            throw new IllegalArgumentException("The claim form can only be downloaded while the claim is DRAFT");
        }
        entity.setClaimFormDownloadCount((entity.getClaimFormDownloadCount() == null ? 0 : entity.getClaimFormDownloadCount()) + 1);
        entity.setClaimFormDownloadedAt(LocalDateTime.now());
        entity.setUpdatedBy(userId);
        return toResponse(claimRepository.save(entity));
    }

    @Transactional
    public MembershipClaimResponse submit(String id, String userId) {
        MembershipClaimEntity entity = getClaimEntity(id);
        membershipActionGuardService.requireActionable(entity.getMembershipId());

        if (entity.getStatus() != MembershipClaimStatus.DRAFT) {
            throw new IllegalArgumentException("Only DRAFT claims can be submitted.");
        }

        if (entity.getClaimType() == MembershipClaimType.COMBINATION
                && !isFuneralArrangementClaim(entity.getId())) {
            validateCombinationReadyForSubmit(entity);
        }
        if (entity.getClaimType() == MembershipClaimType.CASH
                && (entity.getClaimFormDownloadCount() == null || entity.getClaimFormDownloadCount() < 1)) {
            throw new IllegalArgumentException("Download the generated claim form at least once before submitting this CASH claim");
        }

        entity.setStatus(MembershipClaimStatus.SUBMITTED);
        entity.setUpdatedBy(userId);

        MembershipClaimEntity saved = claimRepository.save(entity);
        if (saved.getClaimType() != MembershipClaimType.CASH) {
            claimFormGenerationService.generateForSubmittedClaim(saved.getId());
        }
        refreshLinkedFuneralServiceStatus(saved.getId());
        return toResponse(saved);
    }

    @Transactional
    public MembershipClaimResponse applyArrearsFineForApproval(
            String id,
            Integer monthsInArrears,
            String userId
    ) {
        MembershipClaimEntity claim = getClaimEntity(id);
        membershipActionGuardService.requireActionable(claim.getMembershipId());
        if (monthsInArrears == null) {
            throw new IllegalArgumentException(
                    "Specify the number of months the membership is in arrears before approving the claim"
            );
        }
        if (monthsInArrears < 0) {
            throw new IllegalArgumentException("Months in arrears cannot be negative");
        }
        if (monthsInArrears >= 3) {
            throw new IllegalArgumentException(
                    "Membership has lapsed at 3 months in arrears and the claim cannot be approved"
            );
        }

        MembershipClaimEntity entity = claim;
        long grossAmount = entity.getClaimAmountCents() == null
                ? 0L
                : Math.max(0L, entity.getClaimAmountCents());
        long configuredFine = membershipLapseService.claimArrearsFineCents(monthsInArrears);
        long appliedFine = Math.min(grossAmount, Math.max(0L, configuredFine));

        entity.setArrearsMonths(monthsInArrears);
        entity.setArrearsFineCents(appliedFine);
        entity.setApprovedAmountCents(grossAmount - appliedFine);
        entity.setUpdatedBy(userId);
        return toResponse(claimRepository.save(entity));
    }

    @Transactional
    public MembershipClaimResponse markApprovedFromWorkflow(String id, String userId) {
        MembershipClaimEntity entity = getClaimEntity(id);
        membershipActionGuardService.requireActionable(entity.getMembershipId());
        if (entity.getStatus() == MembershipClaimStatus.PAID
                || entity.getStatus() == MembershipClaimStatus.PAYMENT_PROCESSING
                || entity.getStatus() == MembershipClaimStatus.PAYMENT_PENDING) {
            return toResponse(entity);
        }
        entity.setStatus(entity.getClaimType() == MembershipClaimType.CASH
                ? MembershipClaimStatus.PAYMENT_PENDING
                : MembershipClaimStatus.APPROVED);
        if (entity.getApprovedAmountCents() == null) {
            entity.setApprovedAmountCents(entity.getClaimAmountCents() == null ? 0L : entity.getClaimAmountCents());
        }
        entity.setApprovedBy(userId);
        entity.setApprovedAt(java.time.LocalDateTime.now());
        entity.setUpdatedBy(userId);
        MembershipClaimEntity saved = claimRepository.saveAndFlush(entity);
        refreshLinkedFuneralServiceStatus(saved.getId());
        return toResponse(saved);
    }

    @Transactional
    public MembershipClaimResponse linkApproval(ApprovalRequestEntity approvalRequest, String userId) {
        MembershipClaimEntity entity = getClaimEntity(approvalRequest.getReferenceId());
        membershipActionGuardService.requireActionable(entity.getMembershipId());
        entity.setApprovalRequestId(approvalRequest.getId());
        entity.setUpdatedBy(userId);
        return toResponse(claimRepository.save(entity));
    }

    @Transactional
    public MembershipClaimResponse linkPaymentRequest(PaymentRequestResponse paymentRequestResponse, String userId) {
        MembershipClaimEntity entity = getClaimEntity(paymentRequestResponse.getSourceId());
        membershipActionGuardService.requireActionable(entity.getMembershipId());
        entity.setPaymentRequestId(paymentRequestResponse.getId());
        entity.setUpdatedBy(userId);
        return toResponse(claimRepository.save(entity));
    }

    @Transactional
    public void markPaymentProcessing(String claimId, String userId) {
        MembershipClaimEntity entity = getClaimEntity(claimId);
        membershipActionGuardService.requireActionable(entity.getMembershipId());
        if (entity.getStatus() == MembershipClaimStatus.PAID) return;
        entity.setStatus(MembershipClaimStatus.PAYMENT_PROCESSING);
        entity.setUpdatedBy(userId);
        claimRepository.save(entity);
        refreshLinkedFuneralServiceStatus(entity.getId());
    }

    @Transactional
    public void markPaymentPaid(String claimId, String userId) {
        MembershipClaimEntity entity = getClaimEntity(claimId);
        membershipActionGuardService.requireActionable(entity.getMembershipId());
        entity.setStatus(MembershipClaimStatus.PAID);
        entity.setUpdatedBy(userId);
        claimRepository.save(entity);
        refreshLinkedFuneralServiceStatus(entity.getId());
    }

    @Transactional
    public void markPaymentFailed(String claimId, String reason, String userId) {
        MembershipClaimEntity entity = getClaimEntity(claimId);
        membershipActionGuardService.requireActionable(entity.getMembershipId());
        if (entity.getStatus() == MembershipClaimStatus.PAID) return;
        entity.setStatus(MembershipClaimStatus.PAYMENT_FAILED);
        entity.setNotes(appendNote(entity.getNotes(), "Payment failed: " + (reason == null ? "Unknown bank response" : reason)));
        entity.setUpdatedBy(userId);
        claimRepository.save(entity);
        refreshLinkedFuneralServiceStatus(entity.getId());
    }

    private void markDeceasedOnMembership(MembershipClaimEntity claim, String userId) {
        if (!StringUtils.hasText(claim.getDeceasedPartnerId())) return;
        if (claim.getDeceasedType() == MembershipClaimDeceasedType.MAIN_MEMBER) {
            MembershipEntity membership = membershipRepository.findById(claim.getMembershipId())
                    .orElseThrow(() -> new IllegalStateException("Membership not found for claim"));
            // Never set the partner's global status: the same partner may have
            // an independent relationship with another membership.
            membership.setMemberStatus("DECEASED");
            membership.setMemberDeceasedDate(claim.getDateOfDeath());
            membership.setUpdatedBy(userId);
            membershipRepository.save(membership);
        } else if (claim.getDeceasedType() == MembershipClaimDeceasedType.DEPENDENT) {
            MembershipDependentEntity dependent = membershipDependentRepository
                    .findFirstByMembershipIdAndDependentPartnerIdOrderByCreatedAtDesc(
                            claim.getMembershipId(), claim.getDeceasedPartnerId())
                    .orElseThrow(() -> new IllegalStateException("Deceased dependent relationship not found"));
            dependent.setActive(false);
            dependent.setStatus(MembershipDependentStatus.DECEASED);
            dependent.setDeceasedDate(claim.getDateOfDeath());
            dependent.setEffectiveTo(claim.getDateOfDeath());
            dependent.setStatusReason("Deceased claim " + claim.getClaimNo());
            dependent.setUpdatedBy(userId);
            membershipDependentRepository.save(dependent);
        }
    }

    private String appendNote(String existing, String note) {
        if (!StringUtils.hasText(existing)) return note;
        if (existing.contains(note)) return existing;
        return existing + "\n" + note;
    }

    @Transactional
    public MembershipClaimResponse cancel(String id, String userId) {
        MembershipClaimEntity entity = getClaimEntity(id);
        membershipActionGuardService.requireActionable(entity.getMembershipId());

        if (entity.getStatus() == MembershipClaimStatus.APPROVED
                || entity.getStatus() == MembershipClaimStatus.PAYMENT_PENDING
                || entity.getStatus() == MembershipClaimStatus.PAYMENT_PROCESSING
                || entity.getStatus() == MembershipClaimStatus.PAID) {
            throw new IllegalArgumentException("Approved or paid claims cannot be cancelled from claim module.");
        }

        entity.setStatus(MembershipClaimStatus.CANCELLED);
        entity.setUpdatedBy(userId);

        return toResponse(claimRepository.save(entity));
    }

    @Transactional
    public MembershipClaimResponse attachClaimsToCombination(
            String parentClaimId,
            MembershipClaimsAttachRequest request,
            String userId
    ) {
        return attachClaimsToCombination(parentClaimId, request.getClaimIds(), userId);
    }

    @Transactional
    public MembershipClaimResponse attachClaimsToCombination(
            String parentClaimId,
            List<String> linkedClaimIds,
            String userId
    ) {
        MembershipClaimEntity parentClaim = getClaimEntity(parentClaimId);
        membershipActionGuardService.requireActionable(parentClaim.getMembershipId());

        if (parentClaim.getClaimType() != MembershipClaimType.COMBINATION) {
            throw new IllegalArgumentException("Only COMBINATION claims can have linked claims.");
        }

        if (parentClaim.getStatus() != MembershipClaimStatus.DRAFT
                && parentClaim.getStatus() != MembershipClaimStatus.SUBMITTED) {
            throw new IllegalArgumentException("Cannot attach claims when parent claim is in status: " + parentClaim.getStatus());
        }

        if (linkedClaimIds == null || linkedClaimIds.isEmpty()) {
            throw new IllegalArgumentException("At least one linked claim is required.");
        }

        Set<String> uniqueIds = new HashSet<>(linkedClaimIds);

        for (String linkedClaimId : uniqueIds) {
            attachSingleClaim(parentClaim, linkedClaimId, userId);
        }

        return getById(parentClaimId);
    }

    @Transactional
    public MembershipClaimResponse detachClaimFromCombination(
            String parentClaimId,
            String linkedClaimId
    ) {
        MembershipClaimEntity parentClaim = getClaimEntity(parentClaimId);
        membershipActionGuardService.requireActionable(parentClaim.getMembershipId());

        if (parentClaim.getClaimType() != MembershipClaimType.COMBINATION) {
            throw new IllegalArgumentException("Only COMBINATION claims can have linked claims.");
        }

        if (parentClaim.getStatus() != MembershipClaimStatus.DRAFT
                && parentClaim.getStatus() != MembershipClaimStatus.SUBMITTED) {
            throw new IllegalArgumentException("Cannot detach claims when parent claim is in status: " + parentClaim.getStatus());
        }

        claimLinkRepository.deleteByParentClaimIdAndLinkedClaimId(parentClaimId, linkedClaimId);

        return getById(parentClaimId);
    }

    private void attachSingleClaim(
            MembershipClaimEntity parentClaim,
            String linkedClaimId,
            String userId
    ) {
        if (parentClaim.getId().equals(linkedClaimId)) {
            throw new IllegalArgumentException("A combination claim cannot link to itself.");
        }

        MembershipClaimEntity linkedClaim = getClaimEntity(linkedClaimId);
        membershipActionGuardService.requireActionable(linkedClaim.getMembershipId());

        if (linkedClaim.getClaimType() != MembershipClaimType.COMBINATION) {
            throw new IllegalArgumentException("Only COMBINATION claims can be attached to a COMBINATION claim.");
        }

        if (parentClaim.getDeceasedType() != MembershipClaimDeceasedType.DEPENDENT
                || linkedClaim.getDeceasedType() != MembershipClaimDeceasedType.DEPENDENT) {
            throw new IllegalArgumentException("All combination claims must have deceased type DEPENDENT.");
        }

        if (!parentClaim.getDeceasedPartnerId().equals(linkedClaim.getDeceasedPartnerId())) {
            throw new IllegalArgumentException("Linked claim deceased partner does not match parent combination claim.");
        }

        if (parentClaim.getMembershipId().equals(linkedClaim.getMembershipId())) {
            throw new IllegalArgumentException("Linked claim cannot belong to the same membership as the parent claim.");
        }

        if (linkedClaim.getStatus() == MembershipClaimStatus.CANCELLED
                || linkedClaim.getStatus() == MembershipClaimStatus.REJECTED
                || linkedClaim.getStatus() == MembershipClaimStatus.APPROVED
                || linkedClaim.getStatus() == MembershipClaimStatus.PAID) {
            throw new IllegalArgumentException("Cannot link claim in status: " + linkedClaim.getStatus());
        }

        if (claimLinkRepository.existsByLinkedClaimId(linkedClaim.getId())) {
            throw new IllegalArgumentException("Linked claim already belongs to another combination.");
        }

        if (claimLinkRepository.existsByParentClaimId(linkedClaim.getId())) {
            throw new IllegalArgumentException("Linked claim is already a parent combination claim.");
        }

        if (claimLinkRepository.existsByLinkedClaimId(parentClaim.getId())) {
            throw new IllegalArgumentException("Parent claim is already linked to another combination.");
        }

        if (claimLinkRepository.existsByParentClaimIdAndLinkedClaimId(parentClaim.getId(), linkedClaim.getId())) {
            return;
        }

        MembershipClaimLinkEntity link = new MembershipClaimLinkEntity();
        link.setParentClaimId(parentClaim.getId());
        link.setLinkedClaimId(linkedClaim.getId());
        link.setCreatedBy(userId);

        claimLinkRepository.save(link);
    }


    private String generateMembershipClaimNo() {
        try {
            return numberAllocationService.allocateNumber("MEMBERSHIP_CLAIM");
        } catch (Exception ignored) {
            try {
                return numberAllocationService.allocateNumber("CLAIM");
            } catch (Exception ignoredAgain) {
                try {
                    return numberRangeService.generateNumber("CLAIM");
                } catch (NumberRangeObjectNotFound e) {
                    throw new RuntimeException(e);
                }
            }
        }
    }

    private Long resolveApprovedAmount(MembershipClaimEntity entity) {
        if (entity.getStatus() == MembershipClaimStatus.APPROVED
                || entity.getStatus() == MembershipClaimStatus.PAYMENT_PENDING
                || entity.getStatus() == MembershipClaimStatus.PAYMENT_PROCESSING
                || entity.getStatus() == MembershipClaimStatus.PAID) {
            return entity.getApprovedAmountCents() == null ? entity.getClaimAmountCents() : entity.getApprovedAmountCents();
        }
        return entity.getApprovedAmountCents() == null ? 0L : entity.getApprovedAmountCents();
    }

    private boolean isFuneralArrangementClaim(String membershipClaimId) {
        if (!StringUtils.hasText(membershipClaimId)) {
            return false;
        }

        // External funeral claims are stored in the source membership tenant,
        // while funeral_service_claim remains in the provider tenant. The
        // source claim therefore identifies its funeral linkage through the
        // portable funeral_service_id column rather than a local link row.
        try {
            Integer directLink = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*)
                      FROM membership_claim
                     WHERE id = ?
                       AND funeral_service_id IS NOT NULL
                       AND TRIM(funeral_service_id) <> ''
                    """, Integer.class, membershipClaimId);
            if (directLink != null && directLink > 0) {
                return true;
            }
        } catch (Exception ignored) {
            // Older schemas may not have the portable funeral_service_id column.
        }

        try {
            Integer count = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*)
                      FROM funeral_service_claim
                     WHERE membership_claim_id = ?
                    """, Integer.class, membershipClaimId);
            return count != null && count > 0;
        } catch (Exception ignored) {
            // Normal membership claims are not required to have funeral linkage.
            return false;
        }
    }

    private void refreshLinkedFuneralServiceStatus(String membershipClaimId) {
        try {
            jdbcTemplate.update("""
                    UPDATE funeral_service fs
                       SET fs.status = CASE
                           WHEN EXISTS (
                               SELECT 1
                                 FROM funeral_service_claim fsc
                                 JOIN membership_claim mc ON mc.id = fsc.membership_claim_id
                                WHERE fsc.funeral_service_id = fs.id
                                  AND mc.status IN ('DRAFT', 'SUBMITTED')
                           ) THEN 'CLAIMS_INITIATED'
                           ELSE 'CLAIMS_RESOLVED'
                       END,
                       fs.updated_at = CURRENT_TIMESTAMP
                     WHERE fs.id IN (SELECT funeral_service_id FROM funeral_service_claim WHERE membership_claim_id = ?)
                    """, membershipClaimId);
        } catch (Exception ignored) {
            // Funeral linkage is optional for normal membership claims.
        }
    }

    private void validateCreateRequest(MembershipClaimCreateRequest request) {
        if (!StringUtils.hasText(request.getMembershipId())) {
            throw new IllegalArgumentException("Membership ID is required.");
        }

        if (request.getClaimType() == null) {
            throw new IllegalArgumentException("Claim type is required.");
        }

        if (request.getDeceasedType() == null) {
            throw new IllegalArgumentException("Deceased type is required.");
        }

        if (!StringUtils.hasText(request.getDeceasedPartnerId())) {
            throw new IllegalArgumentException("Deceased partner ID is required.");
        }

        if (request.getDateOfDeath() == null) {
            throw new IllegalArgumentException("Date of death is required.");
        }

        if (request.getDateOfDeath().isAfter(LocalDate.now())) {
            throw new IllegalArgumentException("Date of death cannot be in the future.");
        }

        validateBurialDate(request.getDateOfDeath(), request.getBurialDate());

        if (request.getClaimType() == MembershipClaimType.COMBINATION
                && request.getDeceasedType() != MembershipClaimDeceasedType.DEPENDENT) {
            throw new IllegalArgumentException("COMBINATION claim deceased must be DEPENDENT.");
        }

        if (request.getClaimType() != MembershipClaimType.COMBINATION
                && request.getLinkedClaimIds() != null
                && !request.getLinkedClaimIds().isEmpty()) {
            throw new IllegalArgumentException("Linked claims are only allowed for COMBINATION claims.");
        }
        validateCashClaimPaymentDetails(request);
    }

    private void validateDeceasedAgainstMembership(
            String membershipId,
            String mainMemberPartnerId,
            MembershipClaimDeceasedType deceasedType,
            String deceasedPartnerId
    ) {
        if (deceasedType == MembershipClaimDeceasedType.MAIN_MEMBER) {
            if (!deceasedPartnerId.equals(mainMemberPartnerId)) {
                throw new IllegalArgumentException("For main member claims, deceased partner must match membership member.");
            }

            return;
        }

        if (deceasedType == MembershipClaimDeceasedType.DEPENDENT) {
            if (deceasedPartnerId.equals(mainMemberPartnerId)) {
                throw new IllegalArgumentException("Dependent claim cannot use the main member partner ID.");
            }

            boolean coveredDependent = membershipDependentRepository
                    .findFirstByMembershipIdAndDependentPartnerIdOrderByCreatedAtDesc(membershipId, deceasedPartnerId)
                    .map(d -> d.getStatus() == MembershipDependentStatus.ACTIVE
                            || d.getStatus() == MembershipDependentStatus.DECEASED)
                    .orElse(false);

            if (!coveredDependent) {
                throw new IllegalArgumentException("Deceased partner is not an active or deceased dependent on this membership.");
            }
        }
    }

    private void validateCombinationReadyForSubmit(MembershipClaimEntity parentClaim) {
        if (parentClaim.getDeceasedType() != MembershipClaimDeceasedType.DEPENDENT) {
            throw new IllegalArgumentException("COMBINATION claim deceased must be DEPENDENT.");
        }

        List<MembershipClaimLinkEntity> links =
                claimLinkRepository.findByParentClaimIdOrderByCreatedAtAsc(parentClaim.getId());

        if (links.isEmpty()) {
            throw new IllegalArgumentException("COMBINATION claim requires at least one linked COMBINATION claim before submission.");
        }

        for (MembershipClaimLinkEntity link : links) {
            MembershipClaimEntity linkedClaim = getClaimEntity(link.getLinkedClaimId());

            if (linkedClaim.getClaimType() != MembershipClaimType.COMBINATION) {
                throw new IllegalArgumentException("All linked claims must be COMBINATION claims.");
            }

            if (linkedClaim.getDeceasedType() != MembershipClaimDeceasedType.DEPENDENT) {
                throw new IllegalArgumentException("All linked claims must have deceased type DEPENDENT.");
            }

            if (!parentClaim.getDeceasedPartnerId().equals(linkedClaim.getDeceasedPartnerId())) {
                throw new IllegalArgumentException("All linked claims must have the same deceased partner.");
            }
        }
    }

    /** Mandatory, membership-specific approval gate for any TOMBSTONE entitlement. */
    public void requireTombstoneEligibleDependent(String membershipId, String deceasedPartnerId,
            MembershipClaimDeceasedType deceasedType) {
        if (deceasedType != MembershipClaimDeceasedType.DEPENDENT) {
            throw new IllegalArgumentException("TOMBSTONE cover is only available to a dependent marked as Tombstone eligible");
        }
        boolean eligible = membershipDependentRepository
                .findFirstByMembershipIdAndDependentPartnerIdOrderByCreatedAtDesc(membershipId, deceasedPartnerId)
                .map(d -> Boolean.TRUE.equals(d.getTombstoneEligible())
                        && Set.of(MembershipDependentStatus.ACTIVE, MembershipDependentStatus.DECEASED).contains(d.getStatus()))
                .orElse(false);
        if (!eligible) {
            throw new IllegalArgumentException("Dependent is not approved as Tombstone eligible on the selected membership");
        }
    }

    public java.util.Map<String, Object> resolveBenefit(
            String membershipId,
            MembershipClaimType claimType,
            String deceasedPartnerId,
            LocalDate eventDate,
            String userId
    ) {
        // The benefit belongs to the plan and deceased relationship. Claim Type
        // Configuration only restricts direct manual claim capture, not payout lookup.
        MembershipEntity membership = membershipRepository.findById(membershipId)
                .orElseThrow(() -> new IllegalArgumentException("Membership not found: " + membershipId));
        String deceased = StringUtils.hasText(deceasedPartnerId) ? deceasedPartnerId : membership.getMemberId();
        if (claimType == MembershipClaimType.TOMBSTONE) {
            requireTombstoneEligibleDependent(membershipId, deceased,
                    deceased.equals(membership.getMemberId()) ? MembershipClaimDeceasedType.MAIN_MEMBER
                            : MembershipClaimDeceasedType.DEPENDENT);
        }
        String planId = membershipChangeService.resolveCoveragePlanId(
                membershipId, eventDate == null ? LocalDate.now() : eventDate, userId);
        Long amount = resolvePlanBenefitAmount(membership, membershipId, deceased, planId, claimType);
        return java.util.Map.of(
                "membershipId", membershipId,
                "coveragePlanId", planId,
                "claimType", claimType.name(),
                "claimAmountCents", amount
        );
    }

    private Long resolvePlanBenefitAmount(
            MembershipEntity membership,
            String membershipId,
            String deceasedPartnerId,
            String coveragePlanId,
            MembershipClaimType claimType
    ) {
        za.co.mawa.bes.enums.DependentType payoutDependentType = za.co.mawa.bes.enums.DependentType.MAIN_MEMBER;
        if (!membership.getMemberId().equals(deceasedPartnerId)) {
            payoutDependentType = membershipDependentRepository.findByMembershipId(membershipId).stream()
                    .filter(item -> deceasedPartnerId.equals(item.getDependentPartnerId()))
                    .map(MembershipDependentEntity::getDependentType)
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Deceased partner is not linked to the membership."));
        }
        return membershipPlanClaimPayoutService.resolvePayoutAmountCents(
                coveragePlanId, claimType, payoutDependentType);
    }

    private void validateBurialDate(LocalDate dateOfDeath, LocalDate burialDate) {
        if (burialDate != null && dateOfDeath != null && burialDate.isBefore(dateOfDeath)) {
            throw new IllegalArgumentException("Burial date cannot be before the date of death.");
        }
    }

    private MembershipClaimEntity getClaimEntity(String id) {
        return claimRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Claim not found: " + id));
    }

    private MembershipClaimListItemResponse toListItemResponse(MembershipClaimEntity entity) {
        MembershipReference membership = membershipReference(entity.getMembershipId());
        PartnerReference deceased = partnerReference(entity.getDeceasedPartnerId());
        PartnerReference claimant = partnerReference(entity.getClaimantPartnerId());

        return MembershipClaimListItemResponse.builder()
                .id(entity.getId())
                .claimNo(entity.getClaimNo())
                .membershipId(entity.getMembershipId())
                .membershipNo(membership.membershipNo())
                .memberName(membership.member().name())
                .memberNumber(membership.member().number())
                .memberIdentityNumber(membership.member().identityNumber())
                .deceasedName(deceased.name())
                .deceasedNumber(deceased.number())
                .deceasedIdentityNumber(deceased.identityNumber())
                .claimantName(claimant.name())
                .claimType(entity.getClaimType())
                .coveragePlanId(entity.getCoveragePlanId())
                .coverageEventDate(entity.getCoverageEventDate())
                .deceasedType(entity.getDeceasedType())
                .deceasedPartnerId(entity.getDeceasedPartnerId())
                .dateOfDeath(entity.getDateOfDeath())
                .claimDate(entity.getClaimDate())
                .claimantPartnerId(entity.getClaimantPartnerId())
                .claimAmountCents(entity.getClaimAmountCents())
                .status(entity.getStatus())
                .notes(entity.getNotes())
                .createdAt(entity.getCreatedAt())
                .createdBy(entity.getCreatedBy())
                .updatedAt(entity.getUpdatedAt())
                .updatedBy(entity.getUpdatedBy())
                .build();
    }

    private MembershipClaimResponse toResponse(MembershipClaimEntity entity) {
        MembershipReference membership = membershipReference(entity.getMembershipId());
        PartnerReference deceased = partnerReference(entity.getDeceasedPartnerId());
        PartnerReference claimant = partnerReference(entity.getClaimantPartnerId());

        List<MembershipClaimLinkEntity> links =
                claimLinkRepository.findByParentClaimIdOrderByCreatedAtAsc(entity.getId());

        List<LinkedMembershipClaimResponse> linkedClaims = links.stream()
                .map(link -> {
                    MembershipClaimEntity linkedClaim = getClaimEntity(link.getLinkedClaimId());

                    return new LinkedMembershipClaimResponse()
                            .setLinkId(link.getId())
                            .setClaimId(linkedClaim.getId())
                            .setClaimNo(linkedClaim.getClaimNo())
                            .setMembershipId(linkedClaim.getMembershipId())
                            .setClaimType(linkedClaim.getClaimType())
                            .setClaimAmountCents(linkedClaim.getClaimAmountCents())
                            .setStatus(linkedClaim.getStatus());
                })
                .collect(Collectors.toList());

        long linkedTotal = linkedClaims.stream()
                .mapToLong(linked -> linked.getClaimAmountCents() != null ? linked.getClaimAmountCents() : 0L)
                .sum();

        return new MembershipClaimResponse()
                .setId(entity.getId())
                .setClaimNo(entity.getClaimNo())
                .setMembershipId(entity.getMembershipId())
                .setMembershipNo(membership.membershipNo())
                .setMemberName(membership.member().name())
                .setMemberNumber(membership.member().number())
                .setMemberIdentityNumber(membership.member().identityNumber())
                .setDeceasedName(deceased.name())
                .setDeceasedNumber(deceased.number())
                .setDeceasedIdentityNumber(deceased.identityNumber())
                .setClaimantName(claimant.name())
                .setClaimType(entity.getClaimType())
                .setCoveragePlanId(entity.getCoveragePlanId())
                .setCoveragePlanName(coveragePlanName(entity.getCoveragePlanId()))
                .setCoverageEventDate(entity.getCoverageEventDate())
                .setDeceasedType(entity.getDeceasedType())
                .setDeceasedPartnerId(entity.getDeceasedPartnerId())
                .setDateOfDeath(entity.getDateOfDeath())
                .setClaimDate(entity.getClaimDate())
                .setBurialDate(entity.getBurialDate())
                .setCauseOfDeath(entity.getCauseOfDeath())
                .setDeathCertificateNo(entity.getDeathCertificateNo())
                .setClaimantPartnerId(entity.getClaimantPartnerId())
                .setClaimAmountCents(entity.getClaimAmountCents())
                .setApprovedAmountCents(resolveApprovedAmount(entity))
                .setArrearsMonths(entity.getArrearsMonths())
                .setArrearsFineCents(entity.getArrearsFineCents() == null ? 0L : entity.getArrearsFineCents())
                .setCombinedClaimAmountCents(entity.getClaimAmountCents() + linkedTotal)
                .setStatus(entity.getStatus())
                .setRejectionReason(entity.getRejectionReason())
                .setNotes(entity.getNotes())
                .setParentCombinationClaim(claimLinkRepository.existsByParentClaimId(entity.getId()))
                .setLinkedToCombinationClaim(claimLinkRepository.existsByLinkedClaimId(entity.getId()))
                .setCreatedAt(entity.getCreatedAt())
                .setCreatedBy(entity.getCreatedBy())
                .setUpdatedAt(entity.getUpdatedAt())
                .setUpdatedBy(entity.getUpdatedBy())
                .setApprovalRequestId(entity.getApprovalRequestId())
                .setApprovedBy(entity.getApprovedBy())
                .setApprovedAt(entity.getApprovedAt())
                .setPaymentRequestId(entity.getPaymentRequestId())
                .setTombstoneOrderId(entity.getTombstoneOrderId())
                .setSettlementMethod(entity.getSettlementMethod())
                .setSettlementReference(entity.getSettlementReference())
                .setSettledAt(entity.getSettledAt())
                .setLinkedClaims(linkedClaims)
                .setPayoutMethod(entity.getPayoutMethod())
                .setBankName(entity.getBankName())
                .setAccountHolderName(entity.getAccountHolderName())
                .setAccountNumber(entity.getAccountNumber())
                .setBranchCode(entity.getBranchCode())
                .setAccountType(entity.getAccountType())
                .setClaimFormDownloadCount(entity.getClaimFormDownloadCount())
                .setClaimFormDownloadedAt(entity.getClaimFormDownloadedAt());

    }
    private String coveragePlanName(String planId) {
        if (planId == null || planId.isBlank()) return null;
        return membershipPlanRepository.findById(planId)
                .map(MembershipPlanEntity::getName)
                .orElse(planId);
    }

    private MembershipReference membershipReference(String membershipId) {
        if (!StringUtils.hasText(membershipId)) {
            return new MembershipReference("", PartnerReference.empty());
        }
        try {
            return jdbcTemplate.query(
                    """
                    SELECT m.membership_no,
                           COALESCE(p.partner_no, '') AS partner_no,
                           COALESCE(p.identity_number, '') AS identity_number,
                           TRIM(CONCAT_WS(' ', NULLIF(p.name2,''), NULLIF(p.name3,''), NULLIF(p.name1,''))) AS partner_name
                      FROM membership m
                      LEFT JOIN partner_view p ON p.partner_id = m.member_id
                     WHERE m.id = ?
                    """,
                    resultSet -> resultSet.next()
                            ? new MembershipReference(
                                    resultSet.getString("membership_no"),
                                    new PartnerReference(
                                            resultSet.getString("partner_no"),
                                            resultSet.getString("identity_number"),
                                            resultSet.getString("partner_name")
                                    )
                              )
                            : new MembershipReference(membershipId, PartnerReference.empty()),
                    membershipId
            );
        } catch (Exception ignored) {
            return new MembershipReference(membershipId, PartnerReference.empty());
        }
    }

    private PartnerReference partnerReference(String partnerId) {
        if (!StringUtils.hasText(partnerId)) return PartnerReference.empty();
        try {
            return jdbcTemplate.query(
                    """
                    SELECT COALESCE(partner_no, '') AS partner_no,
                           COALESCE(identity_number, '') AS identity_number,
                           TRIM(CONCAT_WS(' ', NULLIF(name2,''), NULLIF(name3,''), NULLIF(name1,''))) AS partner_name
                      FROM partner_view
                     WHERE partner_id = ?
                    """,
                    resultSet -> resultSet.next()
                            ? new PartnerReference(
                                    resultSet.getString("partner_no"),
                                    resultSet.getString("identity_number"),
                                    resultSet.getString("partner_name")
                              )
                            : PartnerReference.empty(),
                    partnerId
            );
        } catch (Exception ignored) {
            return PartnerReference.empty();
        }
    }

    private record MembershipReference(String membershipNo, PartnerReference member) { }

    private record PartnerReference(String number, String identityNumber, String name) {
        private static PartnerReference empty() {
            return new PartnerReference("", "", "");
        }
    }

}
