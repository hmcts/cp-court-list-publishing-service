package uk.gov.hmcts.cp.services.crown;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import uk.gov.hmcts.cp.domain.CourtListStatusEntity;
import uk.gov.hmcts.cp.openapi.model.CourtListPublishResponse;
import uk.gov.hmcts.cp.openapi.model.CourtListType;
import uk.gov.hmcts.cp.openapi.model.Status;
import uk.gov.hmcts.cp.repositories.CourtListStatusRepository;
import uk.gov.hmcts.cp.services.CourtListPublishStatusService;
import uk.gov.hmcts.cp.services.CourtListStatusUpdater;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Status rows for crown list publishing, in {@code court_list_publish_status}. Only the publish status is set
 * here: a new row has no file status. {@code CrownListPublishTask} sets the file status when it makes the list's PDF.
 * The exception is a Crown Court's ONLINE_PUBLIC list: the database requires a file status for that type (it is a
 * magistrates' list type too, and V1004/V1005 exempt only the PDDA types), so its row starts with file status
 * REQUESTED, as a magistrates' court's row does.
 *
 * <p>One row stands for one list: court centre, list type and start date. One publish of a list runs at a time:
 * the row is locked while it is checked, and a request while a publish is still {@code REQUESTED} is refused.
 * A publish {@code REQUESTED} for longer than the in-progress timeout ({@code crown.publish.in-progress-timeout},
 * default 15 minutes) is treated as abandoned, so it cannot block the list for good.
 */
@Service
public class CrownListStatusService {

    /** The unique index a concurrent create of the same row violates (V1003). */
    public static final String UNIQUE_INDEX = "ux_court_list_publish_status_non_sjp";

    private final CourtListStatusRepository repository;
    private final CourtListStatusUpdater statusUpdater;
    private final CourtListPublishStatusService courtListPublishStatusService;
    private final Duration inProgressTimeout;

    public CrownListStatusService(CourtListStatusRepository repository,
                                  CourtListStatusUpdater statusUpdater,
                                  CourtListPublishStatusService courtListPublishStatusService,
                                  @Value("${crown.publish.in-progress-timeout:PT15M}") Duration inProgressTimeout) {
        this.repository = repository;
        this.statusUpdater = statusUpdater;
        this.courtListPublishStatusService = courtListPublishStatusService;
        this.inProgressTimeout = inProgressTimeout;
    }

    /**
     * Finds or creates the row for the list, sets its publish status to REQUESTED and records whether the user
     * opted in to the list being sent to the parties (each publish replaces the previous choice). A row that has a
     * file status gets file status REQUESTED again, with the previous PDF's file id, URL and error cleared, so
     * nothing reports the previous publish's PDF as this one's.
     *
     * @throws CrownPublishInProgressException when a publish of the same list is still in progress
     */
    @Transactional
    public CourtListPublishResponse requestPublish(UUID courtCentreId, CourtListType courtListType, LocalDate startDate,
                                                   boolean sendNotificationToParties) {
        UUID courtListId = repository.lockByCourtCentreIdAndPublishDateAndCourtListType(courtCentreId, startDate, courtListType)
                .map(existing -> {
                    if (isInProgress(existing)) {
                        throw inProgress(courtListType, startDate, null);
                    }
                    // the row is locked and managed, so the change is saved with the transaction
                    existing.setSendNotificationToParties(sendNotificationToParties);
                    if (existing.getFileStatus() != null) {
                        // the previous publish's PDF is replaced: until the new one is stored, nothing may point at it
                        existing.setFileStatus(Status.REQUESTED);
                        existing.setFileId(null);
                        existing.setFileUrl(null);
                        existing.setFileErrorMessage(null);
                    }
                    statusUpdater.markPublishRequested(existing.getCourtListId());
                    return existing.getCourtListId();
                })
                .orElseGet(() -> create(courtCentreId, courtListType, startDate, sendNotificationToParties));
        return courtListPublishStatusService.findPublishStatus(courtListId, null, null, null).get(0);
    }

    private UUID create(UUID courtCentreId, CourtListType courtListType, LocalDate startDate,
                        boolean sendNotificationToParties) {
        Status fileStatus = courtListType == CourtListType.ONLINE_PUBLIC ? Status.REQUESTED : null;
        CourtListStatusEntity row = new CourtListStatusEntity(
                UUID.randomUUID(), courtCentreId, Status.REQUESTED, fileStatus, courtListType, Instant.now());
        row.setPublishDate(startDate);
        row.setSendNotificationToParties(sendNotificationToParties);
        try {
            // flushed now, so a concurrent request that created the same row first is caught here
            repository.saveAndFlush(row);
        } catch (DataIntegrityViolationException e) {
            if (isUniqueIndexViolation(e)) {
                throw inProgress(courtListType, startDate, e);
            }
            throw e;
        }
        return row.getCourtListId();
    }

    private boolean isInProgress(CourtListStatusEntity row) {
        return row.getPublishStatus() == Status.REQUESTED
                && row.getLastUpdated() != null
                && row.getLastUpdated().isAfter(Instant.now().minus(inProgressTimeout));
    }

    private static boolean isUniqueIndexViolation(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(UNIQUE_INDEX)) {
                return true;
            }
        }
        return false;
    }

    private static CrownPublishInProgressException inProgress(CourtListType type, LocalDate startDate, Throwable cause) {
        return new CrownPublishInProgressException("A " + type + " list publish starting " + startDate
                + " for this court centre is already in progress", cause);
    }
}
