package uk.gov.hmcts.cp.services.crown;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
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
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CrownListStatusServiceTest {

    private static final UUID COURT_CENTRE_ID = UUID.randomUUID();
    private static final LocalDate MONDAY = LocalDate.of(2026, 6, 8);
    private static final Duration TIMEOUT = Duration.ofMinutes(15);

    @Mock
    private CourtListStatusRepository repository;
    @Mock
    private CourtListStatusUpdater statusUpdater;
    @Mock
    private CourtListPublishStatusService courtListPublishStatusService;

    private CrownListStatusService service;

    @BeforeEach
    void setUp() {
        service = new CrownListStatusService(repository, statusUpdater, courtListPublishStatusService, TIMEOUT);
    }

    @Test
    void createsARowWithPublishRequestedAndNoFileStatus() {
        when(repository.lockByCourtCentreIdAndPublishDateAndCourtListType(COURT_CENTRE_ID, MONDAY, CourtListType.FIRM))
                .thenReturn(Optional.empty());
        CourtListPublishResponse expected = new CourtListPublishResponse();
        when(courtListPublishStatusService.findPublishStatus(any(UUID.class), isNull(), isNull(), isNull()))
                .thenReturn(List.of(expected));

        CourtListPublishResponse response = service.requestPublish(COURT_CENTRE_ID, CourtListType.FIRM, MONDAY, true);

        ArgumentCaptor<CourtListStatusEntity> saved = ArgumentCaptor.forClass(CourtListStatusEntity.class);
        verify(repository).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getPublishStatus()).isEqualTo(Status.REQUESTED);
        assertThat(saved.getValue().getFileStatus()).isNull();
        assertThat(saved.getValue().getPublishDate()).isEqualTo(MONDAY);
        assertThat(saved.getValue().isSendNotificationToParties()).isTrue();
        verify(courtListPublishStatusService).findPublishStatus(saved.getValue().getCourtListId(), null, null, null);
        assertThat(response).isSameAs(expected);
    }

    @Test
    void createsACrownCourtsOnlinePublicRowWithFileStatusRequested() {
        LocalDate day = LocalDate.of(2026, 12, 14);
        when(repository.lockByCourtCentreIdAndPublishDateAndCourtListType(COURT_CENTRE_ID, day, CourtListType.ONLINE_PUBLIC))
                .thenReturn(Optional.empty());
        when(courtListPublishStatusService.findPublishStatus(any(UUID.class), isNull(), isNull(), isNull()))
                .thenReturn(List.of(new CourtListPublishResponse()));

        service.requestPublish(COURT_CENTRE_ID, CourtListType.ONLINE_PUBLIC, day, false);

        ArgumentCaptor<CourtListStatusEntity> saved = ArgumentCaptor.forClass(CourtListStatusEntity.class);
        verify(repository).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getPublishStatus()).isEqualTo(Status.REQUESTED);
        assertThat(saved.getValue().getFileStatus()).isEqualTo(Status.REQUESTED);
    }

    @Test
    void aFinishedPublishIsRequestedAgainOnTheSameRow() {
        CourtListStatusEntity row = row(Status.SUCCESSFUL, Instant.now());
        row.setSendNotificationToParties(true);
        when(repository.lockByCourtCentreIdAndPublishDateAndCourtListType(COURT_CENTRE_ID, MONDAY, CourtListType.FINAL))
                .thenReturn(Optional.of(row));
        when(courtListPublishStatusService.findPublishStatus(row.getCourtListId(), null, null, null))
                .thenReturn(List.of(new CourtListPublishResponse()));

        service.requestPublish(COURT_CENTRE_ID, CourtListType.FINAL, MONDAY, false);

        verify(statusUpdater).markPublishRequested(row.getCourtListId());
        verify(repository, never()).saveAndFlush(any());
        // this publish's choice replaces the previous one
        assertThat(row.isSendNotificationToParties()).isFalse();
    }

    @Test
    void aRepublishDoesNotReportThePreviousPdfAsItsOwn() {
        LocalDate day = LocalDate.of(2026, 12, 14);
        CourtListStatusEntity row = new CourtListStatusEntity(UUID.randomUUID(), COURT_CENTRE_ID, Status.SUCCESSFUL,
                Status.SUCCESSFUL, CourtListType.ONLINE_PUBLIC, Instant.now().minusSeconds(3600));
        row.setFileId(UUID.randomUUID());
        row.setFileUrl("https://blob/previous.pdf");
        row.setFileErrorMessage("an earlier error");
        when(repository.lockByCourtCentreIdAndPublishDateAndCourtListType(COURT_CENTRE_ID, day, CourtListType.ONLINE_PUBLIC))
                .thenReturn(Optional.of(row));
        when(courtListPublishStatusService.findPublishStatus(row.getCourtListId(), null, null, null))
                .thenReturn(List.of(new CourtListPublishResponse()));

        service.requestPublish(COURT_CENTRE_ID, CourtListType.ONLINE_PUBLIC, day, false);

        assertThat(row.getFileStatus()).isEqualTo(Status.REQUESTED);
        assertThat(row.getFileId()).isNull();
        assertThat(row.getFileUrl()).isNull();
        assertThat(row.getFileErrorMessage()).isNull();
        verify(statusUpdater).markPublishRequested(row.getCourtListId());
    }

    @Test
    void aRepublishLeavesARowWithNoFileStatusWithoutOne() {
        CourtListStatusEntity row = row(Status.SUCCESSFUL, Instant.now().minusSeconds(3600));
        when(repository.lockByCourtCentreIdAndPublishDateAndCourtListType(COURT_CENTRE_ID, MONDAY, CourtListType.FINAL))
                .thenReturn(Optional.of(row));
        when(courtListPublishStatusService.findPublishStatus(row.getCourtListId(), null, null, null))
                .thenReturn(List.of(new CourtListPublishResponse()));

        service.requestPublish(COURT_CENTRE_ID, CourtListType.FINAL, MONDAY, false);

        assertThat(row.getFileStatus()).isNull();
    }

    @Test
    void refusesWhileAPublishOfTheSameListIsInProgress() {
        when(repository.lockByCourtCentreIdAndPublishDateAndCourtListType(COURT_CENTRE_ID, MONDAY, CourtListType.WARN))
                .thenReturn(Optional.of(row(Status.REQUESTED, Instant.now().minusSeconds(30))));

        assertThatThrownBy(() -> service.requestPublish(COURT_CENTRE_ID, CourtListType.WARN, MONDAY, false))
                .isInstanceOf(CrownPublishInProgressException.class)
                .hasMessageContaining("already in progress");
        verify(statusUpdater, never()).markPublishRequested(any());
    }

    @Test
    void anAbandonedPublishDoesNotBlockTheList() {
        CourtListStatusEntity row = row(Status.REQUESTED, Instant.now().minus(TIMEOUT).minusSeconds(60));
        when(repository.lockByCourtCentreIdAndPublishDateAndCourtListType(COURT_CENTRE_ID, MONDAY, CourtListType.WARN))
                .thenReturn(Optional.of(row));
        when(courtListPublishStatusService.findPublishStatus(row.getCourtListId(), null, null, null))
                .thenReturn(List.of(new CourtListPublishResponse()));

        service.requestPublish(COURT_CENTRE_ID, CourtListType.WARN, MONDAY, false);

        verify(statusUpdater).markPublishRequested(row.getCourtListId());
    }

    @Test
    void aConcurrentCreateOfTheSameRowIsReportedAsInProgress() {
        when(repository.lockByCourtCentreIdAndPublishDateAndCourtListType(COURT_CENTRE_ID, MONDAY, CourtListType.FIRM))
                .thenReturn(Optional.empty());
        when(repository.saveAndFlush(any(CourtListStatusEntity.class))).thenThrow(new DataIntegrityViolationException(
                "duplicate key value violates unique constraint \"" + CrownListStatusService.UNIQUE_INDEX + "\""));

        assertThatThrownBy(() -> service.requestPublish(COURT_CENTRE_ID, CourtListType.FIRM, MONDAY, false))
                .isInstanceOf(CrownPublishInProgressException.class)
                .hasCauseInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void anyOtherIntegrityViolationIsNotReportedAsInProgress() {
        when(repository.lockByCourtCentreIdAndPublishDateAndCourtListType(COURT_CENTRE_ID, MONDAY, CourtListType.FIRM))
                .thenReturn(Optional.empty());
        when(repository.saveAndFlush(any(CourtListStatusEntity.class))).thenThrow(new DataIntegrityViolationException(
                "new row violates check constraint \"ck_file_status_required_for_non_sjp\""));

        assertThatThrownBy(() -> service.requestPublish(COURT_CENTRE_ID, CourtListType.FIRM, MONDAY, false))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static CourtListStatusEntity row(Status publishStatus, Instant lastUpdated) {
        CourtListStatusEntity row = new CourtListStatusEntity(UUID.randomUUID(), COURT_CENTRE_ID, publishStatus,
                null, CourtListType.FINAL, lastUpdated);
        row.setPublishDate(MONDAY);
        return row;
    }
}
