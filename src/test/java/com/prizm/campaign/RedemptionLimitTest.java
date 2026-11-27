package com.prizm.campaign;

import com.prizm.campaign.model.Campaign;
import com.prizm.campaign.model.Redemption;
import com.prizm.campaign.model.Voucher;
import com.prizm.campaign.repository.CampaignRepository;
import com.prizm.campaign.repository.RedemptionRepository;
import com.prizm.campaign.repository.VoucherRepository;
import com.prizm.campaign.service.AuditClient;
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

        assertEquals(2, redemptionRepository.countActiveByUserAndCampaign(user, a.getId()));
        assertEquals(1, redemptionRepository.countActiveByUserAndCampaign(user, b.getId()));
        assertEquals(0, redemptionRepository.countActiveByUserAndCampaign(freshUser(), a.getId()));
    }

    @Test
    void existingCampaignsDefaultToLimitOfTwo() {
        for (long id = 1; id <= 3; id++) {
            assertEquals(2, campaignRepository.findById(id).get().getMaxRedemptionsPerUser(),
                    "campaign " + id);
        }
    }
}
