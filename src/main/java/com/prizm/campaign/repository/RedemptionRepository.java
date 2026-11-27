package com.prizm.campaign.repository;

import com.prizm.campaign.model.Redemption;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface RedemptionRepository extends JpaRepository<Redemption, Long> {

    List<Redemption> findByVoucherId(Long voucherId);

    List<Redemption> findByCampaignId(Long campaignId);

    /**
     * Redemptions by this user in this campaign, except those whose voucher exists and is VOID.
     * There is no FK on voucher_id, so a redemption with a missing voucher still counts
     * (an inner join would silently drop it and undercount).
     */
    @Query("select count(r) from Redemption r " +
           "where r.userId = :userId and r.campaignId = :campaignId " +
           "and not exists (select v from Voucher v where v.id = r.voucherId and v.status = 'VOID')")
    long countActiveByUserAndCampaign(@Param("userId") String userId,
                                      @Param("campaignId") Long campaignId);
}
