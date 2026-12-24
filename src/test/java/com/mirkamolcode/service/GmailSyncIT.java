package com.mirkamolcode.service;

import com.mirkamolcode.AbstractTestConfig;
import com.mirkamolcode.detection.DetectionProperties;
import com.mirkamolcode.detection.EmailFixtures;
import com.mirkamolcode.detection.EmailKind;
import com.mirkamolcode.detection.MerchantResolver;
import com.mirkamolcode.dto.AuthDtos.TokenResponse;
import com.mirkamolcode.entity.BillingEmail;
import com.mirkamolcode.entity.ExchangeRate;
import com.mirkamolcode.entity.GmailConnection;
import com.mirkamolcode.entity.Subscription;
import com.mirkamolcode.entity.User;
import com.mirkamolcode.integration.gmail.GmailClient;
import com.mirkamolcode.integration.gmail.GmailHistoryExpiredException;
import com.mirkamolcode.integration.gmail.GmailHistoryPage;
import com.mirkamolcode.integration.gmail.GmailMessage;
import com.mirkamolcode.integration.gmail.GmailMessagePage;
import com.mirkamolcode.integration.gmail.GmailTransientException;
import com.mirkamolcode.integration.gmail.GmailUnauthorizedException;
import com.mirkamolcode.integration.google.GoogleOAuthClient;
import com.mirkamolcode.integration.google.GoogleTokens;
import com.mirkamolcode.integration.google.InvalidGrantException;
import com.mirkamolcode.model.BillingFrequency;
import com.mirkamolcode.model.BillingPlatform;
import com.mirkamolcode.model.CurrencyCode;
import com.mirkamolcode.model.PaymentMethodType;
import com.mirkamolcode.model.ReviewReason;
import com.mirkamolcode.model.GmailConnectionStatus;
import com.mirkamolcode.repository.FailedGmailMessageRepository;
import com.mirkamolcode.security.TokenCipher;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import com.mirkamolcode.event.SubscriptionRetrackedEvent;

import static org.assertj.core.api.Assertions.assertThat;

@RecordApplicationEvents
class GmailSyncIT extends AbstractTestConfig {
    private static final FakeGmail GMAIL = new FakeGmail();
    private static final FakeGoogleOAuth GOOGLE = new FakeGoogleOAuth();

    private static final GmailMessage NETFLIX_OCT = EmailFixtures.load("netflix-receipt.json");
    private static final GmailMessage NETFLIX_SEP = copy(NETFLIX_OCT, "netflix-sep", "2026-09-30T09:00:00Z", "$22.99", "$19.99");
    private static final GmailMessage NETFLIX_NOV = copy(NETFLIX_OCT, "netflix-nov", "2026-11-30T09:00:00Z", "November 30, 2026", "December 30, 2026");
    private static final GmailMessage ADOBE = EmailFixtures.load("adobe-invoice-with-pdf.json");
    private static final GmailMessage SPOTIFY_CANCELLED = EmailFixtures.load("spotify-cancellation.json");
    private static final GmailMessage NEWSLETTER = EmailFixtures.load("shop-newsletter-save-money.json");
    private static final GmailMessage BANK_PROMO = EmailFixtures.load("bank-promo-cashback.json");

    @Autowired
    private GmailSyncService underTest;
    @Autowired
    private GmailSyncScheduler scheduler;
    @Autowired
    private TokenCipher tokenCipher;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ApplicationEvents events;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private DetectionProperties detectionProperties;
    @Autowired
    private FailedGmailMessageRepository failedGmailMessageRepository;

    private TokenResponse tokens;
    private Long userId;

    @TestConfiguration
    static class FakeGoogle {
        @Bean
        @Primary
        GmailClient fakeGmailClient() {
            return GMAIL;
        }

        @Bean
        @Primary
        GoogleOAuthClient fakeGoogleOAuthClient() {
            return GOOGLE;
        }
    }

    @BeforeEach
    void setUp() {
        GMAIL.reset();
        GOOGLE.reset();
        exchangeRateRepository.save(new ExchangeRate(CurrencyCode.USD, new BigDecimal("12850.00"), LocalDate.now()));
        tokens = signIn("alex.doe@gmail.com");
        User user = userRepository.findByEmailIgnoreCase("alex.doe@gmail.com").orElseThrow();
        userId = user.getId();
        gmailConnectionRepository.save(new GmailConnection(user, "alex.doe@gmail.com", tokenCipher.encrypt("1//refresh"), "gmail.readonly gmail.send"));
    }

    @Test
    void sync_shouldGroupReceiptsIntoOneSubscriptionPerMerchant_withOnePaymentPerReceipt() {
        // given
        GMAIL.mailbox(NETFLIX_OCT, ADOBE, NETFLIX_SEP, SPOTIFY_CANCELLED, NEWSLETTER, BANK_PROMO);

        // when
        boolean ran = underTest.sync(userId);

        // then
        assertThat(ran).isTrue();
        List<Subscription> subscriptions = subscriptionsOfUser();
        assertThat(subscriptions).extracting(Subscription::getMerchantKey).containsExactlyInAnyOrder("netflix", "adobe");

        Subscription netflix = subscription("netflix");
        assertThat(netflix.getName()).isEqualTo("Netflix");
        assertThat(netflix.getPrice()).isEqualByComparingTo("22.99");
        assertThat(netflix.getLastPaymentDate()).isEqualTo(LocalDate.of(2026, 10, 30));
        assertThat(netflix.getNextPaymentDate()).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(netflix.isNeedsReview()).isFalse();
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(netflix.getId()))
                .extracting(payment -> payment.getOriginalAmount().stripTrailingZeros().toPlainString())
                .containsExactly("22.99", "19.99");

        Subscription adobe = subscription("adobe");
        assertThat(adobe.isNeedsReview()).isTrue();
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(adobe.getId())).hasSize(1);

        assertThat(countRows("billing_emails")).isEqualTo(6);
        webTestClient.get().uri(API + "/gmail/sync-status").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.state").isEqualTo("IDLE")
                .jsonPath("$.processed").isEqualTo(6)
                .jsonPath("$.total").isEqualTo(6)
                .jsonPath("$.lastSyncedAt").exists()
                .jsonPath("$.error").doesNotExist();
    }

    @Test
    void sync_shouldNotCreateSubscriptions_fromPullRequestNotificationsOrLookalikeSenders() {
        // given
        GMAIL.mailbox(EmailFixtures.load("github-pr-notification.json"), EmailFixtures.load("netflix-due-soon-from-gmail.json"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).isEmpty();
    }

    @Test
    void sync_shouldLinkEverySubscriptionToTheGmailReceiptsItCameFrom() {
        // given
        GMAIL.mailbox(NETFLIX_OCT, ADOBE, NETFLIX_SEP);

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).isNotEmpty().allSatisfy(subscription ->
                assertThat(billingEmailRepository.findBySubscriptionIdOrderByReceivedAtDesc(subscription.getId()))
                        .filteredOn(email -> email.getKind() == EmailKind.RECEIPT)
                        .isNotEmpty());
        assertThat(billingEmailRepository.findBySubscriptionIdOrderByReceivedAtDesc(subscription("netflix").getId()))
                .extracting(BillingEmail::getGmailMessageId)
                .containsExactly(NETFLIX_OCT.id(), "netflix-sep");
    }

    @Test
    void sync_shouldNotDuplicateSubscriptionsOrPayments_whenSameMessagesAppearAgain() {
        // given
        GMAIL.mailbox(NETFLIX_OCT, ADOBE, NETFLIX_SEP);
        underTest.sync(userId);
        GMAIL.historyAdds(NETFLIX_OCT.id(), ADOBE.id(), NETFLIX_NOV.id());
        GMAIL.deliver(NETFLIX_NOV);

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).hasSize(2);
        Subscription netflix = subscription("netflix");
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(netflix.getId())).hasSize(3);
        assertThat(netflix.getLastPaymentDate()).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(countRows("billing_emails")).isEqualTo(4);
        assertThat(GMAIL.fetchedIds).containsExactly(NETFLIX_OCT.id(), ADOBE.id(), NETFLIX_SEP.id(), NETFLIX_NOV.id());
    }

    @Test
    void sync_shouldStartFromHistoryIdSavedByPreviousSync() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        GMAIL.currentHistoryId = "500";
        underTest.sync(userId);
        GMAIL.historyAdds(NETFLIX_NOV.id());
        GMAIL.deliver(NETFLIX_NOV);

        // when
        underTest.sync(userId);

        // then
        assertThat(GMAIL.historyStartIds).containsExactly("500");
        assertThat(GMAIL.listQueries).hasSize(1);
        assertThat(subscription("netflix").getLastPaymentDate()).isEqualTo(LocalDate.of(2026, 11, 30));
    }

    @Test
    void sync_shouldRescanLookback_whenMailboxWasScannedWithOlderDetectionRules() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        underTest.sync(userId);
        jdbc.update("update gmail_connections set detection_rules_version = 0 where user_id = ?", userId);
        GMAIL.mailbox(NETFLIX_NOV, NETFLIX_OCT);

        // when
        underTest.sync(userId);

        // then
        assertThat(GMAIL.listQueries).hasSize(2);
        assertThat(GMAIL.listQueries.get(1)).endsWith(" newer_than:13m");
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscription("netflix").getId())).hasSize(2);
        Integer rulesVersion = jdbc.queryForObject("select detection_rules_version from gmail_connections where user_id = ?",
                Integer.class, userId);
        assertThat(rulesVersion).isEqualTo(detectionProperties.rulesVersion());
    }

    @Test
    void sync_shouldRecheckEmailMarkedIrrelevant_evenWhenLookbackSearchDoesNotListIt() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        underTest.sync(userId);
        User user = userRepository.findById(userId).orElseThrow();
        billingEmailRepository.save(BillingEmail.irrelevant(user, NETFLIX_NOV.id(), NETFLIX_NOV.receivedAt()));
        GMAIL.deliver(NETFLIX_NOV);
        jdbc.update("update gmail_connections set detection_rules_version = 0 where user_id = ?", userId);

        // when
        underTest.sync(userId);

        // then
        assertThat(subscription("netflix").getLastPaymentDate()).isEqualTo(LocalDate.of(2026, 11, 30));
    }

    @Test
    void sync_shouldRecheckIrrelevantEmailOnRetry_whenItsRecheckFailedDuringRescan() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        underTest.sync(userId);
        User user = userRepository.findById(userId).orElseThrow();
        billingEmailRepository.save(BillingEmail.irrelevant(user, NETFLIX_NOV.id(), NETFLIX_NOV.receivedAt()));
        GMAIL.deliver(NETFLIX_NOV);
        jdbc.update("update gmail_connections set detection_rules_version = 0 where user_id = ?", userId);
        GMAIL.failingIds.add(NETFLIX_NOV.id());
        underTest.sync(userId);
        GMAIL.failingIds.clear();

        // when
        underTest.sync(userId);

        // then
        assertThat(subscription("netflix").getLastPaymentDate()).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(failedGmailMessageRepository.findByUserIdAndGmailMessageId(userId, NETFLIX_NOV.id())).isEmpty();
    }

    @Test
    void sync_shouldKeepIrrelevantEmail_whenItIsStillIrrelevantUnderNewRules() {
        // given
        GMAIL.mailbox(NEWSLETTER, NETFLIX_OCT);
        underTest.sync(userId);
        jdbc.update("update gmail_connections set detection_rules_version = 0 where user_id = ?", userId);

        // when
        underTest.sync(userId);

        // then
        assertThat(billingEmailRepository.existsByUserIdAndGmailMessageId(userId, NEWSLETTER.id())).isTrue();
    }

    @Test
    void sync_shouldNotMarkRulesCurrent_whenGmailIsDisconnectedDuringRescan() throws Exception {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        underTest.sync(userId);
        jdbc.update("update gmail_connections set detection_rules_version = 0 where user_id = ?", userId);
        GMAIL.mailbox(NETFLIX_NOV, NETFLIX_OCT);
        GMAIL.blockFetchOf(NETFLIX_NOV.id());
        ExecutorService threads = Executors.newSingleThreadExecutor();
        Future<Boolean> running = threads.submit(() -> underTest.sync(userId));
        GMAIL.awaitBlockedFetch();
        jdbc.update("update gmail_connections set status = 'DISCONNECTED' where user_id = ?", userId);

        // when
        GMAIL.releaseFetch();
        running.get(5, TimeUnit.SECONDS);
        threads.shutdown();

        // then
        Integer rulesVersion = jdbc.queryForObject("select detection_rules_version from gmail_connections where user_id = ?",
                Integer.class, userId);
        assertThat(rulesVersion).isZero();
    }

    @Test
    void sync_shouldNotRescanLookback_whenDetectionRulesAreCurrent() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        underTest.sync(userId);
        GMAIL.mailbox(NETFLIX_NOV, NETFLIX_OCT);

        // when
        underTest.sync(userId);

        // then
        assertThat(GMAIL.listQueries).hasSize(1);
    }

    @Test
    void sync_shouldFallBackToListingMailSinceLastSync_whenGmailHistoryExpired() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        underTest.sync(userId);
        Instant lastSyncedAt = gmailConnectionRepository.findByUserId(userId).orElseThrow().getLastSyncedAt();
        GMAIL.historyExpired = true;
        GMAIL.mailbox(NETFLIX_NOV, NETFLIX_OCT);

        // when
        underTest.sync(userId);

        // then
        assertThat(GMAIL.listQueries).hasSize(2);
        assertThat(GMAIL.listQueries.get(1)).contains("after:" + lastSyncedAt.minus(Duration.ofDays(1)).getEpochSecond());
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscription("netflix").getId())).hasSize(2);
        assertThat(GMAIL.fetchedIds).containsExactly(NETFLIX_OCT.id(), NETFLIX_NOV.id());
        GmailConnection connection = gmailConnectionRepository.findByUserId(userId).orElseThrow();
        assertThat(connection.getSyncState().name()).isEqualTo("IDLE");
        assertThat(connection.getSyncError()).isNull();
    }

    @Test
    void sync_shouldContinuePastBadEmail_andRetryItOnNextSync() {
        // given
        GMAIL.mailbox(NETFLIX_OCT, ADOBE, NETFLIX_SEP);
        GMAIL.failingIds.add(ADOBE.id());

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).extracting(Subscription::getMerchantKey).containsExactly("netflix");
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscription("netflix").getId())).hasSize(2);
        GmailConnection afterFirst = gmailConnectionRepository.findByUserId(userId).orElseThrow();
        assertThat(afterFirst.getSyncState().name()).isEqualTo("IDLE");
        assertThat(afterFirst.getSyncError()).isEqualTo("SOME_EMAILS_FAILED");
        assertThat(afterFirst.getHistoryId()).isEqualTo("100");

        // when
        GMAIL.failingIds.clear();
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).extracting(Subscription::getMerchantKey).containsExactlyInAnyOrder("netflix", "adobe");
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscription("netflix").getId())).hasSize(2);
        assertThat(gmailConnectionRepository.findByUserId(userId).orElseThrow().getSyncError()).isNull();
    }

    @Test
    void sync_shouldKeepHiddenSubscriptionHidden_andNotRecreateIt() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        underTest.sync(userId);
        Long netflixId = subscription("netflix").getId();
        webTestClient.post().uri(API + "/subscriptions/" + netflixId + "/hide").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.hidden").isEqualTo(true);
        GMAIL.historyAdds(NETFLIX_NOV.id());
        GMAIL.deliver(NETFLIX_NOV);

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).hasSize(1);
        assertThat(subscription("netflix").isHidden()).isTrue();
        webTestClient.get().uri(API + "/subscriptions").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.content.length()").isEqualTo(0);
        webTestClient.get().uri(API + "/subscriptions?hidden=true").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.content[0].id").isEqualTo(netflixId.intValue());
    }

    @Test
    void sync_shouldRunExactlyOnce_whenTriggeredTwiceAtTheSameMoment() throws Exception {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        GMAIL.blockListing();
        ExecutorService threads = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);

        // when
        Future<Boolean> first = threads.submit(() -> {
            start.await();
            return underTest.sync(userId);
        });
        Future<Boolean> second = threads.submit(() -> {
            start.await();
            return underTest.sync(userId);
        });
        start.countDown();
        GMAIL.awaitListingStarted();
        boolean secondFinishedWhileFirstRuns = first.isDone() ^ second.isDone();
        GMAIL.releaseListing();

        // then
        assertThat(secondFinishedWhileFirstRuns).isTrue();
        assertThat(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
        assertThat(GMAIL.listQueries).hasSize(1);
        threads.shutdown();
    }

    @Test
    void requestSync_shouldBeRejected_whileScheduledSyncIsRunning() throws Exception {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        GMAIL.blockListing();
        ExecutorService threads = Executors.newSingleThreadExecutor();
        Future<?> scheduled = threads.submit(scheduler::syncAllConnectedMailboxes);
        GMAIL.awaitListingStarted();

        // when / then
        webTestClient.post().uri(API + "/gmail/sync").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.errorCode").isEqualTo("SYNC_ALREADY_RUNNING");
        webTestClient.get().uri(API + "/gmail/sync-status").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.state").isEqualTo("RUNNING");

        GMAIL.releaseListing();
        scheduled.get(5, TimeUnit.SECONDS);
        threads.shutdown();
        assertThat(GMAIL.listQueries).hasSize(1);
    }

    @Test
    void sync_shouldFailWithReconnectRequired_whenRefreshTokenIsRevokedMidSync_andResumeCleanlyLater() {
        // given
        GMAIL.mailbox(NETFLIX_OCT, NETFLIX_SEP, ADOBE);
        GMAIL.revokeAccessAfterFetches(2);
        GOOGLE.revokeAfterRefreshes(1);

        // when
        underTest.sync(userId);

        // then
        GmailConnection failed = gmailConnectionRepository.findByUserId(userId).orElseThrow();
        assertThat(failed.getSyncState().name()).isEqualTo("FAILED");
        assertThat(failed.getSyncError()).isEqualTo("RECONNECT_REQUIRED");
        assertThat(failed.getStatus()).isEqualTo(GmailConnectionStatus.DISCONNECTED);
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscription("netflix").getId())).hasSize(2);
        webTestClient.get().uri(API + "/gmail/sync-status").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.state").isEqualTo("FAILED")
                .jsonPath("$.error").isEqualTo("RECONNECT_REQUIRED");

        // when
        GMAIL.restoreAccess();
        GOOGLE.reset();
        failed.reconnect("alex.doe@gmail.com", tokenCipher.encrypt("1//new-refresh"), "gmail.readonly gmail.send");
        gmailConnectionRepository.save(failed);
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).extracting(Subscription::getMerchantKey).containsExactlyInAnyOrder("netflix", "adobe");
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscription("netflix").getId())).hasSize(2);
        assertThat(countRows("billing_emails")).isEqualTo(3);
        assertThat(gmailConnectionRepository.findByUserId(userId).orElseThrow().getSyncState().name()).isEqualTo("IDLE");
    }

    @Test
    void sync_shouldPersistOnlyExtractedFieldsAndAttachmentMetadata_neverBodiesOrPdfBytes() {
        // given
        GMAIL.mailbox(ADOBE, NETFLIX_OCT, NEWSLETTER);

        // when
        underTest.sync(userId);

        // then
        assertThat(jdbc.queryForList("select filename, mime_type, size_bytes, gmail_attachment_id from email_attachments"))
                .singleElement()
                .satisfies(row -> {
                    assertThat(row.get("filename")).isEqualTo("Invoice_1234567890.pdf");
                    assertThat(row.get("mime_type")).isEqualTo("application/pdf");
                    assertThat(row.get("size_bytes")).isEqualTo(48213L);
                    assertThat(row.get("gmail_attachment_id")).isEqualTo("ANGjdJ8_recorded_attachment_id_adobe");
                });
        String everythingStored = String.join("\n", jdbc.queryForList(
                "select to_jsonb(t)::text from (select * from billing_emails) t "
                        + "union all select to_jsonb(t)::text from (select * from email_attachments) t "
                        + "union all select to_jsonb(t)::text from (select * from subscriptions) t "
                        + "union all select to_jsonb(t)::text from (select * from payment_history) t", String.class));
        assertThat(everythingStored)
                .doesNotContain("Thanks for your purchase")
                .doesNotContain("Invoice number: 1234567890")
                .doesNotContain("Payment method: Visa")
                .doesNotContain("Start your monthly snack subscription")
                .doesNotContain("Save $10 on your first subscription box");
        assertThat(columnsOf("billing_emails")).containsExactlyInAnyOrder("id", "user_id", "subscription_id", "gmail_message_id",
                "thread_id", "kind", "sender", "subject", "received_at", "confidence", "merchant_key", "access_ends_on",
                "recurrence_candidate", "sender_domain", "customer_reference", "invoice_reference", "parsed_amount",
                "parsed_currency", "billed_on", "awaiting_account", "account_guessed", "created_at", "updated_at");
        assertThat(columnsOf("email_attachments")).containsExactlyInAnyOrder("id", "billing_email_id", "gmail_attachment_id",
                "filename", "mime_type", "size_bytes", "created_at", "updated_at");
        assertThat(jdbc.queryForList("select sender, subject from billing_emails where kind = 'IRRELEVANT'"))
                .allSatisfy(row -> assertThat(row.values()).containsOnlyNulls());
    }

    @Test
    void requestSync_shouldAcceptRequest_andRejectWhenGmailIsNotConnected() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);

        // when / then
        webTestClient.post().uri(API + "/gmail/sync").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isAccepted();
        assertThat(subscription("netflix")).isNotNull();

        String otherUser = bearer(signIn("no-gmail@example.com"));
        webTestClient.post().uri(API + "/gmail/sync").header("Authorization", otherUser).exchange()
                .expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.errorCode").isEqualTo("GMAIL_RECONNECT_REQUIRED");
    }

    @Test
    void findEmails_shouldListOwnBillingEmailsWithAttachments_andHideThemFromOtherUsers() {
        // given
        GMAIL.mailbox(ADOBE);
        underTest.sync(userId);
        Long adobeId = subscription("adobe").getId();

        // when / then
        webTestClient.get().uri(API + "/subscriptions/" + adobeId + "/emails").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$[0].kind").isEqualTo("RECEIPT")
                .jsonPath("$[0].sender").isEqualTo("Adobe <message@adobe.com>")
                .jsonPath("$[0].subject").isEqualTo("Your Adobe invoice is ready")
                .jsonPath("$[0].attachments[0].filename").isEqualTo("Invoice_1234567890.pdf")
                .jsonPath("$[0].attachments[0].sizeBytes").isEqualTo(48213);

        webTestClient.get().uri(API + "/subscriptions/" + adobeId + "/emails").header("Authorization", bearer(signIn("intruder@example.com"))).exchange()
                .expectStatus().isNotFound();
    }

    @Test
    void update_shouldClearNeedsReview_forDetectedSubscription() {
        // given
        GMAIL.mailbox(ADOBE);
        underTest.sync(userId);
        Subscription adobe = subscription("adobe");

        // when / then
        webTestClient.put().uri(API + "/subscriptions/" + adobe.getId()).header("Authorization", bearer(tokens))
                .bodyValue(new com.mirkamolcode.dto.request.SubscriptionRequest("Adobe Creative Cloud", new BigDecimal("59.99"), CurrencyCode.USD,
                        com.mirkamolcode.model.BillingFrequency.MONTHLY, com.mirkamolcode.model.SubscriptionStatus.ACTIVE,
                        com.mirkamolcode.model.SubscriptionCategory.PRODUCTIVITY, LocalDate.of(2026, 10, 12)))
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.needsReview").isEqualTo(false);
    }

    @Test
    void sync_shouldRetryPermanentlyFailingEmailAtMostThreeTimes_withoutBlockingHistory() {
        // given
        GMAIL.mailbox(NETFLIX_OCT, ADOBE);
        GMAIL.failingIds.add(ADOBE.id());
        underTest.sync(userId);

        // when
        GMAIL.historyAdds(NETFLIX_NOV.id());
        GMAIL.deliver(NETFLIX_NOV);
        underTest.sync(userId);
        underTest.sync(userId);
        underTest.sync(userId);

        // then
        assertThat(GMAIL.attempts(ADOBE.id())).isEqualTo(3);
        assertThat(subscription("netflix").getLastPaymentDate()).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(GMAIL.historyStartIds).containsOnly("100");
        assertThat(gmailConnectionRepository.findByUserId(userId).orElseThrow().getSyncError()).isNull();
    }

    @Test
    void sync_shouldKeepReceiptRetryable_whileNoExchangeRateIsAvailable() {
        // given
        withoutAnyExchangeRate();
        GMAIL.mailbox(NETFLIX_OCT);

        // when
        for (int i = 0; i < 4; i++)
            underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).isEmpty();
        assertThat(jdbc.queryForObject("select attempts from failed_gmail_messages where gmail_message_id = ?",
                Integer.class, NETFLIX_OCT.id())).isEqualTo(1);
    }

    @Test
    void sync_shouldRecordWaitingReceipt_onceAnExchangeRateIsAvailable() {
        // given
        withoutAnyExchangeRate();
        GMAIL.mailbox(NETFLIX_OCT);
        underTest.sync(userId);
        exchangeRateRepository.save(new ExchangeRate(CurrencyCode.USD, new BigDecimal("12850.00"), LocalDate.now()));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).extracting(Subscription::getMerchantKey).containsExactly("netflix");
        assertThat(jdbc.queryForObject("select count(*) from failed_gmail_messages", Integer.class)).isZero();
    }

    @Test
    void sync_shouldTreatHeaderFetchFailureAsOneBadEmail_inIncrementalMode() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        underTest.sync(userId);
        GMAIL.historyAdds(ADOBE.id(), NETFLIX_NOV.id());
        GMAIL.deliver(ADOBE);
        GMAIL.deliver(NETFLIX_NOV);
        GMAIL.failingHeaderIds.add(ADOBE.id());

        // when
        underTest.sync(userId);

        // then
        GmailConnection connection = gmailConnectionRepository.findByUserId(userId).orElseThrow();
        assertThat(connection.getSyncState().name()).isEqualTo("IDLE");
        assertThat(connection.getSyncError()).isEqualTo("SOME_EMAILS_FAILED");
        assertThat(subscription("netflix").getLastPaymentDate()).isEqualTo(LocalDate.of(2026, 11, 30));

        // when
        GMAIL.failingHeaderIds.clear();
        GMAIL.historyAdds();
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).extracting(Subscription::getMerchantKey).containsExactlyInAnyOrder("netflix", "adobe");
    }

    @Test
    void sync_shouldKeepItsClaim_whileItIsStillMakingProgress() throws Exception {
        // given
        GMAIL.mailbox(NETFLIX_OCT, NETFLIX_SEP);
        GMAIL.blockFetchOf(NETFLIX_SEP.id());
        ExecutorService threads = Executors.newSingleThreadExecutor();
        Future<Boolean> running = threads.submit(() -> underTest.sync(userId));
        GMAIL.awaitBlockedFetch();
        jdbc.update("update gmail_connections set sync_started_at = now() - interval '2 hours' where user_id = ?", userId);

        // when
        boolean secondClaimed = underTest.sync(userId);

        // then
        assertThat(secondClaimed).isFalse();
        GMAIL.releaseFetch();
        assertThat(running.get(5, TimeUnit.SECONDS)).isTrue();
        threads.shutdown();
    }

    @Test
    void sync_shouldNotLetStaleRunOverwriteNewerRun_whenItWakesUp() throws Exception {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        GMAIL.blockListing();
        ExecutorService threads = Executors.newSingleThreadExecutor();
        Future<Boolean> stale = threads.submit(() -> underTest.sync(userId));
        GMAIL.awaitListingStarted();
        jdbc.update("update gmail_connections set sync_started_at = now() - interval '2 hours', sync_heartbeat_at = now() - interval '2 hours' where user_id = ?", userId);

        // when
        boolean newer = underTest.sync(userId);
        GmailConnection afterNewer = gmailConnectionRepository.findByUserId(userId).orElseThrow();
        GMAIL.releaseListing();
        stale.get(5, TimeUnit.SECONDS);
        threads.shutdown();

        // then
        assertThat(newer).isTrue();
        GmailConnection finalState = gmailConnectionRepository.findByUserId(userId).orElseThrow();
        assertThat(finalState.getSyncState().name()).isEqualTo("IDLE");
        assertThat(finalState.getLastSyncedAt()).isEqualTo(afterNewer.getLastSyncedAt());
        assertThat(finalState.getSyncProcessed()).isEqualTo(1);
        assertThat(countRows("billing_emails")).isEqualTo(1);
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscription("netflix").getId())).hasSize(1);
    }

    @Test
    void sync_shouldNotCreateSubscription_fromReceiptWithoutAmount() {
        // given
        GMAIL.mailbox(new GmailMessage("openai-receipt", "openai-receipt", Instant.parse("2026-10-05T03:00:00Z"),
                "OpenAI <noreply@tm.openai.com>", "Your ChatGPT Plus receipt", null,
                "Thanks for your payment. See your account page for details."));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).isEmpty();
    }

    @Test
    void sync_shouldNotRecreateDeletedSubscription_fromEmailsOlderThanDeletion() {
        // given
        GmailMessage olderReceipt = receiptFromNetflix("netflix-before-delete", Instant.now().minus(Duration.ofDays(20)));
        GMAIL.mailbox(receiptFromNetflix("netflix-recent", Instant.now().minus(Duration.ofDays(5))), olderReceipt);
        GMAIL.failingIds.add(olderReceipt.id());
        underTest.sync(userId);
        deleteSubscription(subscription("netflix").getId());

        // when
        GMAIL.failingIds.clear();
        jdbc.update("update gmail_connections set history_id = null where user_id = ?", userId);
        underTest.sync(userId);

        // then
        assertThat(subscriptionRepository.findByUserIdAndMerchantKeyAndIsDeletedFalse(userId, "netflix")).isEmpty();
        assertThat(events.stream(SubscriptionRetrackedEvent.class)).isEmpty();
    }

    @Test
    void sync_shouldCreateFreshSubscription_andAnnounceRetracking_whenReceiptArrivesAfterDeletion() {
        // given
        GMAIL.mailbox(receiptFromNetflix("netflix-before", Instant.now().minus(Duration.ofDays(5))));
        underTest.sync(userId);
        Long deletedId = subscription("netflix").getId();
        deleteSubscription(deletedId);
        Instant chargedAgain = Instant.now().plus(Duration.ofDays(1));
        GmailMessage newReceipt = receiptFromNetflix("netflix-after", chargedAgain);
        GMAIL.historyAdds(newReceipt.id());
        GMAIL.deliver(newReceipt);

        // when
        underTest.sync(userId);

        // then
        Subscription fresh = subscription("netflix");
        assertThat(fresh.getId()).isNotEqualTo(deletedId);
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(fresh.getId())).hasSize(1);
        assertThat(events.stream(SubscriptionRetrackedEvent.class))
                .singleElement()
                .satisfies(event -> {
                    assertThat(event.userId()).isEqualTo(userId);
                    assertThat(event.subscriptionId()).isEqualTo(fresh.getId());
                    assertThat(event.merchantName()).isEqualTo("Netflix");
                    assertThat(event.chargedOn()).isEqualTo(LocalDate.ofInstant(chargedAgain, java.time.ZoneOffset.UTC));
                });
    }

    @Test
    void sync_shouldTrackEachRecurringAppleLineItemAsItsOwnSubscription_andSkipOneTimePurchases() {
        // given
        GMAIL.mailbox(EmailFixtures.load("apple-multi-item-invoice.json"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).extracting(Subscription::getMerchantKey)
                .containsExactlyInAnyOrder("telegram-messenger", "icloud");

        Subscription telegram = subscription("telegram-messenger");
        assertThat(telegram.getName()).isEqualTo("Telegram Messenger");
        assertThat(telegram.getPlanName()).isEqualTo("Telegram Premium");
        assertThat(telegram.getFrequency()).isEqualTo(BillingFrequency.MONTHLY);
        assertThat(telegram.getPrice()).isEqualByComparingTo("3.99");
        assertThat(telegram.getCurrency()).isEqualTo(CurrencyCode.USD);
        assertThat(telegram.getLastPaymentDate()).isEqualTo(LocalDate.of(2025, 12, 6));
        assertThat(telegram.getNextPaymentDate()).isEqualTo(LocalDate.of(2026, 1, 7));
        assertThat(telegram.getBillingPlatform()).isEqualTo(BillingPlatform.APPLE);
        assertThat(telegram.getPaymentMethodType()).isEqualTo(PaymentMethodType.CARD);
        assertThat(telegram.getCardBrand()).isEqualTo("Visa");
        assertThat(telegram.getCardLast4()).isEqualTo("4242");

        Subscription icloud = subscription("icloud");
        assertThat(icloud.getName()).isEqualTo("iCloud+");
        assertThat(icloud.getPlanName()).isEqualTo("200 GB");
        assertThat(icloud.getFrequency()).isEqualTo(BillingFrequency.ANNUAL);
        assertThat(icloud.getPrice()).isEqualByComparingTo("29.99");

        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(telegram.getId())).hasSize(1);
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(icloud.getId())).hasSize(1);
        assertThat(countRows("billing_emails")).isEqualTo(1);
    }

    @Test
    void sync_shouldNotCreateLegacyAppleRow_fromSenderNamedApple() {
        // given
        GMAIL.mailbox(EmailFixtures.load("apple-telegram-invoice.json"),
                appleSubscriptionConfirmation("named-apple", "Apple <billing@apple-billing.com>"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).extracting(Subscription::getMerchantKey)
                .doesNotContain(MerchantResolver.LEGACY_APPLE_KEY)
                .contains("telegram-messenger");
        assertThat(countRows("failed_gmail_messages")).isZero();
    }

    @Test
    void sync_shouldNotPostLookAlikeNetflixSender_ontoRealNetflixSubscription() {
        // given
        GMAIL.mailbox(new GmailMessage("netflix-look-alike", "netflix-look-alike", Instant.parse("2026-11-05T10:00:00Z"),
                "Netflix <billing@netflix-mail.example>", "Your monthly invoice", null,
                "Thanks for your payment. Amount charged: $99.99 per month."), NETFLIX_OCT);

        // when
        underTest.sync(userId);

        // then
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscription("netflix").getId()))
                .extracting(payment -> payment.getOriginalAmount().stripTrailingZeros().toPlainString())
                .doesNotContain("99.99");
    }

    @Test
    void sync_shouldRecordVerifiedAppleEmailRightAway() {
        // given
        GMAIL.mailbox(appleSubscriptionConfirmation("apple-confirmation", "Apple <no_reply@email.apple.com>"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscription("apple-tv").getPrice()).isEqualByComparingTo("9.99");
        assertThat(countRows("failed_gmail_messages")).isZero();
    }

    @Test
    void sync_shouldRecordPriceChangeNotice_withoutChangingCurrentPrice() {
        // given
        GMAIL.mailbox(new GmailMessage("netflix-price", "netflix-price", Instant.parse("2026-11-10T09:00:00Z"),
                "Netflix <info@account.netflix.com>", "Your Netflix price is changing", null,
                "Your monthly price will change from $22.99 to $24.99 starting December 30, 2026."), NETFLIX_OCT);

        // when
        underTest.sync(userId);

        // then
        Subscription netflix = subscription("netflix");
        assertThat(netflix.getPrice()).isEqualByComparingTo("22.99");
        webTestClient.get().uri(API + "/subscriptions/" + netflix.getId()).header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.latestPriceChange.oldAmount").isEqualTo(22.99)
                .jsonPath("$.latestPriceChange.newAmount").isEqualTo(24.99)
                .jsonPath("$.latestPriceChange.currency").isEqualTo("USD")
                .jsonPath("$.latestPriceChange.effectiveOn").isEqualTo("2026-12-30")
                .jsonPath("$.latestPriceChange.source").isEqualTo("NOTICE");
    }

    @Test
    void sync_shouldRecordPriceChange_whenNextSameCycleInvoiceChargesNewAmount() {
        // given
        GMAIL.mailbox(NETFLIX_SEP);
        underTest.sync(userId);
        GMAIL.deliver(NETFLIX_OCT);
        GMAIL.historyAdds(NETFLIX_OCT.id());

        // when
        underTest.sync(userId);

        // then
        webTestClient.get().uri(API + "/subscriptions/" + subscription("netflix").getId()).header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.latestPriceChange.oldAmount").isEqualTo(19.99)
                .jsonPath("$.latestPriceChange.newAmount").isEqualTo(22.99)
                .jsonPath("$.latestPriceChange.effectiveOn").isEqualTo("2026-10-30")
                .jsonPath("$.latestPriceChange.source").isEqualTo("INVOICE");
    }

    @Test
    void sync_shouldNotRecordPriceChange_whenInvoiceSwitchesCurrency() {
        // given
        GMAIL.mailbox(NETFLIX_SEP);
        underTest.sync(userId);
        GmailMessage octoberInEuro = copy(NETFLIX_OCT, "netflix-oct-eur", "2026-10-30T09:00:00Z", "$22.99", "€22.99");
        GMAIL.deliver(octoberInEuro);
        GMAIL.historyAdds(octoberInEuro.id());

        // when
        underTest.sync(userId);

        // then
        webTestClient.get().uri(API + "/subscriptions/" + subscription("netflix").getId()).header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.latestPriceChange").doesNotExist();
    }

    @Test
    void sync_shouldNotRecordPriceChange_forUsageBasedHetznerInvoices() {
        // given
        GmailMessage october = EmailFixtures.load("hetzner-invoice.json");
        GMAIL.mailbox(october);
        underTest.sync(userId);
        GmailMessage november = copy(october, "hetzner-nov", "2026-11-12T05:08:00Z", "10.09", "14.37");
        GMAIL.deliver(november);
        GMAIL.historyAdds(november.id());

        // when
        underTest.sync(userId);

        // then
        webTestClient.get().uri(API + "/subscriptions/" + subscription("hetzner").getId()).header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.latestPriceChange").doesNotExist();
    }

    @Test
    void sync_shouldDetectCategoryOfKnownMerchant_withHighConfidence() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);

        // when
        underTest.sync(userId);

        // then
        webTestClient.get().uri(API + "/subscriptions/" + subscription("netflix").getId()).header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.category").isEqualTo("ENTERTAINMENT")
                .jsonPath("$.categorySource").isEqualTo("DETECTED")
                .jsonPath("$.categoryConfidence").isEqualTo("HIGH");
    }

    @Test
    void sync_shouldDetectInfrastructure_forDomainOrderFromUnknownRegistrar() {
        // given
        GMAIL.mailbox(EmailFixtures.authenticated(new GmailMessage("domain-order", "t-domain", Instant.parse("2026-11-06T20:04:51Z"),
                "Namecheap Support <support@namecheap.example>", "Namecheap Order Summary (Order# 100000001);",
                "<p>Final Cost: $12.28</p><table><tr><td>Domain Registration example.com</td><td>1 year</td><td>$12.28</td></tr>"
                        + "<tr><td colspan=\"4\">TOTAL</td><td>$12.28</td></tr></table><p>Renewals: select auto-renewal for your domains.</p>",
                "Final Cost : $12.28\nOrder details are available only in HTML email.")));

        // when
        underTest.sync(userId);

        // then
        webTestClient.get().uri(API + "/subscriptions/" + subscription("namecheap-support").getId()).header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.category").isEqualTo("INFRASTRUCTURE")
                .jsonPath("$.categorySource").isEqualTo("DETECTED");
    }

    @Test
    void sync_shouldDetectInfrastructure_forFreeFirstYearDomainTrial() {
        // given
        GMAIL.mailbox(EmailFixtures.authenticated(new GmailMessage("domain-free-year", "t-free-year", Instant.parse("2026-08-22T07:47:55Z"),
                "name.com Support <noreply@name.example>", "Name.com - Order Confirmation - 20000001", null,
                "Automatic renewal is now enabled through your default payment profile.\n"
                        + "example.app Registration 1 year(s) $0.00 Success\nOrder Total: $0.00")));

        // when
        underTest.sync(userId);

        // then
        webTestClient.get().uri(API + "/subscriptions/" + subscription("name-com-support").getId()).header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.category").isEqualTo("INFRASTRUCTURE");
    }

    @Test
    void sync_shouldKeepCategoryTheUserChose_whenLaterReceiptArrives() {
        // given
        GMAIL.mailbox(NETFLIX_SEP);
        underTest.sync(userId);
        Subscription netflix = subscription("netflix");
        webTestClient.put().uri(API + "/subscriptions/" + netflix.getId()).header("Authorization", bearer(tokens))
                .bodyValue(new com.mirkamolcode.dto.request.SubscriptionRequest(netflix.getName(), netflix.getPrice(), netflix.getCurrency(),
                        netflix.getFrequency(), netflix.getStatus(), com.mirkamolcode.model.SubscriptionCategory.PRODUCTIVITY,
                        netflix.getStartDate()))
                .exchange()
                .expectStatus().isOk();
        GMAIL.deliver(NETFLIX_OCT);
        GMAIL.historyAdds(NETFLIX_OCT.id());

        // when
        underTest.sync(userId);

        // then
        webTestClient.get().uri(API + "/subscriptions/" + netflix.getId()).header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.category").isEqualTo("PRODUCTIVITY")
                .jsonPath("$.categorySource").isEqualTo("USER");
    }

    @Test
    void sync_shouldTrackFreeTrial_withoutCountingItAsPaymentOrSpending() {
        // given
        GMAIL.mailbox(netflixTrial("Welcome! Your free trial ends on December 4, 2026. After your trial, you'll be charged $22.99 per month."));

        // when
        underTest.sync(userId);

        // then
        Subscription netflix = subscription("netflix");
        assertThat(netflix.getStatus()).isEqualTo(com.mirkamolcode.model.SubscriptionStatus.TRIAL);
        assertThat(netflix.getTrialEndsOn()).isEqualTo(LocalDate.of(2026, 12, 4));
        assertThat(netflix.getPrice()).isEqualByComparingTo("22.99");
        assertThat(netflix.getFrequency()).isEqualTo(BillingFrequency.MONTHLY);
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(netflix.getId())).isEmpty();
        webTestClient.get().uri(API + "/statistics/summary").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.monthlyTotalUzs").value(total -> assertThat(new BigDecimal(total.toString())).isZero());
    }

    @Test
    void sync_shouldTrackFreeTrial_withUnknownPriceLeftEmpty() {
        // given
        GMAIL.mailbox(netflixTrial("Welcome! Your free trial ends on December 4, 2026."));

        // when
        underTest.sync(userId);

        // then
        webTestClient.get().uri(API + "/subscriptions/" + subscription("netflix").getId()).header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("TRIAL")
                .jsonPath("$.trialEndsOn").isEqualTo("2026-12-04")
                .jsonPath("$.price").isEmpty()
                .jsonPath("$.currency").isEmpty();
    }

    @Test
    void sync_shouldConvertTrialIntoSameSubscription_whenFirstPaidInvoiceArrives() {
        // given
        GMAIL.mailbox(netflixTrial("Welcome! Your free trial ends on November 30, 2026."));
        underTest.sync(userId);
        GMAIL.deliver(NETFLIX_NOV);
        GMAIL.historyAdds(NETFLIX_NOV.id());

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).hasSize(1);
        Subscription netflix = subscription("netflix");
        assertThat(netflix.getStatus()).isEqualTo(com.mirkamolcode.model.SubscriptionStatus.ACTIVE);
        assertThat(netflix.getTrialEndsOn()).isNull();
        assertThat(netflix.getPrice()).isEqualByComparingTo("22.99");
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(netflix.getId())).hasSize(1);
    }

    @Test
    void sync_shouldTrackUnknownMerchantTrial_asFreeTrialThatNeedsReview() {
        // given
        GMAIL.mailbox(EmailFixtures.load("unknown-trial-started.json"));

        // when
        underTest.sync(userId);

        // then
        Subscription trial = subscription("acme-notes");
        assertThat(trial.getStatus()).isEqualTo(com.mirkamolcode.model.SubscriptionStatus.TRIAL);
        assertThat(trial.getTrialEndsOn()).isEqualTo(LocalDate.of(2026, 12, 4));
        assertThat(trial.isNeedsReview()).isTrue();
        assertThat(trial.getReviewReason()).isEqualTo(com.mirkamolcode.model.ReviewReason.UNCONFIRMED_TRIAL);
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(trial.getId())).isEmpty();
    }

    @Test
    void sync_shouldNeverRecordZeroTrialChargeAsPayment() {
        // given
        GmailMessage started = EmailFixtures.load("unknown-trial-started.json");
        GMAIL.mailbox(copy(started, "19d0trial0000zero", "2026-11-04T09:00:00Z", "Thanks for signing up.",
                "Thanks for signing up. Today's charge: $0.00."));

        // when
        underTest.sync(userId);

        // then
        Subscription trial = subscription("acme-notes");
        assertThat(trial.getStatus()).isEqualTo(com.mirkamolcode.model.SubscriptionStatus.TRIAL);
        assertThat(trial.getPrice()).isEqualByComparingTo("8.00");
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(trial.getId())).isEmpty();
    }

    @Test
    void sync_shouldTrackTrialWithEstimatedEnd_fromStatedLength() {
        // given
        GMAIL.mailbox(EmailFixtures.load("trial-started-14-day.json"));

        // when
        underTest.sync(userId);

        // then
        webTestClient.get().uri(API + "/subscriptions/" + subscription("acme-family-tree").getId()).header("Authorization", bearer(tokens))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("TRIAL")
                .jsonPath("$.trialEndsOn").isEqualTo("2026-11-18")
                .jsonPath("$.trialEndEstimated").isEqualTo(true)
                .jsonPath("$.price").isEqualTo(24.99);
    }

    @Test
    void sync_shouldReplaceEstimatedTrialEnd_withExplicitDateFromLaterEmail() {
        // given
        GMAIL.mailbox(EmailFixtures.load("trial-started-14-day.json"));
        underTest.sync(userId);
        GmailMessage reminder = EmailFixtures.load("trial-ends-date.json");
        GMAIL.deliver(reminder);
        GMAIL.historyAdds(reminder.id());

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).hasSize(1);
        Subscription trial = subscription("acme-family-tree");
        assertThat(trial.getTrialEndsOn()).isEqualTo(LocalDate.of(2026, 11, 16));
        assertThat(trial.isTrialEndEstimated()).isFalse();
    }

    @Test
    void sync_shouldKeepExplicitTrialEnd_whenLaterEmailOnlyStatesLength() {
        // given
        GMAIL.mailbox(new GmailMessage("acme-explicit", "acme-explicit", Instant.parse("2026-11-04T08:00:00Z"),
                "Acme Family Tree <familytree@email.acmefamilytree.example>", "Thanks for starting your free trial", null,
                "Thanks for starting your free trial, Alex. Your trial ends on November 20, 2026."));
        underTest.sync(userId);
        GmailMessage later = copy(EmailFixtures.load("trial-started-14-day.json"), "acme-later", "2026-11-06T08:54:00Z", "Alex", "Alex");
        GMAIL.deliver(later);
        GMAIL.historyAdds(later.id());

        // when
        underTest.sync(userId);

        // then
        Subscription trial = subscription("acme-family-tree");
        assertThat(trial.getTrialEndsOn()).isEqualTo(LocalDate.of(2026, 11, 20));
        assertThat(trial.isTrialEndEstimated()).isFalse();
    }

    @Test
    void sync_shouldNotCreateTrial_fromUnconfirmedReminderAlone() {
        // given
        GMAIL.mailbox(EmailFixtures.load("trial-ends-date.json"), EmailFixtures.load("trial-offer-14-day.json"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).isEmpty();
    }

    @Test
    void sync_shouldNotTrackUnknownMerchantTrialOffer() {
        // given
        GMAIL.mailbox(EmailFixtures.load("unknown-trial-offer.json"), EmailFixtures.load("unknown-trial-try-free.json"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).isEmpty();
    }

    @Test
    void confirm_shouldClearReviewOfUnknownMerchantTrial() {
        // given
        GMAIL.mailbox(EmailFixtures.load("unknown-trial-started.json"));
        underTest.sync(userId);

        // when / then
        webTestClient.post().uri(API + "/subscriptions/" + subscription("acme-notes").getId() + "/confirm")
                .header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.needsReview").isEqualTo(false)
                .jsonPath("$.status").isEqualTo("TRIAL");
    }

    @Test
    void sync_shouldNotRecreateHiddenTrial_fromLaterTrialEmail() {
        // given
        GmailMessage started = EmailFixtures.load("unknown-trial-started.json");
        GMAIL.mailbox(started);
        underTest.sync(userId);
        webTestClient.post().uri(API + "/subscriptions/" + subscription("acme-notes").getId() + "/hide")
                .header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk();
        GmailMessage again = copy(started, "19d0trial000again", "2026-11-20T09:00:00Z", "December 4, 2026", "December 20, 2026");
        GMAIL.deliver(again);
        GMAIL.historyAdds(again.id());

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).singleElement().satisfies(trial -> assertThat(trial.isHidden()).isTrue());
    }

    @Test
    void sync_shouldConvertUnknownMerchantTrial_intoSameSubscription_onFirstInvoice() {
        // given
        GMAIL.mailbox(EmailFixtures.load("unknown-trial-started.json"));
        underTest.sync(userId);
        GmailMessage invoice = EmailFixtures.load("unknown-trial-invoice.json");
        GMAIL.deliver(invoice);
        GMAIL.historyAdds(invoice.id());

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).hasSize(1);
        Subscription converted = subscription("acme-notes");
        assertThat(converted.getStatus()).isEqualTo(com.mirkamolcode.model.SubscriptionStatus.ACTIVE);
        assertThat(converted.getPrice()).isEqualByComparingTo("8.00");
        assertThat(converted.isNeedsReview()).isFalse();
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(converted.getId())).hasSize(1);
    }

    @Test
    void sync_shouldNotTrackAppleInvoice_whenEveryLineItemIsOneTimePurchase() {
        // given
        GMAIL.mailbox(EmailFixtures.load("apple-one-time-purchase.json"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).isEmpty();
        assertThat(countRows("payment_history")).isZero();
    }

    @Test
    void sync_shouldRecordOnePayment_whenSameInvoiceArrivesInTwoEmails() {
        // given
        GmailMessage original = EmailFixtures.load("apple-telegram-invoice.json");
        GmailMessage resent = new GmailMessage("apple-resent", "apple-resent", original.receivedAt().plus(Duration.ofHours(2)),
                original.from(), original.subject(), original.htmlBody(), original.textBody(), List.of(), original.headers());
        GMAIL.mailbox(original, resent);

        // when
        underTest.sync(userId);

        // then
        Subscription telegram = subscription("telegram-messenger");
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(telegram.getId())).hasSize(1);
        assertThat(telegram.isNeedsReview()).isFalse();
        assertThat(countRows("billing_emails")).isEqualTo(2);
    }

    @Test
    void sync_shouldNotTrackUnknownSender_afterSingleInvoice() {
        // given
        GMAIL.mailbox(acmeInvoice("000000000101", "2026-08-12T05:00:00Z", "K0000000009", "7.50"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).isEmpty();
        assertThat(countRows("payment_history")).isZero();
    }

    @Test
    void sync_shouldCreateSubscriptionNeedingReview_whenSecondSimilarInvoiceArrivesAboutAMonthLater() {
        // given
        GMAIL.mailbox(acmeInvoice("000000000102", "2026-09-12T05:00:00Z", "K0000000009", "8.10"),
                acmeInvoice("000000000101", "2026-08-12T05:00:00Z", "K0000000009", "7.50"));

        // when
        underTest.sync(userId);

        // then
        Subscription acme = subscriptionsOfUser().stream().filter(subscription -> subscription.getName().equals("Acme Hosting"))
                .findFirst().orElseThrow();
        assertThat(acme.getFrequency()).isEqualTo(BillingFrequency.MONTHLY);
        assertThat(acme.getPrice()).isEqualByComparingTo("8.10");
        assertThat(acme.isNeedsReview()).isTrue();
        assertThat(acme.getReviewReason()).isEqualTo(ReviewReason.SIMILAR_INVOICES);
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(acme.getId()))
                .extracting(payment -> payment.getOriginalAmount().stripTrailingZeros().toPlainString())
                .containsExactly("8.1", "7.5");
    }

    @Test
    void sync_shouldNotCreateSubscription_whenInvoicesBelongToDifferentCustomers() {
        // given
        GMAIL.mailbox(acmeInvoice("000000000101", "2026-08-12T05:00:00Z", "K0000000009", "7.50"),
                acmeInvoice("000000000102", "2026-09-12T05:00:00Z", "K0000000777", "7.50"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).isEmpty();
    }

    @Test
    void sync_shouldNotCreateSubscription_whenInvoicesAreNotAboutOneCycleApart() {
        // given
        GMAIL.mailbox(acmeInvoice("000000000101", "2026-08-12T05:00:00Z", "K0000000009", "7.50"),
                acmeInvoice("000000000102", "2026-08-20T05:00:00Z", "K0000000009", "7.50"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).isEmpty();
    }

    @Test
    void sync_shouldRaiseConfidence_butStayInNeedsReview_whenThirdSimilarInvoiceArrives() {
        // given
        GMAIL.mailbox(acmeInvoice("000000000101", "2026-08-12T05:00:00Z", "K0000000009", "7.50"),
                acmeInvoice("000000000102", "2026-09-12T05:00:00Z", "K0000000009", "8.10"),
                acmeInvoice("000000000103", "2026-10-12T05:00:00Z", "K0000000009", "7.90"));

        // when
        underTest.sync(userId);

        // then
        Subscription acme = subscriptionsOfUser().getFirst();
        assertThat(acme.isNeedsReview()).isTrue();
        assertThat(acme.getReviewReason()).isEqualTo(ReviewReason.SIMILAR_INVOICES_REPEATED);
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(acme.getId())).hasSize(3);
    }

    @Test
    void sync_shouldKeepDismissedSimilarInvoicesHidden_andNotCreateThemAgain() {
        // given
        GMAIL.mailbox(acmeInvoice("000000000101", "2026-08-12T05:00:00Z", "K0000000009", "7.50"),
                acmeInvoice("000000000102", "2026-09-12T05:00:00Z", "K0000000009", "8.10"));
        underTest.sync(userId);
        Long acmeId = subscriptionsOfUser().getFirst().getId();
        webTestClient.post().uri(API + "/subscriptions/" + acmeId + "/hide").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().is2xxSuccessful();
        GmailMessage october = acmeInvoice("000000000103", "2026-10-12T05:00:00Z", "K0000000009", "7.90");
        GMAIL.historyAdds(october.id());
        GMAIL.deliver(october);

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).singleElement().satisfies(acme -> {
            assertThat(acme.getId()).isEqualTo(acmeId);
            assertThat(acme.isHidden()).isTrue();
        });
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(acmeId)).hasSize(3);
    }

    @Test
    void sync_shouldKeepTwoCustomerAccountsAtSameProviderAsSeparateSubscriptions() {
        // given
        GMAIL.mailbox(acmeInvoice("000000000101", "2026-08-12T05:00:00Z", "K0000000009", "7.50"),
                acmeInvoice("000000000201", "2026-08-15T05:00:00Z", "K0000000777", "20.00"),
                acmeInvoice("000000000102", "2026-09-12T05:00:00Z", "K0000000009", "8.10"),
                acmeInvoice("000000000202", "2026-09-15T05:00:00Z", "K0000000777", "21.00"),
                acmeInvoice("000000000103", "2026-10-12T05:00:00Z", "K0000000009", "7.90"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).hasSize(2).allSatisfy(acme -> assertThat(acme.getName()).isEqualTo("Acme Hosting"));
        assertThat(subscriptionsOfUser()).extracting(Subscription::getCustomerReference)
                .containsExactlyInAnyOrder("K0000000009", "K0000000777");
        Subscription first = subscriptionOfCustomer("K0000000009");
        Subscription second = subscriptionOfCustomer("K0000000777");
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(first.getId()))
                .extracting(payment -> payment.getOriginalAmount().stripTrailingZeros().toPlainString())
                .containsExactly("7.9", "8.1", "7.5");
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(second.getId()))
                .extracting(payment -> payment.getOriginalAmount().stripTrailingZeros().toPlainString())
                .containsExactly("21", "20");
    }

    @Test
    void sync_shouldKeepTwoHetznerAccountsAsSeparateSubscriptions() {
        // given
        GmailMessage firstAccount = EmailFixtures.load("hetzner-invoice.json");
        GmailMessage secondAccount = new GmailMessage("hetzner-second", "hetzner-second", firstAccount.receivedAt(), firstAccount.from(),
                "Hetzner Online GmbH - Invoice 000000000002 (K0000000002)", firstAccount.htmlBody().replace("10.09", "4.51"),
                firstAccount.textBody(), List.of(), firstAccount.headers());
        GMAIL.mailbox(firstAccount, secondAccount);

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).extracting(Subscription::getMerchantKey).containsExactly("hetzner", "hetzner");
        assertThat(subscriptionOfCustomer("K0000000001").getPrice()).isEqualByComparingTo("10.09");
        assertThat(subscriptionOfCustomer("K0000000002").getPrice()).isEqualByComparingTo("4.51");
    }

    @Test
    void sync_shouldNotGuessAccount_whenInvoiceWithoutCustomerIdCouldBelongToSeveral() {
        // given
        GmailMessage firstAccount = EmailFixtures.load("hetzner-invoice.json");
        GmailMessage secondAccount = new GmailMessage("hetzner-second", "hetzner-second", firstAccount.receivedAt(), firstAccount.from(),
                "Hetzner Online GmbH - Invoice 000000000002 (K0000000002)", firstAccount.htmlBody().replace("10.09", "4.51"),
                firstAccount.textBody(), List.of(), firstAccount.headers());
        GmailMessage withoutCustomer = new GmailMessage("hetzner-no-customer", "hetzner-no-customer",
                Instant.parse("2026-11-12T05:08:00Z"), firstAccount.from(), "Hetzner Online GmbH - Invoice 000000000003",
                firstAccount.htmlBody().replace("10.09", "6.00"), firstAccount.textBody(), List.of(), firstAccount.headers());
        GMAIL.mailbox(firstAccount, secondAccount);
        underTest.sync(userId);
        GMAIL.historyAdds(withoutCustomer.id());
        GMAIL.deliver(withoutCustomer);

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).hasSize(2);
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscriptionOfCustomer("K0000000001").getId())).hasSize(1);
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscriptionOfCustomer("K0000000002").getId())).hasSize(1);
        assertThat(jdbc.queryForObject("select subscription_id from billing_emails where gmail_message_id = ?", Long.class,
                withoutCustomer.id())).isNull();
    }

    @Test
    void awaitingAccount_shouldKeepInvoiceWithoutCustomerIdForReview_andLetUserAssignIt() {
        // given
        GmailMessage firstAccount = EmailFixtures.load("hetzner-invoice.json");
        GmailMessage secondAccount = new GmailMessage("hetzner-second", "hetzner-second", firstAccount.receivedAt(), firstAccount.from(),
                "Hetzner Online GmbH - Invoice 000000000002 (K0000000002)", firstAccount.htmlBody().replace("10.09", "4.51"),
                firstAccount.textBody(), List.of(), firstAccount.headers());
        GmailMessage withoutCustomer = new GmailMessage("hetzner-no-customer", "hetzner-no-customer",
                Instant.parse("2026-11-12T05:08:00Z"), firstAccount.from(), "Hetzner Online GmbH - Invoice 000000000003",
                firstAccount.htmlBody().replace("10.09", "6.00"), firstAccount.textBody(), List.of(), firstAccount.headers());
        GMAIL.mailbox(withoutCustomer, secondAccount, firstAccount);
        underTest.sync(userId);
        Long firstId = subscriptionOfCustomer("K0000000001").getId();
        Long emailId = jdbc.queryForObject("select id from billing_emails where gmail_message_id = ?", Long.class, withoutCustomer.id());

        // when / then
        webTestClient.get().uri(API + "/emails/awaiting-account").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.length()").isEqualTo(1)
                .jsonPath("$[0].emailId").isEqualTo(emailId.intValue())
                .jsonPath("$[0].amount").isEqualTo(6.0)
                .jsonPath("$[0].currency").isEqualTo("USD")
                .jsonPath("$[0].accounts.length()").isEqualTo(2)
                .jsonPath("$[0].accounts[*].customerReference").value(references ->
                        assertThat((List<Object>) references).containsExactlyInAnyOrder("K0000000001", "K0000000002"));
        webTestClient.post().uri(API + "/emails/" + emailId + "/account").header("Authorization", bearer(tokens))
                .bodyValue(java.util.Map.of("subscriptionId", firstId)).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.id").isEqualTo(firstId.intValue());
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(firstId))
                .extracting(payment -> payment.getOriginalAmount().stripTrailingZeros().toPlainString())
                .containsExactly("6", "10.09");
        webTestClient.get().uri(API + "/emails/awaiting-account").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(0);
    }

    @Test
    void assignAccount_shouldRejectSubscriptionOfAnotherMerchant() {
        // given
        GmailMessage firstAccount = EmailFixtures.load("hetzner-invoice.json");
        GmailMessage secondAccount = new GmailMessage("hetzner-second", "hetzner-second", firstAccount.receivedAt(), firstAccount.from(),
                "Hetzner Online GmbH - Invoice 000000000002 (K0000000002)", firstAccount.htmlBody(), firstAccount.textBody(), List.of(),
                firstAccount.headers());
        GmailMessage withoutCustomer = new GmailMessage("hetzner-no-customer", "hetzner-no-customer",
                Instant.parse("2026-11-12T05:08:00Z"), firstAccount.from(), "Hetzner Online GmbH - Invoice 000000000003",
                firstAccount.htmlBody(), firstAccount.textBody(), List.of(), firstAccount.headers());
        GMAIL.mailbox(withoutCustomer, secondAccount, firstAccount, NETFLIX_OCT);
        underTest.sync(userId);
        Long emailId = jdbc.queryForObject("select id from billing_emails where gmail_message_id = ?", Long.class, withoutCustomer.id());

        // when / then
        webTestClient.post().uri(API + "/emails/" + emailId + "/account").header("Authorization", bearer(tokens))
                .bodyValue(java.util.Map.of("subscriptionId", subscription("netflix").getId())).exchange()
                .expectStatus().isEqualTo(409);
    }

    @Test
    void sync_shouldAttachInvoiceWithoutCustomerId_whenOnlyOneAccountExists() {
        // given
        GmailMessage invoice = EmailFixtures.load("hetzner-invoice.json");
        GmailMessage withoutCustomer = new GmailMessage("hetzner-no-customer", "hetzner-no-customer",
                Instant.parse("2026-11-12T05:08:00Z"), invoice.from(), "Hetzner Online GmbH - Invoice 000000000003",
                invoice.htmlBody().replace("10.09", "6.00"), invoice.textBody(), List.of(), invoice.headers());
        GMAIL.mailbox(withoutCustomer, invoice);

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).singleElement().satisfies(hetzner -> {
            assertThat(hetzner.getCustomerReference()).isEqualTo("K0000000001");
            assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(hetzner.getId())).hasSize(2);
        });
    }

    @Test
    void confirm_shouldClearSimilarInvoicesReview_andKeepItClearedWhenMoreInvoicesArrive() {
        // given
        GMAIL.mailbox(acmeInvoice("000000000102", "2026-09-12T05:00:00Z", "K0000000009", "8.10"),
                acmeInvoice("000000000101", "2026-08-12T05:00:00Z", "K0000000009", "7.50"));
        underTest.sync(userId);
        Long acmeId = subscriptionsOfUser().getFirst().getId();

        // when
        webTestClient.post().uri(API + "/subscriptions/" + acmeId + "/confirm").header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.needsReview").isEqualTo(false)
                .jsonPath("$.reviewReason").isEmpty();
        GmailMessage october = acmeInvoice("000000000103", "2026-10-12T05:00:00Z", "K0000000009", "7.90");
        GMAIL.historyAdds(october.id());
        GMAIL.deliver(october);
        underTest.sync(userId);

        // then
        Subscription acme = subscriptionRepository.findById(acmeId).orElseThrow();
        assertThat(acme.getReviewReason()).isNull();
    }

    @Test
    void confirm_shouldBeRejected_whenSubscriptionDoesNotNeedReviewForSimilarInvoices() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        underTest.sync(userId);

        // when / then
        webTestClient.post().uri(API + "/subscriptions/" + subscription("netflix").getId() + "/confirm")
                .header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isEqualTo(409);
    }

    @Test
    void emails_shouldListMultiItemAppleInvoice_underEverySubscriptionItPaidFor() {
        // given
        GMAIL.mailbox(EmailFixtures.load("apple-multi-item-invoice.json"));
        underTest.sync(userId);

        // when / then
        for (String merchantKey : List.of("telegram-messenger", "icloud"))
            webTestClient.get().uri(API + "/subscriptions/" + subscription(merchantKey).getId() + "/emails")
                    .header("Authorization", bearer(tokens)).exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.length()").isEqualTo(1)
                    .jsonPath("$[0].subject").isEqualTo("Your invoice from Apple.");
    }

    @Test
    void sync_shouldKeepStoredCard_whenNewerReceiptDoesNotMentionIt() {
        // given
        GmailMessage december = EmailFixtures.load("apple-telegram-invoice.json");
        GmailMessage january = new GmailMessage("apple-january", "apple-january", december.receivedAt().plus(Duration.ofDays(31)),
                december.from(), december.subject(), december.htmlBody()
                        .replace("6 December 2025", "6 January 2026")
                        .replace("Renews 7 January 2026", "Renews 7 February 2026")
                        .replace("MT0000TEST", "MT0000TES2")
                        .replace("<b>Visa &bull;&bull;&bull;&bull; 4242</b>", "<b>Apple Account balance</b>"),
                null, List.of(), december.headers());
        GMAIL.mailbox(january, december);

        // when
        underTest.sync(userId);

        // then
        Subscription telegram = subscription("telegram-messenger");
        assertThat(telegram.getLastPaymentDate()).isEqualTo(LocalDate.of(2026, 1, 6));
        assertThat(telegram.getCardBrand()).isEqualTo("Visa");
        assertThat(telegram.getCardLast4()).isEqualTo("4242");
    }

    @Test
    void sync_shouldRecordBothPayments_whenSameNumberFollowsInvoiceOneCycleApart() {
        // given
        GmailMessage october = EmailFixtures.load("hetzner-invoice.json");
        GmailMessage november = new GmailMessage("hetzner-november", "hetzner-november", october.receivedAt().plus(Duration.ofDays(31)),
                october.from(), october.subject(), october.htmlBody().replace("10.09", "11.20"), october.textBody(), List.of(),
                october.headers());
        GMAIL.mailbox(november, october);

        // when
        underTest.sync(userId);

        // then
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscription("hetzner").getId()))
                .extracting(payment -> payment.getOriginalAmount().stripTrailingZeros().toPlainString())
                .containsExactly("11.2", "10.09");
    }

    @Test
    void sync_shouldRecordOnePayment_whenSameInvoiceIsResentNextDay() {
        // given
        GmailMessage original = EmailFixtures.load("hetzner-invoice.json");
        GmailMessage resent = new GmailMessage("hetzner-resent", "hetzner-resent", original.receivedAt().plus(Duration.ofDays(1)),
                original.from(), original.subject(), original.htmlBody(), original.textBody(), List.of(), original.headers());
        GMAIL.mailbox(resent, original);

        // when
        underTest.sync(userId);

        // then
        assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(subscription("hetzner").getId())).hasSize(1);
    }

    @Test
    void sync_shouldTrackRepeatInvoices_whenUnknownSenderRepeatsSameNumberAfterInvoice() {
        // given
        GMAIL.mailbox(acmeInvoice("778899", "2026-09-12T05:00:00Z", "K0000000009", "8.10"),
                acmeInvoice("778899", "2026-08-12T05:00:00Z", "K0000000009", "7.50"));

        // when
        underTest.sync(userId);

        // then
        assertThat(subscriptionsOfUser()).singleElement().satisfies(acme ->
                assertThat(paymentHistoryRepository.findBySubscriptionIdOrderByPaymentDateDesc(acme.getId())).hasSize(2));
    }

    @Test
    void get_shouldExposePlanBillingPlatformAndCard_forAppleBilledSubscription() {
        // given
        GMAIL.mailbox(EmailFixtures.load("apple-telegram-invoice.json"));
        underTest.sync(userId);

        // when / then
        webTestClient.get().uri(API + "/subscriptions/" + subscription("telegram-messenger").getId())
                .header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.name").isEqualTo("Telegram Messenger")
                .jsonPath("$.planName").isEqualTo("Telegram Premium")
                .jsonPath("$.billingPlatform").isEqualTo("APPLE")
                .jsonPath("$.paymentMethod.type").isEqualTo("CARD")
                .jsonPath("$.paymentMethod.cardBrand").isEqualTo("Visa")
                .jsonPath("$.paymentMethod.cardLast4").isEqualTo("4242");
    }

    @Test
    void get_shouldExposeMerchantLogoDomain_forDetectedSubscription() {
        // given
        GMAIL.mailbox(NETFLIX_OCT);
        underTest.sync(userId);

        // when / then
        webTestClient.get().uri(API + "/subscriptions/" + subscription("netflix").getId()).header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.merchantKey").isEqualTo("netflix")
                .jsonPath("$.logoDomain").isEqualTo("netflix.com");
    }

    private void withoutAnyExchangeRate() {
        exchangeRateRepository.deleteAll();
        cacheManager.getCache("exchange-rates").clear();
    }

    private void deleteSubscription(Long id) {
        webTestClient.delete().uri(API + "/subscriptions/" + id).header("Authorization", bearer(tokens)).exchange()
                .expectStatus().isNoContent();
    }

    private static GmailMessage receiptFromNetflix(String id, Instant receivedAt) {
        return new GmailMessage(id, id, receivedAt, NETFLIX_OCT.from(), NETFLIX_OCT.subject(), NETFLIX_OCT.htmlBody(), null);
    }

    private static GmailMessage acmeInvoice(String invoiceNumber, String receivedAt, String customer, String amount) {
        String id = "acme-" + invoiceNumber + "-" + receivedAt.substring(0, 10);
        return EmailFixtures.authenticated(new GmailMessage(id, id, Instant.parse(receivedAt),
                "Acme Hosting <billing@acmehost.example>", "Invoice " + invoiceNumber + " (" + customer + ")", null,
                "Please find your invoice attached. Amount: $ " + amount));
    }

    private Subscription subscriptionOfCustomer(String customerReference) {
        return subscriptionsOfUser().stream()
                .filter(subscription -> customerReference.equals(subscription.getCustomerReference()))
                .findFirst().orElseThrow();
    }

    private List<Subscription> subscriptionsOfUser() {
        return subscriptionRepository.findAll().stream()
                .filter(subscription -> subscription.getUser().getId().equals(userId))
                .toList();
    }

    private Subscription subscription(String merchantKey) {
        return subscriptionRepository.findByUserIdAndMerchantKeyAndIsDeletedFalse(userId, merchantKey).orElseThrow();
    }

    private List<String> columnsOf(String table) {
        return jdbc.queryForList("select column_name from information_schema.columns where table_name = ?", String.class, table);
    }

    private static GmailMessage netflixTrial(String body) {
        return new GmailMessage("netflix-trial", "netflix-trial", Instant.parse("2026-11-04T09:00:00Z"),
                "Netflix <info@account.netflix.com>", "Your free trial has started", null, body);
    }

    private static GmailMessage appleSubscriptionConfirmation(String id, String from) {
        return new GmailMessage(id, id, Instant.parse("2026-11-05T10:00:00Z"), from, "Your Subscription Confirmation", null,
                "You have subscribed to Apple TV+. Thanks for your payment. Amount charged: $9.99 per month.");
    }

    private int countRows(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    private static GmailMessage copy(GmailMessage source, String id, String receivedAt, String from, String to) {
        return new GmailMessage(id, id, Instant.parse(receivedAt), source.from(), source.subject(),
                source.htmlBody() == null ? null : source.htmlBody().replace(from, to),
                source.textBody() == null ? null : source.textBody().replace(from, to),
                source.attachments());
    }
}
