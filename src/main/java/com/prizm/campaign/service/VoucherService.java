package com.prizm.campaign.service;

import com.prizm.campaign.dto.RedeemResponse;
import com.prizm.campaign.model.Campaign;
import com.prizm.campaign.model.Redemption;
import com.prizm.campaign.model.Voucher;
import com.prizm.campaign.repository.CampaignRepository;
import com.prizm.campaign.repository.RedemptionRepository;
import com.prizm.campaign.repository.VoucherRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Date;

@Service
public class VoucherService {

    private static final Logger log = LoggerFactory.getLogger(VoucherService.class);

    @Autowired
    private VoucherRepository voucherRepository;

    @Autowired
    private CampaignRepository campaignRepository;

    @Autowired
    private RedemptionRepository redemptionRepository;

    @Autowired
    private AuditClient auditClient;

    @Autowired
    private TransactionTemplate transactionTemplate;

    /** What the transaction hands back: the response, plus what the post-commit audit call needs. */
    private record RedeemOutcome(RedeemResponse response, String clientCode) {
        static RedeemOutcome fail(String message) {
            return new RedeemOutcome(RedeemResponse.fail(message), null);
        }
    }

    public RedeemResponse redeem(String code, String userId) {
        // Checks and writes run in one transaction holding row locks, always taken in the
        // order voucher -> campaign. The campaign lock serialises all redemptions in a
        // campaign, which makes the stock and per-user limit checks safe under concurrency.
        RedeemOutcome outcome = transactionTemplate.execute(tx -> redeemLocked(code, userId));

        // Audit only after commit, and only on success, so no locks are held during the call.
        if ("OK".equals(outcome.response().getResult())) {
            try {
                auditClient.recordRedemption(outcome.clientCode(), code, userId);
            } catch (Exception e) {
                log.error("audit call failed");
            }
        }

        return outcome.response();
    }

    private RedeemOutcome redeemLocked(String code, String userId) {
        Voucher voucher = voucherRepository.findByCodeForUpdate(code);
        if (voucher == null) {
            return RedeemOutcome.fail("Voucher not found");
        }

        Campaign campaign = campaignRepository.findByIdForUpdate(voucher.getCampaignId()).get();

        if ("REDEEMED".equals(voucher.getStatus())) {
            return RedeemOutcome.fail("Voucher already redeemed");
        }

        if ("VOID".equals(voucher.getStatus())) {
            return RedeemOutcome.fail("Voucher is void");
        }

        if (!campaign.isActive()) {
            return RedeemOutcome.fail("Campaign is not active");
        }

        if (campaign.getRemainingStock() <= 0) {
            return RedeemOutcome.fail("Campaign out of stock");
        }

        int limit = campaign.getMaxRedemptionsPerUser();
        if (redemptionRepository.countActiveByUserAndCampaign(userId, campaign.getId()) >= limit) {
            return RedeemOutcome.fail("Redemption limit reached: user may redeem at most "
                    + limit + " vouchers in this campaign");
        }

        voucher.setStatus("REDEEMED");
        voucher.setRedeemedBy(userId);
        voucher.setRedeemedAt(new Date());
        voucherRepository.save(voucher);

        campaign.setRemainingStock(campaign.getRemainingStock() - 1);
        campaignRepository.save(campaign);

        Redemption redemption = new Redemption(
                voucher.getId(), campaign.getId(), userId, new Date());
        redemptionRepository.save(redemption);

        return new RedeemOutcome(
                RedeemResponse.ok(voucher.getCode(), campaign.getRemainingStock()),
                campaign.getClientCode());
    }

    public RedeemResponse voidVoucher(String code) {
        Voucher voucher = voucherRepository.findByCode(code);
        if (voucher == null) {
            return RedeemResponse.fail("Voucher not found");
        }
        voucher.setStatus("VOID");
        voucherRepository.save(voucher);
        return RedeemResponse.ok(voucher.getCode(), null);
    }
}
