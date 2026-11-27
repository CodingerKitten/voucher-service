package com.prizm.campaign;

import com.prizm.campaign.repository.CampaignRepository;
import com.prizm.campaign.service.AuditClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Per-user redemption limit tests.
 *
 * The H2 database is shared and nothing rolls back, so tests that write data
 * create their own campaigns/vouchers and use fresh user IDs.
 */
@SpringBootTest
class RedemptionLimitTest {

    @MockBean
    private AuditClient auditClient;

    @Autowired
    private CampaignRepository campaignRepository;

    @Test
    void existingCampaignsDefaultToLimitOfTwo() {
        for (long id = 1; id <= 3; id++) {
            assertEquals(2, campaignRepository.findById(id).get().getMaxRedemptionsPerUser(),
                    "campaign " + id);
        }
    }
}
