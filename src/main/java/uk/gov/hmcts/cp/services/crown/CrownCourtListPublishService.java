package uk.gov.hmcts.cp.services.crown;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import uk.gov.hmcts.cp.models.CourtCentreData;
import uk.gov.hmcts.cp.openapi.model.CourtListPublishRequest;
import uk.gov.hmcts.cp.openapi.model.CourtListPublishResponse;
import uk.gov.hmcts.cp.services.CourtListStatusUpdater;
import uk.gov.hmcts.cp.services.ReferenceDataService;

import static uk.gov.hmcts.cp.config.AppConstant.ALERT_PATTERN;

/**
 * Publishes a Crown Court list to CaTH: FINAL and DRAFT as the PDDA daily list, FIRM as the firm list, WARN as the
 * advance (warned) list, and ONLINE_PUBLIC as the online public list ({@code MAGISTRATES_PUBLIC_LIST}). Called by
 * {@code CourtListPublishController.publishCourtList} for {@code POST /api/court-list-publish/publish} requests with
 * one of the PDDA types, or with ONLINE_PUBLIC for a Crown Court.
 *
 * <p>Checks the request (list type, dates per {@link CrownPublishRequest}, and that the court centre is a Crown Court
 * with a numeric court id in reference data), records the publish as REQUESTED and queues the task that publishes it.
 * The request's {@code sendNotificationToParties} (missing means false) is recorded on the status row and in the
 * task's job data; this service does not send anything to the parties.
 * Every refusal, including a publish of the same list already in progress, is a 400.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CrownCourtListPublishService {

    private static final String CROWN_COURT_OU_LEVEL_1_CODE = "C";

    private final CrownListStatusService statusService;
    private final CourtListStatusUpdater statusUpdater;
    private final CrownListTaskTrigger taskTrigger;
    private final ReferenceDataService referenceDataService;

    /**
     * Records the publish as REQUESTED and queues the crown list publish task.
     *
     * @param request the publish request; the caller has checked it is present
     * @param userId  the caller's CJSCPPUID
     * @return the publish status row
     */
    public CourtListPublishResponse publish(final CourtListPublishRequest request, final String userId) {
        final CrownListType listType = listType(request);
        final String courtCentreId = requireCourtCentreId(request);
        final CourtCentreData courtCentre = referenceDataService.getCourtCenterDataByCourtCentreId(courtCentreId, userId)
                .orElseThrow(() -> badRequest("Court centre " + courtCentreId + " was not found in reference data"));
        return publish(request, userId, listType, courtCentre);
    }

    /**
     * As {@link #publish(CourtListPublishRequest, String)}, with the court centre's reference data the caller has
     * already fetched (the controller fetches it to tell a Crown Court's ONLINE_PUBLIC list from a magistrates' one).
     */
    public CourtListPublishResponse publish(final CourtListPublishRequest request, final String userId,
                                            final CourtCentreData courtCentre) {
        final CrownListType listType = listType(request);
        requireCourtCentreId(request);
        return publish(request, userId, listType, courtCentre);
    }

    private CourtListPublishResponse publish(final CourtListPublishRequest request, final String userId,
                                             final CrownListType listType, final CourtCentreData courtCentre) {
        checkCrownCourt(request.getCourtCentreId().toString(), courtCentre);
        final boolean sendNotificationToParties = Boolean.TRUE.equals(request.getSendNotificationToParties());

        final CourtListPublishResponse response;
        try {
            response = statusService.requestPublish(request.getCourtCentreId(), request.getCourtListType(), request.getStartDate(),
                    sendNotificationToParties);
        } catch (CrownPublishInProgressException e) {
            throw badRequest(e.getMessage());
        }

        final CrownPublishRequest publish = new CrownPublishRequest(response.getCourtListId(), request.getCourtCentreId(),
                listType, request.getStartDate(), request.getEndDate(), userId,
                courtCentre.getCourtIdNumeric(), courtCentre.getPhone(), sendNotificationToParties);
        try {
            taskTrigger.queue(publish);
        } catch (Exception e) {
            // the status row is already saved: record the failure, so it does not stay REQUESTED with no task
            log.error("Error {} queuing crown list publish, {}, courtListId={}", ALERT_PATTERN, publish.describe(),
                    response.getCourtListId(), e);
            statusUpdater.markPublishFailed(response.getCourtListId(), e);
            // no task will make the PDF either (only a row that has a file status, e.g. ONLINE_PUBLIC, records it)
            statusUpdater.markFileFailedIfTracked(response.getCourtListId(), e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Failed to queue the crown list publish", e);
        }
        log.info("Crown list publish requested, {}, courtListId={}, sendNotificationToParties={}", publish.describe(),
                response.getCourtListId(), sendNotificationToParties);
        return response;
    }

    /** The crown list type, with its dates checked. */
    private static CrownListType listType(final CourtListPublishRequest request) {
        final CrownListType listType = CrownListType.from(request.getCourtListType())
                .orElseThrow(() -> badRequest("courtListType " + request.getCourtListType()
                        + " cannot be published as a crown list; use FINAL, DRAFT, FIRM, WARN or ONLINE_PUBLIC"));
        try {
            CrownPublishRequest.validateDates(listType, request.getStartDate(), request.getEndDate());
        } catch (IllegalArgumentException e) {
            throw badRequest(e.getMessage());
        }
        return listType;
    }

    private static String requireCourtCentreId(final CourtListPublishRequest request) {
        if (request.getCourtCentreId() == null) {
            throw badRequest("courtCentreId is required");
        }
        return request.getCourtCentreId().toString();
    }

    /** The court centre must be a Crown Court with the numeric court id CaTH files lists under. */
    private static void checkCrownCourt(final String courtCentreId, final CourtCentreData courtCentre) {
        if (!CROWN_COURT_OU_LEVEL_1_CODE.equalsIgnoreCase(courtCentre.getOucodeL1Code())) {
            throw badRequest("Court centre " + courtCentreId + " is not a Crown Court");
        }
        if (courtCentre.getCourtIdNumeric() == null || courtCentre.getCourtIdNumeric().isBlank()) {
            throw badRequest("Court centre " + courtCentreId + " has no numeric court id in reference data");
        }
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
