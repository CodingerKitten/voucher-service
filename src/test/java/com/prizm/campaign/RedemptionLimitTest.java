package com.prizm.campaign;

import com.prizm.campaign.dto.RedeemResponse;
import com.prizm.campaign.model.Campaign;
import com.prizm.campaign.model.Redemption;
import com.prizm.campaign.model.Voucher;
import com.prizm.campaign.repository.CampaignRepository;
import com.prizm.campaign.repository.RedemptionRepository;
import com.prizm.campaign.repository.VoucherRepository;
import com.prizm.campaign.service.AuditClient;
import com.prizm.campaign.service.VoucherService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

import java.util.Date;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Per-user redemption limit tests.
 *
 * The H2 database is shared and nothing rolls back, so tests that write data
 * create their own campaigns/vouchers and use fresh user IDs.
 */
@SpringBootTest
class RedemptionLimitTest {

    // Campaign and Voucher IDs are assigned by hand; start well above the seed data.
    private static final AtomicLong IDS = new AtomicLong(10_000);

    @MockBean
    private AuditClient auditClient;

    @Autowired
    private CampaignRepository campaignRepository;

    @Autowired
    private VoucherRepository voucherRepository;

    @Autowired
    private RedemptionRepository redemptionRepository;

    @Autowired
    private VoucherService voucherService;

    private static String limitMessage(int limit) {
        return "Redemption limit reached: user may redeem at most " + limit + " vouchers in this campaign";
    }

    private Voucher newVoucher(Long campaignId) {
        return newVoucher(campaignId, "ACTIVE");
    }

    private void assertOk(RedeemResponse res) {
        assertEquals("OK", res.getResult(), () -> "unexpected failure: " + res.getMessage());
    }

    private Campaign newCampaign(int limit, int stock) {
        Campaign c = new Campaign();
        c.setId(IDS.incrementAndGet());
        c.setName("test campaign " + c.getId());
        c.setClientCode("TEST");
        c.setTotalStock(stock);
        c.setRemainingStock(stock);
        c.setActive(true);
        c.setMaxRedemptionsPerUser(limit);
        return campaignRepository.save(c);
    }

    private Voucher newVoucher(Long campaignId, String status) {
        Voucher v = new Voucher();
        v.setId(IDS.incrementAndGet());
        v.setCampaignId(campaignId);
        v.setCode("TEST-" + v.getId());
        v.setStatus(status);
        return voucherRepository.save(v);
    }

    private void recordRedemption(Voucher v, String userId) {
        redemptionRepository.save(new Redemption(v.getId(), v.getCampaignId(), userId, new Date()));
    }

    private static String freshUser() {
        return "user-" + IDS.incrementAndGet();
    }

    @Test
    void countExcludesVoidedVouchers() {
        Campaign a = newCampaign(2, 10);
        Campaign b = newCampaign(2, 10);
        String user = freshUser();

        recordRedemption(newVoucher(a.getId(), "REDEEMED"), user);
        recordRedemption(newVoucher(a.getId(), "REDEEMED"), user);
        recordRedemption(newVoucher(a.getId(), "VOID"), user);
        recordRedemption(newVoucher(b.getId(), "REDEEMED"), user);
        // No FK on redemption.voucher_id: a row whose voucher doesn't exist must still count.
        long missingVoucherId = IDS.incrementAndGet();
        redemptionRepository.save(new Redemption(missingVoucherId, a.getId(), user, new Date()));

        assertEquals(3, redemptionRepository.countActiveByUserAndCampaign(user, a.getId()));
        assertEquals(1, redemptionRepository.countActiveByUserAndCampaign(user, b.getId()));
        assertEquals(0, redemptionRepository.countActiveByUserAndCampaign(freshUser(), a.getId()));
    }

    @Test
    void rejectsRedemptionBeyondLimit() {
        Campaign c = newCampaign(2, 10);
        Voucher v1 = newVoucher(c.getId());
        Voucher v2 = newVoucher(c.getId());
        Voucher v3 = newVoucher(c.getId());
        String user = freshUser();

        assertOk(voucherService.redeem(v1.getCode(), user));
        assertOk(voucherService.redeem(v2.getCode(), user));
        RedeemResponse third = voucherService.redeem(v3.getCode(), user);

        assertEquals("FAILED", third.getResult());
        assertEquals(limitMessage(2), third.getMessage());
        // The rejected attempt must leave no trace.
        assertEquals("ACTIVE", voucherRepository.findById(v3.getId()).get().getStatus());
        assertEquals(8, campaignRepository.findById(c.getId()).get().getRemainingStock());
        assertEquals(2, redemptionRepository.findByCampaignId(c.getId()).size());
    }

    @Test
    void voidedRedemptionDoesNotCountTowardLimit() {
        Campaign c = newCampaign(2, 10);
        Voucher v1 = newVoucher(c.getId());
        Voucher v2 = newVoucher(c.getId());
        Voucher v3 = newVoucher(c.getId());
        String user = freshUser();

        assertOk(voucherService.redeem(v1.getCode(), user));
        assertOk(voucherService.redeem(v2.getCode(), user));
        assertOk(voucherService.voidVoucher(v1.getCode()));

        assertOk(voucherService.redeem(v3.getCode(), user));
    }

    @Test
    void limitIsPerCampaign() {
        Campaign a = newCampaign(1, 10);
        Campaign b = newCampaign(1, 10);
        String user = freshUser();

        assertOk(voucherService.redeem(newVoucher(a.getId()).getCode(), user));
        assertOk(voucherService.redeem(newVoucher(b.getId()).getCode(), user));
    }

    @Test
    void limitIsPerUser() {
        Campaign c = newCampaign(1, 10);

        assertOk(voucherService.redeem(newVoucher(c.getId()).getCode(), freshUser()));
        assertOk(voucherService.redeem(newVoucher(c.getId()).getCode(), freshUser()));
    }

    @Test
    void limitUsesCampaignValue() {
        Campaign c = newCampaign(3, 10);
        String user = freshUser();

        for (int i = 0; i < 3; i++) {
            assertOk(voucherService.redeem(newVoucher(c.getId()).getCode(), user));
        }
        RedeemResponse fourth = voucherService.redeem(newVoucher(c.getId()).getCode(), user);

        assertEquals("FAILED", fourth.getResult());
        assertEquals(limitMessage(3), fourth.getMessage());
    }

    @Test
    void existingCampaignsDefaultToLimitOfTwo() {
        for (long id = 1; id <= 3; id++) {
            assertEquals(2, campaignRepository.findById(id).get().getMaxRedemptionsPerUser(),
                    "campaign " + id);
        }
    }
}
