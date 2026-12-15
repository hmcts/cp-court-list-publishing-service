package uk.gov.hmcts.cp.task;

import jakarta.json.Json;
import jakarta.json.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import uk.gov.hmcts.cp.services.CourtListStatusUpdater;
import uk.gov.hmcts.cp.services.crown.CrownListCaTHPublisher;
import uk.gov.hmcts.cp.services.crown.CrownListPdfGenerator;
import uk.gov.hmcts.cp.services.crown.CrownListType;
import uk.gov.hmcts.cp.services.crown.CrownPublishRequest;
import uk.gov.hmcts.cp.taskmanager.domain.ExecutionInfo;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static uk.gov.hmcts.cp.taskmanager.domain.ExecutionInfo.executionInfo;
import static uk.gov.hmcts.cp.taskmanager.domain.ExecutionStatus.COMPLETED;

@ExtendWith(MockitoExtension.class)
class CrownListPublishTaskTest {

    private static final UUID COURT_CENTRE_ID = UUID.fromString("cc000000-0000-0000-0000-000000000001");
    private static final LocalDate MONDAY = LocalDate.of(2026, 6, 8);
    private static final LocalDate SUNDAY = LocalDate.of(2026, 6, 14);

    @Mock
    private CourtListStatusUpdater statusUpdater;
    @Mock
    private CrownListCaTHPublisher publisher;
    @Mock
    private CrownListPdfGenerator pdfGenerator;

    private UUID courtListId;
    private CrownListPublishTask task;

    @BeforeEach
    void setUp() {
        courtListId = UUID.randomUUID();
        task = new CrownListPublishTask(statusUpdater, publisher, Optional.empty(), true);
    }

    @Test
    void jobDataCarriesTheWholeRequest() {
        CrownPublishRequest request = request(CrownListType.FIRM, MONDAY, SUNDAY);

        task.execute(execution(CrownListPublishTask.jobData(request)));

        verify(publisher).publish(request);
    }

    @Test
    void jobDataCarriesTheOptInToNotifyingTheParties() {
        CrownPublishRequest request = new CrownPublishRequest(courtListId, COURT_CENTRE_ID, CrownListType.FIRM,
                MONDAY, SUNDAY, "user-id", "001", null, true);

        task.execute(execution(CrownListPublishTask.jobData(request)));

        verify(publisher).publish(request);
    }

    @Test
    void aJobQueuedWithoutTheOptInDoesNotNotifyTheParties() {
        CrownPublishRequest request = new CrownPublishRequest(courtListId, COURT_CENTRE_ID, CrownListType.FIRM,
                MONDAY, SUNDAY, "user-id", "001", null, true);
        JsonObject jobData = Json.createObjectBuilder(CrownListPublishTask.jobData(request))
                .remove(CrownListPublishTask.SEND_NOTIFICATION_TO_PARTIES)
                .build();

        task.execute(execution(jobData));

        ArgumentCaptor<CrownPublishRequest> published = ArgumentCaptor.forClass(CrownPublishRequest.class);
        verify(publisher).publish(published.capture());
        assertThat(published.getValue().sendNotificationToParties()).isFalse();
    }

    @Test
    void publishesAndMarksThePublishSuccessful() {
        ExecutionInfo result = task.execute(execution(CrownListPublishTask.jobData(request(CrownListType.WARNED, MONDAY, SUNDAY))));

        assertThat(result.getExecutionStatus()).isEqualTo(COMPLETED);
        verify(statusUpdater).markPublishSuccessful(courtListId);
        verify(statusUpdater, never()).markFileFailed(any(), any());
    }

    @Test
    void recordsAFailureNamingTheListAndItsDates() {
        IllegalStateException failure = new IllegalStateException("CaTH returned status 500");
        doThrow(failure).when(publisher).publish(any());

        ExecutionInfo result = task.execute(execution(CrownListPublishTask.jobData(request(CrownListType.DAILY, MONDAY, MONDAY))));

        assertThat(result.getExecutionStatus()).isEqualTo(COMPLETED);
        ArgumentCaptor<Exception> recorded = ArgumentCaptor.forClass(Exception.class);
        verify(statusUpdater).markPublishFailed(eq(courtListId), recorded.capture());
        assertThat(recorded.getValue())
                .hasMessage("FINAL list 2026-06-08 to 2026-06-08 not published to CaTH: CaTH returned status 500")
                .hasCause(failure);
        verify(statusUpdater, never()).markPublishSuccessful(any());
    }

    @Test
    void recordsAFailureWhenTheJobBreaksTheListRules() {
        JsonObject jobData = Json.createObjectBuilder(CrownListPublishTask.jobData(request(CrownListType.DAILY, MONDAY, MONDAY)))
                .add(CrownListPublishTask.END_DATE, "2026-06-09")
                .build();

        task.execute(execution(jobData));

        verify(statusUpdater).markPublishFailed(eq(courtListId), any(IllegalArgumentException.class));
        verify(statusUpdater).markFileFailedIfTracked(eq(courtListId), any(IllegalArgumentException.class));
        verifyNoInteractions(publisher);
    }

    @Test
    void recordsPublishingDisabledAsAFailureWithItsReason() {
        CrownListPublishTask disabled = new CrownListPublishTask(statusUpdater, publisher, Optional.empty(), false);

        disabled.execute(execution(CrownListPublishTask.jobData(request(CrownListType.WARNED, MONDAY, SUNDAY))));

        verifyNoInteractions(publisher);
        ArgumentCaptor<Exception> reason = ArgumentCaptor.forClass(Exception.class);
        verify(statusUpdater).markPublishFailed(eq(courtListId), reason.capture());
        assertThat(reason.getValue()).hasMessage(CrownListPublishTask.PUBLISHING_DISABLED);
    }

    @Test
    void logsWithTheRequestsTraceContextAndRemovesItAfterwards() {
        JsonObject jobData = Json.createObjectBuilder(CrownListPublishTask.jobData(request(CrownListType.DAILY, MONDAY, MONDAY)))
                .add("traceId", "trace-123")
                .add("spanId", "span-456")
                .build();
        AtomicReference<String> traceIdWhilePublishing = new AtomicReference<>();
        doAnswer(invocation -> {
            traceIdWhilePublishing.set(MDC.get("traceId"));
            return null;
        }).when(publisher).publish(any());

        task.execute(execution(jobData));

        assertThat(traceIdWhilePublishing.get()).isEqualTo("trace-123");
        assertThat(MDC.get("traceId")).isNull();
        assertThat(MDC.get("spanId")).isNull();
    }

    @Test
    void putsBackTheThreadsOwnTraceContextAfterwards() {
        JsonObject jobData = Json.createObjectBuilder(CrownListPublishTask.jobData(request(CrownListType.DAILY, MONDAY, MONDAY)))
                .add("traceId", "trace-123")
                .build();
        MDC.put("traceId", "thread-trace");
        try {
            task.execute(execution(jobData));

            assertThat(MDC.get("traceId")).isEqualTo("thread-trace");
            assertThat(MDC.get("spanId")).isNull();
        } finally {
            MDC.clear();
        }
    }

    @Test
    void completesWithoutJobData() {
        ExecutionInfo result = task.execute(execution(null));

        assertThat(result.getExecutionStatus()).isEqualTo(COMPLETED);
        verifyNoInteractions(publisher, statusUpdater);
    }

    @ParameterizedTest
    @EnumSource(value = CrownListType.class, names = {"DAILY", "DRAFT", "FIRM", "WARNED"})
    void generatesAndUploadsTheListsPdfAfterPublishing(CrownListType type) {
        CrownPublishRequest request = type.weekCommencing()
                ? request(type, MONDAY, SUNDAY) : request(type, MONDAY, MONDAY);
        when(pdfGenerator.generateAndUpload(request)).thenReturn(courtListId);

        ExecutionInfo result = taskWithPdf(true).execute(execution(CrownListPublishTask.jobData(request)));

        assertThat(result.getExecutionStatus()).isEqualTo(COMPLETED);
        InOrder order = inOrder(publisher, statusUpdater, pdfGenerator);
        order.verify(publisher).publish(request);
        order.verify(statusUpdater).markPublishSuccessful(courtListId);
        order.verify(statusUpdater).markFileRequested(courtListId);
        order.verify(pdfGenerator).generateAndUpload(request);
        order.verify(statusUpdater).markFileSuccessful(courtListId, courtListId);
    }

    @Test
    void generatesThePdfEvenWhenTheCaTHPublishFails() {
        CrownPublishRequest request = request(CrownListType.DAILY, MONDAY, MONDAY);
        doThrow(new IllegalStateException("CaTH returned status 500")).when(publisher).publish(any());
        when(pdfGenerator.generateAndUpload(request)).thenReturn(courtListId);

        taskWithPdf(true).execute(execution(CrownListPublishTask.jobData(request)));

        verify(statusUpdater).markPublishFailed(eq(courtListId), any());
        verify(statusUpdater).markFileSuccessful(courtListId, courtListId);
    }

    @Test
    void generatesThePdfWhenCaTHPublishingIsDisabled() {
        CrownPublishRequest request = request(CrownListType.FIRM, MONDAY, SUNDAY);
        when(pdfGenerator.generateAndUpload(request)).thenReturn(courtListId);

        taskWithPdf(false).execute(execution(CrownListPublishTask.jobData(request)));

        verifyNoInteractions(publisher);
        verify(statusUpdater).markFileSuccessful(courtListId, courtListId);
    }

    @Test
    void recordsAPdfFailureNamingTheListWithoutChangingThePublishOutcome() {
        CrownPublishRequest request = request(CrownListType.DAILY, MONDAY, MONDAY);
        IllegalStateException failure = new IllegalStateException("document generator returned 500");
        when(pdfGenerator.generateAndUpload(request)).thenThrow(failure);

        ExecutionInfo result = taskWithPdf(true).execute(execution(CrownListPublishTask.jobData(request)));

        assertThat(result.getExecutionStatus()).isEqualTo(COMPLETED);
        verify(statusUpdater).markPublishSuccessful(courtListId);
        ArgumentCaptor<Exception> recorded = ArgumentCaptor.forClass(Exception.class);
        verify(statusUpdater).markFileFailed(eq(courtListId), recorded.capture());
        assertThat(recorded.getValue())
                .hasMessage("FINAL list 2026-06-08 to 2026-06-08 PDF not generated: document generator returned 500")
                .hasCause(failure);
        verify(statusUpdater, never()).markFileSuccessful(any(), any());
    }

    @Test
    void completesWhenRecordingAPdfFailureFails() {
        CrownPublishRequest request = request(CrownListType.FIRM, MONDAY, SUNDAY);
        when(pdfGenerator.generateAndUpload(request)).thenThrow(new IllegalStateException("upload failed"));
        doThrow(new IllegalStateException("database down")).when(statusUpdater).markFileFailed(any(), any());

        ExecutionInfo result = taskWithPdf(true).execute(execution(CrownListPublishTask.jobData(request)));

        assertThat(result.getExecutionStatus()).isEqualTo(COMPLETED);
    }

    @Test
    void recordsNoPdfOnlyOnARowThatHasAFileStatusWhenBlobStorageIsDisabled() {
        task.execute(execution(CrownListPublishTask.jobData(request(CrownListType.DAILY, MONDAY, MONDAY))));

        verify(statusUpdater).markPublishSuccessful(courtListId);
        verify(statusUpdater, never()).markFileRequested(any());
        verify(statusUpdater, never()).markFileFailed(any(), any());
        ArgumentCaptor<Exception> recorded = ArgumentCaptor.forClass(Exception.class);
        verify(statusUpdater).markFileFailedIfTracked(eq(courtListId), recorded.capture());
        assertThat(recorded.getValue()).hasMessageContaining(CrownListPublishTask.STORAGE_DISABLED);
    }

    private CrownListPublishTask taskWithPdf(boolean cathPublishingEnabled) {
        return new CrownListPublishTask(statusUpdater, publisher, Optional.of(pdfGenerator), cathPublishingEnabled);
    }

    private CrownPublishRequest request(CrownListType type, LocalDate startDate, LocalDate endDate) {
        return new CrownPublishRequest(courtListId, COURT_CENTRE_ID, type, startDate, endDate, "user-id", "001", "0113 306 2800");
    }

    private static ExecutionInfo execution(JsonObject jobData) {
        return executionInfo().withJobData(jobData).withAssignedTaskName(CrownListPublishTask.TASK_NAME).build();
    }
}
