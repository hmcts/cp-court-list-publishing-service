package uk.gov.hmcts.cp.http;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.gov.hmcts.cp.openapi.model.CourtListType.ONLINE_PUBLIC;
import static uk.gov.hmcts.cp.services.CourtListPublishStatusService.FILE_ERROR_SUMMARY;
import static uk.gov.hmcts.cp.services.CourtListPublishStatusService.PUBLISH_ERROR_SUMMARY;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

public class CourtListPublishAndPDFGenerationTaskIntegrationTest extends CourtListIntegrationTestBase {

    private static final long WIREMOCK_STUB_REGISTER_DELAY_MS = 500;

    @Test
    void publishCourtList_shouldQueryAndSendToCaTH_whenValidRequest() throws Exception {
        UUID courtListId = publishOnlinePublicExpectingRequested();
        waitForTaskCompletion(courtListId, TASK_TIMEOUT_MS);

        ResponseEntity<String> statusResponse = getStatusRequest(courtListId);
        assertThat(statusResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(parseResponse(statusResponse).get("publishStatus").asText()).isEqualTo("SUCCESSFUL");
    }

    @Test
    void publishCourtList_shouldRecordPublishErrorInPublishColumns_whenCaTHEndpointFails() throws Exception {
        addCathFailureStub();
        try {
            UUID courtListId = publishOnlinePublicExpectingRequested();
            waitForTaskCompletion(courtListId, TASK_TIMEOUT_MS);
            waitForPDFGenerationFileCompletion(courtListId, TASK_TIMEOUT_MS);

            StatusRow row = readStatusRow(courtListId);
            assertThat(row.publishStatus()).isEqualTo("FAILED");
            assertFullStackTrace(row.publishErrorMessage(), "Failed to send court list to CaTH", "500");
            assertThat(row.fileStatus()).isEqualTo("SUCCESSFUL");
            assertThat(row.fileErrorMessage()).isNull();

            JsonNode status = statusBody(courtListId);
            assertThat(status.get("publishStatus").asText()).isEqualTo("FAILED");
            assertThat(textOrNull(status, "publishErrorMessage")).isEqualTo(PUBLISH_ERROR_SUMMARY);
            assertThat(status.get("fileStatus").asText()).isEqualTo("SUCCESSFUL");
            assertThat(textOrNull(status, "fileErrorMessage")).isNull();
        } finally {
            AbstractTest.resetWireMock();
        }
    }

    /**
     * The document generator returns 500: the file columns record the failure (full stack trace in the DB, summary
     * in the API) and the publish columns are untouched, because CaTH accepted the list.
     */
    @Test
    void publishCourtList_shouldRecordFileErrorInFileColumns_whenPdfGenerationFails() throws Exception {
        addDocumentGeneratorFailureStub();
        try {
            UUID courtListId = publishOnlinePublicExpectingRequested();
            waitForTaskCompletion(courtListId, TASK_TIMEOUT_MS);
            waitForPDFGenerationFileCompletion(courtListId, TASK_TIMEOUT_MS);

            StatusRow row = readStatusRow(courtListId);
            assertThat(row.fileStatus()).isEqualTo("FAILED");
            assertFullStackTrace(row.fileErrorMessage(), "Error generating and uploading PDF", "Failed to generate PDF");
            assertThat(row.publishStatus()).isEqualTo("SUCCESSFUL");
            assertThat(row.publishErrorMessage()).isNull();

            JsonNode status = statusBody(courtListId);
            assertThat(status.get("fileStatus").asText()).isEqualTo("FAILED");
            assertThat(textOrNull(status, "fileErrorMessage")).isEqualTo(FILE_ERROR_SUMMARY);
            assertThat(status.get("publishStatus").asText()).isEqualTo("SUCCESSFUL");
            assertThat(textOrNull(status, "publishErrorMessage")).isNull();
        } finally {
            AbstractTest.resetWireMock();
        }
    }

    /** CaTH and the document generator both fail: each error lands in its own column and its own API field. */
    @Test
    void publishCourtList_shouldKeepPublishAndFileErrorsApart_whenBothFail() throws Exception {
        addCathFailureStub();
        addDocumentGeneratorFailureStub();
        try {
            UUID courtListId = publishOnlinePublicExpectingRequested();
            waitForTaskCompletion(courtListId, TASK_TIMEOUT_MS);
            waitForPDFGenerationFileCompletion(courtListId, TASK_TIMEOUT_MS);

            StatusRow row = readStatusRow(courtListId);
            assertThat(row.publishStatus()).isEqualTo("FAILED");
            assertFullStackTrace(row.publishErrorMessage(), "Failed to send court list to CaTH");
            assertThat(row.publishErrorMessage()).doesNotContain("Error generating and uploading PDF");
            assertThat(row.fileStatus()).isEqualTo("FAILED");
            assertFullStackTrace(row.fileErrorMessage(), "Error generating and uploading PDF");
            assertThat(row.fileErrorMessage()).doesNotContain("Failed to send court list to CaTH");

            JsonNode status = statusBody(courtListId);
            assertThat(status.get("publishStatus").asText()).isEqualTo("FAILED");
            assertThat(textOrNull(status, "publishErrorMessage")).isEqualTo(PUBLISH_ERROR_SUMMARY);
            assertThat(status.get("fileStatus").asText()).isEqualTo("FAILED");
            assertThat(textOrNull(status, "fileErrorMessage")).isEqualTo(FILE_ERROR_SUMMARY);
        } finally {
            AbstractTest.resetWireMock();
        }
    }

    @Test
    void publishCourtList_shouldCreateDbEntry_triggerTask_andUpdateFileUrlWithPdfUrl() throws Exception {
        UUID courtCentreId = UUID.randomUUID();
        String requestJson = createPublishRequestJson(courtCentreId, ONLINE_PUBLIC.toString());
        ResponseEntity<String> publishResponse = postPublishRequest(requestJson);

        assertThat(publishResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode publishBody = parseResponse(publishResponse);
        UUID courtListId = UUID.fromString(publishBody.get("courtListId").asText());
        assertThat(publishBody.get("publishStatus").asText()).isEqualTo("REQUESTED");

        ResponseEntity<String> immediateStatus = getStatusRequest(courtListId);
        assertThat(immediateStatus.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode immediateBody = parseResponse(immediateStatus);
        assertThat(immediateBody.get("courtListId").asText()).isEqualTo(courtListId.toString());
        assertThat(immediateBody.get("courtCentreId").asText()).isEqualTo(courtCentreId.toString());

        waitForPDFGenerationFileCompletion(courtListId, TASK_TIMEOUT_MS);

        ResponseEntity<String> statusResponse = getStatusRequest(courtListId);
        assertThat(statusResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode statusBody = parseResponse(statusResponse);
        assertThat(statusBody.get("publishStatus").asText()).isEqualTo("SUCCESSFUL");
        assertThat(statusBody.has("fileId")).isTrue();
        String fileIdStr = statusBody.get("fileId").asText();
        assertThat(fileIdStr).isNotBlank();
        assertThat(UUID.fromString(fileIdStr)).isEqualTo(courtListId);
    }

    @Test
    void publishCourtList_shouldSetPublishFailedWithErrorMessage_whenSchemaValidationFails() throws Exception {
        addSchemaInvalidPayloadStub();
        try {
            UUID courtListId = publishOnlinePublicExpectingRequested();
            waitForTaskCompletion(courtListId, TASK_TIMEOUT_MS);

            StatusRow row = readStatusRow(courtListId);
            assertThat(row.publishStatus()).isEqualTo("FAILED");
            assertFullStackTrace(row.publishErrorMessage(), "JSON schema validation failed");

            JsonNode status = statusBody(courtListId);
            assertThat(status.get("publishStatus").asText()).isEqualTo("FAILED");
            // the API gives only the summary; the validation detail stays in the DB
            assertThat(textOrNull(status, "publishErrorMessage")).isEqualTo(PUBLISH_ERROR_SUMMARY);
        } finally {
            AbstractTest.resetWireMock();
        }
    }

    private record StatusRow(String publishStatus, String publishErrorMessage,
                             String fileStatus, String fileErrorMessage) {
    }

    private StatusRow readStatusRow(UUID courtListId) throws SQLException {
        try (Connection c = connection();
             var ps = c.prepareStatement("SELECT publish_status, publish_error_message, file_status, file_error_message "
                     + "FROM court_list_publish_status WHERE court_list_id = ?")) {
            ps.setObject(1, courtListId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("status row for %s", courtListId).isTrue();
                return new StatusRow(rs.getString("publish_status"), rs.getString("publish_error_message"),
                        rs.getString("file_status"), rs.getString("file_error_message"));
            }
        }
    }

    /** The column holds the whole stack trace (exception, frames and cause), not just the message. */
    private static void assertFullStackTrace(String stored, String... expectedFragments) {
        assertThat(stored).isNotNull()
                .startsWith("java.lang.")
                .contains("\tat uk.gov.hmcts.cp.")
                .contains("Caused by: ")
                .contains(expectedFragments);
    }

    private JsonNode statusBody(UUID courtListId) throws Exception {
        ResponseEntity<String> statusResponse = getStatusRequest(courtListId);
        assertThat(statusResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        return parseResponse(statusResponse);
    }

    /** A JSON null or a missing field reads as null, not as the text "null". */
    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    /** POST + 200 + REQUESTED; returns new {@code courtListId}. */
    private UUID publishOnlinePublicExpectingRequested() throws Exception {
        UUID courtCentreId = UUID.randomUUID();
        ResponseEntity<String> publishResponse =
                postPublishRequest(createPublishRequestJson(courtCentreId, ONLINE_PUBLIC.toString()));
        assertThat(publishResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode publishBody = parseResponse(publishResponse);
        assertThat(publishBody.get("publishStatus").asText()).isEqualTo("REQUESTED");
        return UUID.fromString(publishBody.get("courtListId").asText());
    }

    private void postWireMockMapping(String mappingJson, String label) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = http.exchange(
                WIREMOCK_ADMIN_MAPPINGS,
                HttpMethod.POST,
                new HttpEntity<>(mappingJson, headers),
                String.class);
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("WireMock mapping failed (" + label + "): " + response.getStatusCode());
        }
        Thread.sleep(WIREMOCK_STUB_REGISTER_DELAY_MS);
    }

    private void addCathFailureStub() throws Exception {
        String mapping = """
            {
              "request": {
                "method": "POST",
                "urlPath": "%s"
              },
              "response": {
                "status": 500,
                "headers": {"Content-Type": "application/json"},
                "body": "{\\"error\\": \\"Internal Server Error\\"}"
              },
              "priority": 0
            }
            """.formatted(CATH_PUBLICATION_URL_PATH);
        postWireMockMapping(mapping, "CaTH failure");
    }

    /**
     * Stubs upstream to return a payload whose {@code startTime} is unparseable.
     * The transformer's {@code convertToIsoDateTime} returns {@code null} on
     * parse failure, so {@code sittingStart} ends up null in the document.
     * The required-field enforcement pass then injects {@code ""} for it, which
     * still fails the schema's strict ISO-timestamp {@code pattern} — giving us
     * a deterministic schema-validation failure that the sanitiser cannot
     * silently recover.
     */
    private void addSchemaInvalidPayloadStub() throws Exception {
        String mappingJson = """
            {
              "request": {
                "method": "GET",
                "urlPathPattern": "/progression-service/query/api/rest/progression/courtlistdata.*",
                "queryParameters": {"listId": {"equalTo": "ONLINE_PUBLIC"}}
              },
              "response": {
                "status": 200,
                "headers": {"Content-Type": "application/json"},
                "bodyFileName": "court-list-payload-public-schema-invalid.json"
              },
              "priority": 0
            }
            """;
        postWireMockMapping(mappingJson, "schema-invalid progression payload");
    }

    private void addDocumentGeneratorFailureStub() throws Exception {
        String mappingJson = """
            {
              "request": {
                "method": "POST",
                "urlPathPattern": "/systemdocgenerator-command-api/command/api/rest/systemdocgenerator/render"
              },
              "response": {
                "status": 500,
                "headers": {"Content-Type": "application/json"},
                "body": "{\\"error\\": \\"PDF generation failed\\"}"
              },
              "priority": 0
            }
            """;
        postWireMockMapping(mappingJson, "document-generator failure");
    }
}
