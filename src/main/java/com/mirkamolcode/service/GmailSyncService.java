package com.mirkamolcode.service;

import com.mirkamolcode.detection.BillingEmailAnalyzer;
import com.mirkamolcode.detection.DetectionProperties;
import com.mirkamolcode.detection.GmailQuery;
import com.mirkamolcode.dto.response.GmailSyncStatusResponse;
import com.mirkamolcode.entity.GmailConnection;
import com.mirkamolcode.event.GmailSyncRequestedEvent;
import com.mirkamolcode.exception.ExchangeRatesUnavailableException;
import com.mirkamolcode.exception.GmailDisconnectedException;
import com.mirkamolcode.exception.SyncAlreadyRunningException;
import com.mirkamolcode.exception.SyncClaimLostException;
import com.mirkamolcode.integration.gmail.GmailClient;
import com.mirkamolcode.integration.gmail.GmailHistoryExpiredException;
import com.mirkamolcode.integration.gmail.GmailMessage;
import com.mirkamolcode.integration.gmail.GmailNotFoundException;
import com.mirkamolcode.integration.gmail.GmailScopeMissingException;
import com.mirkamolcode.model.SyncError;
import com.mirkamolcode.model.SyncState;
import com.mirkamolcode.repository.BillingEmailRepository;
import com.mirkamolcode.repository.GmailConnectionRepository;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GmailSyncService {
    private static final Duration FALLBACK_OVERLAP = Duration.ofDays(1);
    private static final Logger log = LoggerFactory.getLogger(GmailSyncService.class);

    private final GmailConnectionRepository connections;
    private final BillingEmailRepository billingEmails;
    private final GmailSyncStateStore syncState;
    private final FailedGmailMessageTracker failedMessages;
    private final BillingEmailRecorder recorder;
    private final BillingEmailAnalyzer analyzer;
    private final GmailClient gmail;
    private final GmailAccessor gmailAccessor;
    private final GmailQuery query;
    private final CurrentUserService currentUser;
    private final ApplicationEventPublisher events;
    private final int rulesVersion;
    private final Clock clock;

    public GmailSyncService(GmailConnectionRepository connections,
                            BillingEmailRepository billingEmails,
                            GmailSyncStateStore syncState,
                            FailedGmailMessageTracker failedMessages,
                            BillingEmailRecorder recorder,
                            BillingEmailAnalyzer analyzer,
                            GmailClient gmail,
                            GmailAccessor gmailAccessor,
                            GmailQuery query,
                            CurrentUserService currentUser,
                            ApplicationEventPublisher events,
                            DetectionProperties detection,
                            Clock clock) {
        this.connections = connections;
        this.billingEmails = billingEmails;
        this.syncState = syncState;
        this.failedMessages = failedMessages;
        this.recorder = recorder;
        this.analyzer = analyzer;
        this.gmail = gmail;
        this.gmailAccessor = gmailAccessor;
        this.query = query;
        this.currentUser = currentUser;
        this.events = events;
        this.rulesVersion = detection.rulesVersion();
        this.clock = clock;
    }

    @Transactional
    public GmailSyncStatusResponse requestSync() {
        Long userId = currentUser.requiredUser().getId();
        GmailConnection connection = connections.findByUserId(userId)
                .filter(GmailConnection::isConnected)
                .orElseThrow(() -> new GmailDisconnectedException("Connect your Gmail account before syncing"));
        SyncClaim claim = syncState.claim(userId).orElseThrow(SyncAlreadyRunningException::new);
        events.publishEvent(new GmailSyncRequestedEvent(userId, claim.claimedAt()));
        return new GmailSyncStatusResponse(SyncState.RUNNING, 0, 0, connection.getLastSyncedAt(), null);
    }

    @Transactional(readOnly = true)
    public GmailSyncStatusResponse findStatus() {
        return connections.findByUserId(currentUser.requiredUser().getId())
                .map(GmailSyncService::mapToGmailSyncStatusResponse)
                .orElseThrow(() -> new GmailDisconnectedException("Gmail is not connected"));
    }

    public boolean sync(Long userId) {
        return syncState.claim(userId)
                .map(claim -> {
                    runClaimed(claim);
                    return true;
                })
                .orElse(false);
    }

    public void runClaimed(SyncClaim claim) {
        Long userId = claim.userId();
        try {
            GmailConnection connection = connections.findByUserId(userId).orElseThrow();
            String latestHistoryId = gmailAccessor.callWithFreshToken(userId, gmail::fetchCurrentHistoryId);
            CandidateScan scan = findCandidateIds(userId, connection);
            syncState.recordTotal(claim, scan.ids().size());
            int failures = scan.failures() + recordAll(claim, scan);
            requireStillConnected(userId);
            syncState.complete(claim, latestHistoryId, failures == 0 ? null : SyncError.SOME_EMAILS_FAILED, rulesVersion);
        } catch (SyncClaimLostException e) {
            log.warn("Gmail sync for user {} stopped: a newer run took over", userId);
        } catch (GmailDisconnectedException e) {
            log.info("Gmail sync for user {} stopped: reconnect required", userId);
            syncState.fail(claim, SyncError.RECONNECT_REQUIRED);
        } catch (GmailScopeMissingException e) {
            log.info("Gmail sync for user {} stopped: Gmail read access was not granted", userId);
            gmailAccessor.markDisconnected(userId);
            syncState.fail(claim, SyncError.RECONNECT_REQUIRED);
        } catch (RuntimeException e) {
            log.error("Gmail sync for user {} failed", userId, e);
            syncState.fail(claim, SyncError.SYNC_FAILED);
        }
    }

    private CandidateScan findCandidateIds(Long userId, GmailConnection connection) {
        List<String> retries = failedMessages.findRetryableIds(userId);
        Set<String> ids = new LinkedHashSet<>(retries);
        Set<String> rechecks = new HashSet<>(findIrrelevantRetries(userId, retries));
        if (connection.getHistoryId() == null) {
            ids.addAll(listMessageIds(userId, query.buildLookbackQuery()));
            return new CandidateScan(List.copyOf(ids), 0, Set.copyOf(rechecks));
        }
        int failures = addNewCandidateIds(userId, connection, ids);
        if (!connection.isScannedWithOlderRulesThan(rulesVersion))
            return new CandidateScan(List.copyOf(ids), failures, Set.copyOf(rechecks));
        ids.addAll(listMessageIds(userId, query.buildLookbackQuery()));
        List<String> lookbackRechecks = billingEmails.findIrrelevantMessageIdsReceivedSince(userId,
                query.calculateLookbackStart(clock.instant()));
        rechecks.addAll(lookbackRechecks);
        ids.addAll(lookbackRechecks);
        log.info("Gmail sync for user {} rescans its look-back window with newer detection rules ({} emails to recheck)",
                userId, rechecks.size());
        return new CandidateScan(List.copyOf(ids), failures, Set.copyOf(rechecks));
    }

    private List<String> findIrrelevantRetries(Long userId, List<String> retries) {
        if (retries.isEmpty())
            return List.of();
        return billingEmails.findIrrelevantMessageIdsIn(userId, retries);
    }

    private void requireStillConnected(Long userId) {
        if (connections.findByUserId(userId).filter(GmailConnection::isConnected).isEmpty())
            throw new GmailDisconnectedException("Gmail was disconnected during the sync");
    }

    private int addNewCandidateIds(Long userId, GmailConnection connection, Set<String> ids) {
        try {
            CandidateScan fromHistory = findNewCandidateIds(userId, connection.getHistoryId());
            ids.addAll(fromHistory.ids());
            return fromHistory.failures();
        } catch (GmailHistoryExpiredException e) {
            log.info("Gmail history for user {} expired; listing mail since last sync", userId);
            Instant since = connection.getLastSyncedAt().minus(FALLBACK_OVERLAP);
            ids.addAll(listMessageIds(userId, query.buildReceivedAfterQuery(since)));
            return 0;
        }
    }

    private List<String> listMessageIds(Long userId, String gmailQuery) {
        return collectAllPages(pageToken -> {
            var page = gmailAccessor.callWithFreshToken(userId, accessToken -> gmail.listMessageIds(accessToken, gmailQuery, pageToken));
            return new Page(page.messageIds(), page.nextPageToken());
        });
    }

    private CandidateScan findNewCandidateIds(Long userId, String startHistoryId) {
        List<String> added = collectAllPages(pageToken -> {
            var page = gmailAccessor.callWithFreshToken(userId, accessToken -> gmail.listHistory(accessToken, startHistoryId, pageToken));
            return new Page(page.addedMessageIds(), page.nextPageToken());
        });
        List<String> candidates = new ArrayList<>();
        int failures = 0;
        for (String id : added) {
            if (billingEmails.existsByUserIdAndGmailMessageId(userId, id))
                continue;
            try {
                GmailMessage headers = gmailAccessor.callWithFreshToken(userId, accessToken -> gmail.getMessageHeaders(accessToken, id));
                if (analyzer.isCandidate(headers))
                    candidates.add(id);
            } catch (GmailDisconnectedException | GmailScopeMissingException e) {
                throw e;
            } catch (GmailNotFoundException e) {
                log.debug("Gmail message {} disappeared before sync", id);
            } catch (RuntimeException e) {
                log.warn("Could not read headers of Gmail message {} for user {}: {}", id, userId, LoggableError.describe(e));
                failedMessages.recordFailure(userId, id, LoggableError.describe(e));
                failures++;
            }
        }
        return new CandidateScan(candidates, failures, Set.of());
    }

    private int recordAll(SyncClaim claim, CandidateScan scan) {
        Long userId = claim.userId();
        int processed = 0;
        int failures = 0;
        for (String id : scan.ids()) {
            if (scan.rechecks().contains(id)) {
                if (!recordOne(userId, id, recorder::recheck))
                    failures++;
            } else if (!billingEmails.existsByUserIdAndGmailMessageId(userId, id) && !recordOne(userId, id, recorder::record))
                failures++;
            syncState.recordProcessed(claim, ++processed);
        }
        return failures;
    }

    private boolean recordOne(Long userId, String id, BiConsumer<Long, GmailMessage> recording) {
        try {
            GmailMessage message = gmailAccessor.callWithFreshToken(userId, accessToken -> gmail.getMessage(accessToken, id));
            recording.accept(userId, message);
            failedMessages.clearFailure(userId, id);
            return true;
        } catch (GmailDisconnectedException | SyncClaimLostException e) {
            throw e;
        } catch (GmailNotFoundException e) {
            log.debug("Gmail message {} disappeared before sync", id);
            failedMessages.clearFailure(userId, id);
            return true;
        } catch (ExchangeRatesUnavailableException e) {
            log.warn("Gmail message {} for user {} waits for an exchange rate: {}", id, userId, e.getMessage());
            failedMessages.recordTransientFailure(userId, id, e.getMessage());
            return false;
        } catch (RuntimeException e) {
            log.warn("Could not record Gmail message {} for user {}: {}", id, userId, LoggableError.describe(e));
            failedMessages.recordFailure(userId, id, LoggableError.describe(e));
            return false;
        }
    }

    private static List<String> collectAllPages(Function<String, Page> fetchPage) {
        List<String> ids = new ArrayList<>();
        String pageToken = null;
        do {
            Page page = fetchPage.apply(pageToken);
            ids.addAll(page.ids());
            pageToken = page.nextPageToken();
        } while (pageToken != null);
        return ids;
    }

    private static GmailSyncStatusResponse mapToGmailSyncStatusResponse(GmailConnection connection) {
        return new GmailSyncStatusResponse(connection.getSyncState(), connection.getSyncProcessed(), connection.getSyncTotal(),
                connection.getLastSyncedAt(), connection.getSyncError());
    }

    private record Page(List<String> ids, String nextPageToken) {
    }

    private record CandidateScan(List<String> ids, int failures, Set<String> rechecks) {
    }
}
