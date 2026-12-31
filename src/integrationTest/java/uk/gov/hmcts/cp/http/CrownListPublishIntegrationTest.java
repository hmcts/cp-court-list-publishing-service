package uk.gov.hmcts.cp.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static uk.gov.hmcts.cp.services.CourtListPublishStatusService.FILE_ERROR_SUMMARY;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

/**
 * {@code POST /api/court-list-publish/publish} of a crown list (courtListType FINAL, DRAFT, FIRM or WARN; the same
 * Content-Type as every other list) against the running stack: the crown list is fetched from
 * listing (WireMock, {@code application/vnd.listing.search.crown.list.payload+json}), turned into the CaTH PDDA
 * list and posted to CaTH (WireMock). Every crown list also gets a PDF: rendered by the document generator
 * (WireMock) from listing's daily list payload and stored in blob storage (Azurite), downloadable by court list id.
 */
public class CrownListPublishIntegrationTest extends CourtListIntegrationTestBase {

    /** Crown court centre in the reference data stubs (oucodeL1Code "C", courtId "001"). */
    private static final UUID CROWN_COURT_CENTRE_ID = UUID.fromString("cc000000-0000-0000-0000-000000000001");
    /**
     * Second crown court centre in the reference data stubs (courtId "002"). Listing answers it after a 10 second
     * delay (stub listing-crown-list-payload-delayed.json), so its publish stays in progress long enough for a
     * second request to arrive, even on a slow build agent.
     */
    private static final UUID SLOW_CROWN_COURT_CENTRE_ID = UUID.fromString("cc000000-0000-0000-0000-000000000002");
    private static final String CROWN_PUBLISH_URL =
            System.getProperty("app.baseUrl", "http://localhost:8082/courtlistpublishing-service")
                    + "/api/court-list-publish/publish";
    private static final MediaType PUBLISH_POST = MediaType.parseMediaType("application/vnd.courtlistpublishing-service.publish.post+json");
    private static final String CROWN_DOWNLOAD_URL =
            System.getProperty("app.baseUrl", "http://localhost:8082/courtlistpublishing-service")
                    + "/api/court-list-publish/download";
    private static final MediaType DOWNLOAD_GET = MediaType.parseMediaType("application/vnd.courtlistpublishing-service.download.get+json");
    /**
     * The day listing answers with crown-list-payload-restricted.json (stub listing-crown-restricted.json), and the
     * week it falls in (stub listing-crown-restricted-week.json, for FIRM and WARN).
     */
    private static final String RESTRICTED_DAY = "2026-07-07";
    private static final String RESTRICTED_WEEK_START = "2026-07-06";
    private static final String RESTRICTED_WEEK_END = "2026-07-12";
    /**
     * Names and offences crown-list-payload-restricted.json restricts (a party marked restrictFromCourtList, or any
     * party of a hearing marked so): never published.
     */
    private static final String[] RESTRICTED_VALUES = {
            "Rhian", "Restrictedcase", "Harry", "Hiddendefendant", "RESTRICTEDOFF01", "Adam", "Applicantrestricted"};
    /** Values of the same fixture that are published: every hearing is listed, and a restricted defendant masked. */
    private static final String[] OPEN_VALUES = {
            "RESTRICTEDCASE01", "OPENCASE02", "RESTRICTEDAPP03", "Visibledefendant", "OPENOFF02", "\"Defendant\""};

    @ParameterizedTest
    @CsvSource({
            "FINAL, 2026-06-09, 2026-06-09, CROWN_DAILY_PDDA_LIST, DailyList",
            "DRAFT, 2026-06-09, 2026-06-09, CROWN_DAILY_PDDA_LIST, DailyList",
            "FIRM, 2026-06-08, 2026-06-14, CROWN_FIRM_PDDA_LIST, FirmList",
            "WARN, 2026-06-08, 2026-06-14, CROWN_ADVANCE_PDDA_LIST, WarnedList"})
    void publishesTheCrownListToCaTH(String courtListType, String startDate, String endDate,
                                     String cathListType, String rootElement) throws Exception {
        ResponseEntity<String> response = post(CROWN_COURT_CENTRE_ID, courtListType, startDate, endDate);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentType()).isEqualTo(PUBLISH_POST);
        UUID courtListId = UUID.fromString(parseResponse(response).get("courtListId").asText());

        waitForTaskCompletion(courtListId, TASK_TIMEOUT_MS);
        assertThat(parseResponse(getStatusRequest(courtListId)).get("publishStatus").asText()).isEqualTo("SUCCESSFUL");

        JsonNode cathRequest = waitForCaTHRequest(rootElement, courtListId);
        assertThat(header(cathRequest, "x-list-type")).isEqualTo(cathListType);
        assertThat(header(cathRequest, "x-court-id")).isEqualTo("001");
        assertThat(header(cathRequest, "x-sensitivity")).isEqualTo("PUBLIC");
        assertThat(header(cathRequest, "x-language")).isEqualTo("WELSH");
        JsonNode list = objectMapper.readTree(body(cathRequest)).get(rootElement);
        assertThat(list.at("/ListHeader/StartDate").asText()).isEqualTo(startDate);
        assertThat(list.at("/CrownCourt/CourtHouseCode").asInt()).isEqualTo(100);
        assertThat(list.toString()).contains("T20260002");
    }

    // dates match the hearings in the listing stub (crown-list-payload.json, sitting 2026-06-09): with other dates
    // there is nothing to publish and the CaTH publish fails; clearTables() keeps the in-progress lock out of the way
    @ParameterizedTest
    @CsvSource({
            "FINAL, 2026-06-09, 2026-06-09, CrownDailyList",
            "DRAFT, 2026-06-09, 2026-06-09, CrownDailyList",
            "FIRM, 2026-06-08, 2026-06-14, CrownFirmList",
            "WARN, 2026-06-08, 2026-06-14, CrownAdvanceList"})
    void storesTheListsPdf(String courtListType, String startDate, String endDate, String template)
            throws Exception {
        clearTables(); // a fresh row, so a file status left by an earlier run cannot end the wait
        ResponseEntity<String> response = post(CROWN_COURT_CENTRE_ID, courtListType, startDate, endDate);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID courtListId = UUID.fromString(parseResponse(response).get("courtListId").asText());

        waitForPDFGenerationFileCompletion(courtListId, FILE_COMPLETION_TIMEOUT_MS);

        JsonNode status = parseResponse(getStatusRequest(courtListId));
        assertThat(status.get("publishStatus").asText()).isEqualTo("SUCCESSFUL");
        assertThat(status.get("fileStatus").asText()).isEqualTo("SUCCESSFUL");
        assertThat(status.get("fileId").asText()).isEqualTo(courtListId.toString());
        byte[] pdf = downloadPdf(courtListId);
        assertThat(pdf).isNotEmpty();
        assertThat(new String(pdf, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("%PDF");
        assertThat(renderRequestsFor(template)).isNotEmpty();
    }

    // the WARN listing stub answers only with week commencing parameters (and no startDate/endDate), so the PDF
    // would fail if the daily list payload were requested with the daily parameters
    @Test
    void rendersTheWarnedListPdfFromListingsWeekCommencingPayload() throws Exception {
        clearTables();
        clearWireMockRequests(); // so the listing and render requests found below are this publish's own
        ResponseEntity<String> response = post(CROWN_COURT_CENTRE_ID, "WARN", "2026-06-08", "2026-06-14");
        UUID courtListId = UUID.fromString(parseResponse(response).get("courtListId").asText());

        waitForPDFGenerationFileCompletion(courtListId, FILE_COMPLETION_TIMEOUT_MS);

        assertThat(parseResponse(getStatusRequest(courtListId)).get("fileStatus").asText()).isEqualTo("SUCCESSFUL");
        assertThat(dailyListPayloadRequestsFor("WARN")).isNotEmpty().allSatisfy(url -> assertThat(url)
                .contains("weekCommencingStartDate=2026-06-08", "weekCommencingEndDate=2026-06-14")
                .doesNotContain("&startDate=", "&endDate="));
        assertThat(renderRequestsFor("CrownAdvanceList"))
                .anySatisfy(render -> assertThat(render.at("/templatePayload/documentType").asText()).isEqualTo("ADVANCE"));
    }

    // listing flags restricted data but leaves it in, and the crown templates print everything they are given
    @Test
    void masksRestrictedDataInTheCaTHListAndThePdf() throws Exception {
        clearTables();
        clearWireMockRequests(); // so the render request found below is this publish's own
        ResponseEntity<String> response = post(CROWN_COURT_CENTRE_ID, "FINAL", RESTRICTED_DAY, RESTRICTED_DAY);
        UUID courtListId = UUID.fromString(parseResponse(response).get("courtListId").asText());

        waitForPDFGenerationFileCompletion(courtListId, FILE_COMPLETION_TIMEOUT_MS);

        JsonNode status = parseResponse(getStatusRequest(courtListId));
        assertThat(status.get("publishStatus").asText()).isEqualTo("SUCCESSFUL");
        assertThat(status.get("fileStatus").asText()).isEqualTo("SUCCESSFUL");
        assertThat(body(waitForCaTHRequest("DailyList", courtListId)))
                .doesNotContain(RESTRICTED_VALUES).contains(OPEN_VALUES);
        assertThat(renderPayloadsWith("CrownDailyList", "OPENCASE02")).hasSize(1)
                .allSatisfy(payload -> assertThat(payload).doesNotContain(RESTRICTED_VALUES).contains(OPEN_VALUES));
    }

    // a Crown Court's ONLINE_PUBLIC list is built from listing's daily list payload (the restricted fixture answers for
    // RESTRICTED_DAY), sent to CaTH as the magistrates' public list and rendered with the crown online public template
    @Test
    void publishesACrownCourtsOnlinePublicListAsTheMagistratesPublicList() throws Exception {
        clearTables();
        clearWireMockRequests(); // so the CaTH and render requests found below are this publish's own
        ResponseEntity<String> response = post(CROWN_COURT_CENTRE_ID, "ONLINE_PUBLIC", RESTRICTED_DAY, RESTRICTED_DAY);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID courtListId = UUID.fromString(parseResponse(response).get("courtListId").asText());

        waitForPDFGenerationFileCompletion(courtListId, FILE_COMPLETION_TIMEOUT_MS);

        JsonNode status = parseResponse(getStatusRequest(courtListId));
        assertThat(status.get("courtListType").asText()).isEqualTo("ONLINE_PUBLIC");
        assertThat(status.get("publishStatus").asText()).isEqualTo("SUCCESSFUL");
        assertThat(status.get("fileStatus").asText()).isEqualTo("SUCCESSFUL");

        JsonNode cathRequest = waitForCaTHRequestOfType("MAGISTRATES_PUBLIC_LIST");
        assertThat(header(cathRequest, "x-court-id")).isEqualTo("001");
        assertThat(header(cathRequest, "x-sensitivity")).isEqualTo("PUBLIC");
        JsonNode document = objectMapper.readTree(body(cathRequest));
        assertThat(document.at("/courtLists/0/courtHouse/courtRoom")).isNotEmpty();
        assertThat(body(cathRequest)).doesNotContain(RESTRICTED_VALUES)
                .contains("RESTRICTEDCASE01", "OPENCASE02", "RESTRICTEDAPP03", "Visibledefendant", "Open offence", "\"Defendant\"");
        assertThat(renderPayloadsWith("CrownOnlinePublicCourtList", "OPENCASE02")).hasSize(1)
                .allSatisfy(payload -> assertThat(payload).doesNotContain(RESTRICTED_VALUES).contains(OPEN_VALUES));
    }

    /** Every crown download that is redacted, with the dates listing answers with the restricted fixture. */
    private static Stream<Arguments> redactedCrownDownloads() {
        return Stream.of(
                Arguments.of("FINAL", RESTRICTED_DAY, RESTRICTED_DAY, "CrownDailyList"),
                Arguments.of("DRAFT", RESTRICTED_DAY, RESTRICTED_DAY, "CrownDailyList"),
                Arguments.of("ONLINE_PUBLIC", RESTRICTED_DAY, RESTRICTED_DAY, "CrownOnlinePublicCourtList"),
                Arguments.of("FIRM", RESTRICTED_WEEK_START, RESTRICTED_WEEK_END, "CrownFirmList"),
                Arguments.of("WARN", RESTRICTED_WEEK_START, RESTRICTED_WEEK_END, "CrownAdvanceList"));
    }

    @ParameterizedTest
    @MethodSource("redactedCrownDownloads")
    void masksRestrictedDataInTheCrownDownload(String courtListType, String startDate, String endDate,
                                                   String template) throws Exception {
        clearWireMockRequests(); // so the render request found below is this download's own
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(DOWNLOAD_GET));
        headers.set(CJSCPPUID_HEADER, INTEGRATION_TEST_USER_ID);
        String url = CROWN_DOWNLOAD_URL + "?courtCentreId=" + CROWN_COURT_CENTRE_ID + "&startDate=" + startDate
                + "&endDate=" + endDate + "&courtListType=" + courtListType;

        ResponseEntity<byte[]> response = http.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), byte[].class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(renderPayloadsWith(template, "OPENCASE02")).hasSize(1)
                .allSatisfy(payload -> assertThat(payload).doesNotContain(RESTRICTED_VALUES).contains(OPEN_VALUES));
    }

    @Test
    void recordsAPdfFailureWithoutChangingTheCaTHPublish() throws Exception {
        clearTables();
        DocumentGeneratorStub.stubFailure(500);
        try {
            ResponseEntity<String> response = post(CROWN_COURT_CENTRE_ID, "FINAL", "2026-06-09", "2026-06-09");
            UUID courtListId = UUID.fromString(parseResponse(response).get("courtListId").asText());

            waitForPDFGenerationFileCompletion(courtListId, FILE_COMPLETION_TIMEOUT_MS);

            JsonNode status = parseResponse(getStatusRequest(courtListId));
            assertThat(status.get("publishStatus").asText()).isEqualTo("SUCCESSFUL");
            assertThat(status.get("fileStatus").asText()).isEqualTo("FAILED");
            // the API gives only the summary; the DB keeps the full stack trace with the detail
            assertThat(status.get("fileErrorMessage").asText()).isEqualTo(FILE_ERROR_SUMMARY);
            assertThat(status.get("publishErrorMessage").isNull()).isTrue();
            try (Connection c = connection();
                 var ps = c.prepareStatement("SELECT file_error_message, publish_error_message "
                         + "FROM court_list_publish_status WHERE court_list_id = ?")) {
                ps.setObject(1, courtListId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("file_error_message"))
                            .contains("FINAL list 2026-06-09 to 2026-06-09 PDF not generated")
                            .contains("\tat uk.gov.hmcts.cp.");
                    assertThat(rs.getString("publish_error_message")).isNull();
                }
            }
            waitForCaTHRequest("DailyList", courtListId);
        } finally {
            resetWireMock();
        }
    }

    @Test
    void refusesASecondPublishOfTheSameListWhileTheFirstIsInProgress() throws Exception {
        ResponseEntity<String> first = post(SLOW_CROWN_COURT_CENTRE_ID, "FINAL", "2026-06-09", "2026-06-09");
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        UUID courtListId = UUID.fromString(parseResponse(first).get("courtListId").asText());

        // the first publish waits 10 seconds on listing, so its row is still REQUESTED (and locked against a duplicate)
        assertThatThrownBy(() -> post(SLOW_CROWN_COURT_CENTRE_ID, "FINAL", "2026-06-09", "2026-06-09"))
                .isInstanceOfSatisfying(HttpClientErrorException.BadRequest.class,
                        e -> assertThat(e.getResponseBodyAsString()).contains("already in progress"));

        // the first publish still completes, and once it has, the list can be published again
        waitForTaskCompletion(courtListId, TASK_TIMEOUT_MS);
        assertThat(parseResponse(getStatusRequest(courtListId)).get("publishStatus").asText()).isEqualTo("SUCCESSFUL");
        ResponseEntity<String> again = post(SLOW_CROWN_COURT_CENTRE_ID, "FINAL", "2026-06-09", "2026-06-09");
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(parseResponse(again).get("courtListId").asText()).isEqualTo(courtListId.toString());
        waitForTaskCompletion(courtListId, TASK_TIMEOUT_MS);
    }

    @Test
    void recordsWhetherTheUserOptedInToNotifyingTheParties() throws Exception {
        clearTables();
        ResponseEntity<String> optedIn = post(CROWN_COURT_CENTRE_ID, "FIRM", "2026-06-08", "2026-06-14",
                ", \"sendNotificationToParties\": true");
        assertThat(parseResponse(optedIn).get("sendNotificationToParties").asBoolean()).isTrue();
        UUID courtListId = UUID.fromString(parseResponse(optedIn).get("courtListId").asText());
        waitForTaskCompletion(courtListId, TASK_TIMEOUT_MS);
        assertThat(sendNotificationToParties(courtListId)).isTrue();
        assertThat(parseResponse(getStatusRequest(courtListId)).get("sendNotificationToParties").asBoolean()).isTrue();

        // publishing the list again without the flag replaces the choice
        ResponseEntity<String> again = post(CROWN_COURT_CENTRE_ID, "FIRM", "2026-06-08", "2026-06-14");
        assertThat(parseResponse(again).get("courtListId").asText()).isEqualTo(courtListId.toString());
        assertThat(parseResponse(again).get("sendNotificationToParties").asBoolean()).isFalse();
        waitForTaskCompletion(courtListId, TASK_TIMEOUT_MS);
        assertThat(sendNotificationToParties(courtListId)).isFalse();
    }

    // reference-data-ou-courtrooms-unavailable.json answers 503 for this court centre: publishing it as a magistrates'
    // list instead would send the wrong list if it were a Crown Court
    @Test
    void refusesAnOnlinePublicListWhileReferenceDataIsUnavailable() {
        UUID unavailable = UUID.fromString("cc000000-0000-0000-0000-0000000000ff");

        assertThatThrownBy(() -> post(unavailable, "ONLINE_PUBLIC", "2026-06-09", "2026-06-09"))
                .isInstanceOf(HttpServerErrorException.ServiceUnavailable.class);
    }

    @Test
    void rejectsACourtCentreThatIsNotACrownCourt() {
        // the default reference data stub is a magistrates' court (oucodeL1Code "B")
        assertThatThrownBy(() -> post(UUID.randomUUID(), "FINAL", "2026-06-09", "2026-06-09"))
                .isInstanceOf(HttpClientErrorException.BadRequest.class);
    }

    @Test
    void rejectsAWeekListThatDoesNotStartOnAMonday() {
        assertThatThrownBy(() -> post(CROWN_COURT_CENTRE_ID, "FIRM", "2026-06-09", "2026-06-14"))
                .isInstanceOf(HttpClientErrorException.BadRequest.class);
    }

    private ResponseEntity<String> post(UUID courtCentreId, String courtListType, String startDate, String endDate) {
        return post(courtCentreId, courtListType, startDate, endDate, "");
    }

    /** @param extraFields further request fields, each starting with a comma */
    private ResponseEntity<String> post(UUID courtCentreId, String courtListType, String startDate, String endDate,
                                        String extraFields) {
        String json = """
            {"courtCentreId": "%s", "courtListType": "%s", "startDate": "%s", "endDate": "%s"%s}
            """.formatted(courtCentreId, courtListType, startDate, endDate, extraFields);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(PUBLISH_POST);
        headers.set(CJSCPPUID_HEADER, INTEGRATION_TEST_USER_ID);
        return http.exchange(CROWN_PUBLISH_URL, HttpMethod.POST, new HttpEntity<>(json, headers), String.class);
    }

    private JsonNode waitForCaTHRequest(String rootElement, UUID courtListId) throws Exception {
        long deadline = System.currentTimeMillis() + CATH_BODY_WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            for (JsonNode entry : objectMapper.readTree(http.getForObject(WIREMOCK_ADMIN_REQUESTS, String.class)).path("requests")) {
                JsonNode request = entry.has("request") ? entry.get("request") : entry;
                String body = body(request);
                if ("POST".equalsIgnoreCase(request.path("method").asText())
                        && request.path("url").asText().contains(CATH_PUBLICATION_URL_PATH)
                        && body != null && body.contains("\"" + rootElement + "\"") && body.contains(courtListId.toString())) {
                    return request;
                }
            }
            Thread.sleep(WIREMOCK_POLL_MS);
        }
        throw new AssertionError("No CaTH " + rootElement + " publication for courtListId " + courtListId);
    }

    /** The CaTH publication with the given {@code x-list-type}; clear the request log first, as it is not matched on the list id. */
    private JsonNode waitForCaTHRequestOfType(String cathListType) throws Exception {
        long deadline = System.currentTimeMillis() + CATH_BODY_WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            for (JsonNode entry : objectMapper.readTree(http.getForObject(WIREMOCK_ADMIN_REQUESTS, String.class)).path("requests")) {
                JsonNode request = entry.has("request") ? entry.get("request") : entry;
                if ("POST".equalsIgnoreCase(request.path("method").asText())
                        && request.path("url").asText().contains(CATH_PUBLICATION_URL_PATH)
                        && cathListType.equals(header(request, "x-list-type"))) {
                    return request;
                }
            }
            Thread.sleep(WIREMOCK_POLL_MS);
        }
        throw new AssertionError("No CaTH " + cathListType + " publication");
    }

    /** The PDF render requests sent to the document generator with the given template. */
    private List<JsonNode> renderRequestsFor(String template) throws Exception {
        List<JsonNode> found = new ArrayList<>();
        for (JsonNode entry : objectMapper.readTree(http.getForObject(WIREMOCK_ADMIN_REQUESTS, String.class)).path("requests")) {
            JsonNode request = entry.has("request") ? entry.get("request") : entry;
            String body = body(request);
            if (request.path("url").asText().contains(DocumentGeneratorStub.PATH) && body != null) {
                JsonNode render = objectMapper.readTree(body);
                if (template.equals(render.path("templateName").asText())
                        && "pdf".equals(render.path("conversionFormat").asText())) {
                    found.add(render);
                }
            }
        }
        return found;
    }

    /** The status row's {@code send_notification_to_parties} column. */
    private boolean sendNotificationToParties(UUID courtListId) throws SQLException {
        try (Connection c = connection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT send_notification_to_parties FROM court_list_publish_status WHERE court_list_id = ?")) {
            ps.setObject(1, courtListId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("Row exists for courtListId %s", courtListId).isTrue();
                return rs.getBoolean("send_notification_to_parties");
            }
        }
    }

    /**
     * Empties WireMock's request log. {@code resetWireMock()} resets the stubs, and whether that also clears the log
     * depends on the WireMock version, so the log is cleared explicitly.
     */
    private void clearWireMockRequests() {
        http.delete(WIREMOCK_ADMIN_REQUESTS);
    }

    /** The template payloads, as JSON, of the PDF render requests with the given template that contain the given text. */
    private List<String> renderPayloadsWith(String template, String text) throws Exception {
        return renderRequestsFor(template).stream()
                .map(render -> render.path("templatePayload").toString())
                .filter(payload -> payload.contains(text))
                .toList();
    }

    /** The URLs of the requests for listing's daily list payload with the given publishCourtListType. */
    private List<String> dailyListPayloadRequestsFor(String publishCourtListType) throws Exception {
        List<String> found = new ArrayList<>();
        for (JsonNode entry : objectMapper.readTree(http.getForObject(WIREMOCK_ADMIN_REQUESTS, String.class)).path("requests")) {
            JsonNode request = entry.has("request") ? entry.get("request") : entry;
            String url = request.path("url").asText();
            if (url.contains("/listing/dailylistpayload") && url.contains("publishCourtListType=" + publishCourtListType)) {
                found.add(url);
            }
        }
        return found;
    }

    private static String body(JsonNode request) {
        String body = request.path("body").asText("");
        if (!body.isBlank()) {
            return body;
        }
        String base64 = request.path("bodyAsBase64").asText("");
        return base64.isBlank() ? null : new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }

    private static String header(JsonNode request, String name) {
        for (Map.Entry<String, JsonNode> header : request.path("headers").properties()) {
            if (header.getKey().equalsIgnoreCase(name)) {
                JsonNode value = header.getValue();
                return value.isArray() ? value.get(0).asText() : value.asText();
            }
        }
        return null;
    }
}
