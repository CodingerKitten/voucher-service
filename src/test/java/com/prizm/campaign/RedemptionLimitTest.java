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
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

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

    /**
     * Runs every call on its own thread, released together by a latch. This class is not
     * @Transactional, so each call gets its own transaction. Any exception in a thread
     * (e.g. a lock timeout) fails the test rather than being counted as a result.
     */
    private static List<RedeemResponse> redeemConcurrently(List<Callable<RedeemResponse>> calls)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<RedeemResponse>> futures = new ArrayList<>();
            for (Callable<RedeemResponse> call : calls) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            List<RedeemResponse> results = new ArrayList<>();
            for (Future<RedeemResponse> f : futures) {
                results.add(f.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static long countWith(List<RedeemResponse> results, String result, String message) {
        return results.stream()
                .filter(r -> result.equals(r.getResult()))
                .filter(r -> message == null || message.equals(r.getMessage()))
                .count();
    }

    @Test
    void concurrentRedemptionsBySameUserRespectLimit() throws Exception {
        Campaign c = newCampaign(2, 10);
        String user = freshUser();
        List<Callable<RedeemResponse>> calls = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String code = newVoucher(c.getId()).getCode();
            calls.add(() -> voucherService.redeem(code, user));
        }

        List<RedeemResponse> results = redeemConcurrently(calls);

        assertEquals(2, countWith(results, "OK", null));
        assertEquals(8, countWith(results, "FAILED", limitMessage(2)));
        assertEquals(2, redemptionRepository.countActiveByUserAndCampaign(user, c.getId()));
        assertEquals(8, campaignRepository.findById(c.getId()).get().getRemainingStock());
    }

    @Test
    void concurrentRedemptionsOfSameVoucherOnlyOneSucceeds() throws Exception {
        Campaign c = newCampaign(2, 10);
        String code = newVoucher(c.getId()).getCode();
        List<Callable<RedeemResponse>> calls = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String user = freshUser();
            calls.add(() -> voucherService.redeem(code, user));
        }

        List<RedeemResponse> results = redeemConcurrently(calls);

        assertEquals(1, countWith(results, "OK", null));
        assertEquals(9, countWith(results, "FAILED", "Voucher already redeemed"));
        assertEquals(1, redemptionRepository.findByCampaignId(c.getId()).size());
        assertEquals(9, campaignRepository.findById(c.getId()).get().getRemainingStock());
    }

    // The @MockBean AuditClient is reset after each test, so stubs and call counts don't leak.

    @Test
    void auditCalledOnceAfterSuccessfulRedeem() {
        Campaign c = newCampaign(2, 10);
        Voucher v = newVoucher(c.getId());
        String user = freshUser();

        assertOk(voucherService.redeem(v.getCode(), user));

        verify(auditClient).recordRedemption("TEST", v.getCode(), user);
    }

    @Test
    void auditNotCalledWhenLimitRejects() {
        Campaign c = newCampaign(1, 10);
        Voucher first = newVoucher(c.getId());
        Voucher second = newVoucher(c.getId());
        String user = freshUser();

        assertOk(voucherService.redeem(first.getCode(), user));
        RedeemResponse rejected = voucherService.redeem(second.getCode(), user);

        assertEquals(limitMessage(1), rejected.getMessage());
        verify(auditClient).recordRedemption("TEST", first.getCode(), user);
        verify(auditClient, never()).recordRedemption(any(), eq(second.getCode()), any());
    }

    @Test
    void auditFailureDoesNotFailRedeem() {
        Campaign c = newCampaign(2, 10);
        Voucher v = newVoucher(c.getId());
        String user = freshUser();
        doThrow(new RuntimeException("audit down"))
                .when(auditClient).recordRedemption(anyString(), anyString(), anyString());

        assertOk(voucherService.redeem(v.getCode(), user));

        assertEquals("REDEEMED", voucherRepository.findById(v.getId()).get().getStatus());
        assertEquals(1, redemptionRepository.findByCampaignId(c.getId()).size());
    }

    @Test
    void auditRunsOutsideTransaction() {
        Campaign c = newCampaign(2, 10);
        Voucher v = newVoucher(c.getId());
        // Record the transaction state rather than asserting inside the answer: redeem()
        // catches exceptions from the audit call, so an assertion there would be swallowed.
        List<Boolean> txActiveDuringAudit = new CopyOnWriteArrayList<>();
        doAnswer(inv -> {
            txActiveDuringAudit.add(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(auditClient).recordRedemption(anyString(), anyString(), anyString());

        assertOk(voucherService.redeem(v.getCode(), freshUser()));

        assertEquals(1, txActiveDuringAudit.size(), "audit should be called exactly once");
        assertFalse(txActiveDuringAudit.get(0), "audit must not run inside the redeem transaction");
    }

    @Test
    void existingCampaignsDefaultToLimitOfTwo() {
        for (long id = 1; id <= 3; id++) {
            assertEquals(2, campaignRepository.findById(id).get().getMaxRedemptionsPerUser(),
                    "campaign " + id);
        }
    }
}
