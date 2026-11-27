package com.prizm.campaign.repository;

import com.prizm.campaign.model.Redemption;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface RedemptionRepository extends JpaRepository<Redemption, Long> {

    List<Redemption> findByVoucherId(Long voucherId);

    List<Redemption> findByCampaignId(Long campaignId);

    /** Redemptions by this user in this campaign whose voucher has not since been voided. */
    @Query("select count(r) from Redemption r join Voucher v on v.id = r.voucherId " +
           "where r.userId = :userId and r.campaignId = :campaignId and v.status <> 'VOID'")
    long countActiveByUserAndCampaign(@Param("userId") String userId,
                                      @Param("campaignId") Long campaignId);
}
