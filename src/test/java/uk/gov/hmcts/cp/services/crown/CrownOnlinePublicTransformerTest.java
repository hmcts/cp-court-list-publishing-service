package uk.gov.hmcts.cp.services.crown;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import uk.gov.hmcts.cp.config.ObjectMapperConfig;
import uk.gov.hmcts.cp.services.JsonSchemaValidatorService;
import uk.gov.hmcts.cp.services.PublicationSchema;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class CrownOnlinePublicTransformerTest {

    private static final ObjectMapper OBJECT_MAPPER = ObjectMapperConfig.getObjectMapper();
    private static final LocalDate DAY = LocalDate.of(2026, 6, 9);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-08T17:30:00Z"), ZoneOffset.UTC);

    private final CrownOnlinePublicTransformer transformer = new CrownOnlinePublicTransformer(CLOCK);

    @Test
    void listingExampleBecomesASchemaValidOnlinePublicDocument() throws IOException {
        JsonObject payload = CrownListRedactor.redact(read(resource("crown/listing-crown-list-payload.json")));

        CrownOnlinePublicTransformer.Result result = transformer.transform(payload, DAY);

        assertThat(result.hearingsListed()).isEqualTo(2);
        String json = OBJECT_MAPPER.writeValueAsString(result.document());
        assertThatCode(() -> new JsonSchemaValidatorService().validate(json, PublicationSchema.ONLINE_PUBLIC))
                .doesNotThrowAnyException();
    }

    @Test
    void mapsTheDaysSittingsHearingsAndParties() throws IOException {
        JsonNode document = document(transformer.transform(read(PAYLOAD), DAY));

        assertThat(document.at("/document/publicationDate").asText()).isEqualTo("2026-06-08T17:30:00.000Z");
        assertThat(document.at("/venue/venueAddress/line").toString())
                .isEqualTo("[\"Cardiff Crown Court\",\"2 Park Street\",\"Cardiff\"]");
        assertThat(document.at("/venue/venueAddress/postCode").asText()).isEqualTo("CF10 1ET");

        JsonNode courtRooms = document.at("/courtLists/0/courtHouse/courtRoom");
        assertThat(courtRooms).hasSize(1);
        JsonNode courtRoom = courtRooms.get(0);
        assertThat(courtRoom.at("/courtRoomName").asText()).isEqualTo("Court Room 1");

        JsonNode session = courtRoom.at("/session/0");
        assertThat(session.at("/judiciary/0/johKnownAs").asText()).isEqualTo("Recorder Evans");
        assertThat(session.at("/judiciary/0/isPresiding").asBoolean()).isFalse();
        assertThat(session.at("/judiciary/1/johKnownAs").asText()).isEqualTo("His Honour Judge Williams");
        assertThat(session.at("/judiciary/1/isPresiding").asBoolean()).isTrue();

        // 10:00 and 14:00 in June (BST) are 09:00 and 13:00 UTC; the two 10:00 hearings share a sitting
        JsonNode sittings = session.at("/sittings");
        assertThat(sittings).hasSize(2);
        assertThat(sittings.at("/0/sittingStart").asText()).isEqualTo("2026-06-09T09:00:00.000Z");
        assertThat(sittings.at("/0/hearing")).hasSize(2);
        assertThat(sittings.at("/1/sittingStart").asText()).isEqualTo("2026-06-09T13:00:00.000Z");

        JsonNode trial = sittings.at("/0/hearing/0");
        assertThat(trial.at("/hearingType").asText()).isEqualTo("Trial");
        assertThat(trial.at("/case")).hasSize(2);
        assertThat(trial.at("/case/0/caseUrn").asText()).isEqualTo("T20260002");
        assertThat(trial.at("/case/0/party/0/partyRole").asText()).isEqualTo("DEFENDANT");
        assertThat(trial.at("/case/0/party/0/individualDetails/individualForenames").asText()).isEqualTo("Dafydd");
        assertThat(trial.at("/case/0/party/0/individualDetails/individualSurname").asText()).isEqualTo("Jones");
        assertThat(trial.at("/case/0/party/0/offence/0/offenceTitle").asText()).isEqualTo("Theft");
        assertThat(trial.at("/case/0/party/0/offence/1/offenceTitle").asText()).isEqualTo("Burglary");
        assertThat(trial.at("/case/0/party/1/partyRole").asText()).isEqualTo("PROSECUTING_AUTHORITY");
        assertThat(trial.at("/case/0/party/1/organisationDetails/organisationName").asText())
                .isEqualTo("Crown Prosecution Service");
        assertThat(trial.at("/case/1/party/0/organisationDetails/organisationName").asText()).isEqualTo("Acme Ltd");
        assertThat(trial.at("/case/1/party/0/individualDetails").isMissingNode()).isTrue();

        JsonNode application = sittings.at("/1/hearing/0/application/0");
        assertThat(sittings.at("/1/hearing/0/case")).isEmpty();
        assertThat(application.at("/applicationReference").asText()).isEqualTo("APP20260002");
        assertThat(application.at("/applicationType").asText()).isEqualTo("Application");
        assertThat(application.at("/party/0/partyRole").asText()).isEqualTo("APPLICANT");
        assertThat(application.at("/party/1/partyRole").asText()).isEqualTo("RESPONDENT");
        assertThat(application.at("/party/2/partyRole").asText()).isEqualTo("SUBJECT");
        assertThat(application.at("/party/2/subject").asBoolean()).isTrue();
    }

    @Test
    void sendsTheApplicationsOwnTypeWhenListingSendsIt() throws IOException {
        String payload = PAYLOAD.replace("\"applicationReference\": \"APP20260002\",",
                "\"applicationReference\": \"APP20260002\", \"applicationType\": \"Application to vary bail conditions\",");

        JsonNode application = document(transformer.transform(read(payload), DAY))
                .at("/courtLists/0/courtHouse/courtRoom/0/session/0/sittings/1/hearing/0");

        assertThat(application.at("/application/0/applicationType").asText()).isEqualTo("Application to vary bail conditions");
        assertThat(application.at("/hearingType").asText()).isEqualTo("Application");
    }

    @Test
    void sendsTheReportingRestrictionsOnADefendantsOffences() throws IOException {
        JsonNode cases = document(transformer.transform(read(PAYLOAD), DAY))
                .at("/courtLists/0/courtHouse/courtRoom/0/session/0/sittings/0/hearing/0/case");
        String labels = "[\"Reporting restriction: Victim anonymity\",\"Section 45 order\"]";

        JsonNode restricted = cases.get(0);
        assertThat(restricted.at("/reportingRestriction").asBoolean()).isTrue();
        assertThat(restricted.at("/reportingRestrictionDetails").toString()).isEqualTo(labels);
        assertThat(restricted.at("/party/0/offence/0/reportingRestriction").asBoolean()).isTrue();
        assertThat(restricted.at("/party/0/offence/0/reportingRestrictionDetails").toString()).isEqualTo(labels);

        JsonNode open = cases.get(1);
        assertThat(open.at("/reportingRestriction").asBoolean()).isFalse();
        assertThat(open.at("/reportingRestrictionDetails").isMissingNode()).isTrue();
    }

    // The redactor masks a restricted defendant, so ONLINE_PUBLIC lists them as "Defendant" with no offences
    @Test
    void aRestrictedDefendantIsListedMasked() throws IOException {
        String payload = PAYLOAD.replace("{ \"firstName\": \"Dafydd\", \"lastName\": \"Jones\",",
                "{ \"firstName\": \"Dafydd\", \"lastName\": \"Jones\", \"restrictFromCourtList\": true,");

        JsonNode document = document(transformer.transform(CrownListRedactor.redact(read(payload)), DAY));
        JsonNode cases = document.at("/courtLists/0/courtHouse/courtRoom/0/session/0/sittings/0/hearing/0/case");

        assertThat(document.toString()).doesNotContain("Dafydd", "Jones", "Theft", "Burglary");
        JsonNode masked = cases.get(0).at("/party/0");
        assertThat(masked.at("/individualDetails/individualSurname").asText()).isEqualTo("Defendant");
        assertThat(masked.at("/individualDetails/individualForenames").isMissingNode()).isTrue();
        assertThat(masked.at("/offence").isMissingNode()).isTrue();
        assertThat(cases.get(0).at("/reportingRestriction").asBoolean()).isFalse();
        assertThat(cases.get(1).at("/party/0/organisationDetails/organisationName").asText()).isEqualTo("Acme Ltd");
    }

    @Test
    void listingExampleKeepsItsReportingRestriction() throws IOException {
        JsonObject payload = CrownListRedactor.redact(read(resource("crown/listing-crown-list-payload.json")));

        String json = OBJECT_MAPPER.writeValueAsString(transformer.transform(payload, DAY).document());

        assertThat(json).contains("\"reportingRestriction\":true", "Reporting restriction: Victim anonymity");
    }

    @Test
    void theFirstBenchChairmanPresides() throws IOException {
        String payload = PAYLOAD.replace("{ \"judiciaryName\": \"Recorder Evans\" }",
                "{ \"judiciaryName\": \"Recorder Evans\", \"isBenchChairman\": true }");

        JsonNode judiciary = document(transformer.transform(read(payload), DAY))
                .at("/courtLists/0/courtHouse/courtRoom/0/session/0/judiciary");

        assertThat(judiciary.at("/0/isPresiding").asBoolean()).isTrue();
        assertThat(judiciary.at("/1/isPresiding").asBoolean()).isFalse();
    }

    @Test
    void theFirstJudgePresidesWithoutABenchChairman() throws IOException {
        String payload = PAYLOAD.replace(", \"isBenchChairman\": true", "");

        JsonNode judiciary = document(transformer.transform(read(payload), DAY))
                .at("/courtLists/0/courtHouse/courtRoom/0/session/0/judiciary");

        assertThat(judiciary.at("/0/isPresiding").asBoolean()).isTrue();
        assertThat(judiciary.at("/1/isPresiding").asBoolean()).isFalse();
    }

    @Test
    void leavesOutOtherDaysAndHearingsWithoutACaseOrApplication() throws IOException {
        CrownOnlinePublicTransformer.Result result = transformer.transform(read(PAYLOAD), DAY);

        assertThat(result.hearingsListed()).isEqualTo(4);
        assertThat(OBJECT_MAPPER.writeValueAsString(result.document()))
                .doesNotContain("T20260099", "Court Room 2", "No reference");
        assertThat(CrownOnlinePublicTransformer.countHearings(read(PAYLOAD))).isEqualTo(6);
    }

    @Test
    void aHearingWithoutAStartTimeIsListedLastInTheRoomsLastStartTime() throws IOException {
        JsonNode sittings = document(transformer.transform(read(PAYLOAD), DAY))
                .at("/courtLists/0/courtHouse/courtRoom/0/session/0/sittings");

        assertThat(sittings).hasSize(2);
        assertThat(sittings.at("/1/sittingStart").asText()).isEqualTo("2026-06-09T13:00:00.000Z");
        assertThat(sittings.at("/1/hearing")).hasSize(2);
        assertThat(sittings.at("/1/hearing/0/application/0/applicationReference").asText()).isEqualTo("APP20260002");
        assertThat(sittings.at("/1/hearing/1/case/0/caseUrn").asText()).isEqualTo("T20260098");
    }

    @Test
    void aCourtRoomWithNoReadableStartTimeIsLeftOut() {
        String payload = sittingsPayload(sitting("Court 1", "[]", hearing("T1", null)),
                sitting("Court 2", "[]", hearing("T2", "2026-06-09T10:00:00")));

        CrownOnlinePublicTransformer.Result result = transformer.transform(read(payload), DAY);

        assertThat(result.hearingsListed()).isEqualTo(1);
        assertThat(result.document().getCourtLists().get(0).getCourtHouse().getCourtRoom())
                .extracting(room -> room.getCourtRoomName()).containsExactly("Court 2");
    }

    @Test
    void startTimesAreInTimeOrder() throws IOException {
        String payload = sittingsPayload(sitting("Court 1", "[]",
                hearing("T3", "2026-06-09T14:00:00"), hearing("T1", "2026-06-09T09:30:00"), hearing("T2", "11:00")));

        JsonNode sittings = document(transformer.transform(read(payload), DAY))
                .at("/courtLists/0/courtHouse/courtRoom/0/session/0/sittings");

        assertThat(sittings.findValuesAsText("sittingStart")).containsExactly(
                "2026-06-09T08:30:00.000Z", "2026-06-09T10:00:00.000Z", "2026-06-09T13:00:00.000Z");
        assertThat(sittings.findValuesAsText("caseUrn")).containsExactly("T1", "T2", "T3");
    }

    @Test
    void aCourtRoomWithMoreThanOneSittingIsListedOnce() throws IOException {
        String judge = "{ \"judiciaryName\": \"HHJ Price\" }";
        String payload = sittingsPayload(
                sitting("Court 1", "[" + judge + "]", hearing("T2", "2026-06-09T14:00:00")),
                sitting("Court 3", "[]", hearing("T3", "2026-06-09T10:00:00")),
                sitting("Court 1", "[" + judge + ", { \"judiciaryName\": \"Recorder Lee\" }]",
                        hearing("T1", "2026-06-09T10:00:00")));

        JsonNode courtRooms = document(transformer.transform(read(payload), DAY)).at("/courtLists/0/courtHouse/courtRoom");

        assertThat(courtRooms.findValuesAsText("courtRoomName")).containsExactly("Court 1", "Court 3");
        JsonNode court1 = courtRooms.get(0).at("/session/0");
        assertThat(court1.at("/judiciary").findValuesAsText("johKnownAs")).containsExactly("HHJ Price", "Recorder Lee");
        assertThat(court1.at("/sittings").findValuesAsText("caseUrn")).containsExactly("T1", "T2");
    }

    @Test
    void aDayWithoutHearingsHasNoCourtLists() throws IOException {
        CrownOnlinePublicTransformer.Result result = transformer.transform(read(PAYLOAD), DAY.plusDays(7));

        assertThat(result.hearingsListed()).isZero();
        assertThat(result.document().getCourtLists()).isEmpty();
        String json = OBJECT_MAPPER.writeValueAsString(result.document());
        assertThatCode(() -> new JsonSchemaValidatorService().validate(json, PublicationSchema.ONLINE_PUBLIC))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource({
            "2026-06-09T10:00:00, 2026-06-09, 2026-06-09T09:00:00.000Z",
            "2026-12-14T10:00:00, 2026-12-14, 2026-12-14T10:00:00.000Z",
            "2026-06-09T09:00:00Z, 2026-06-09, 2026-06-09T09:00:00.000Z",
            "10:00, 2026-06-09, 2026-06-09T09:00:00.000Z"})
    void startTimesAreUkTimesSentInUtc(String startTime, LocalDate day, String expected) {
        assertThat(CrownOnlinePublicTransformer.sittingStart(startTime, day)).contains(expected);
    }

    @ParameterizedTest
    @CsvSource(value = {"NULL", "' '", "ten am"}, nullValues = "NULL")
    void aStartTimeThatCannotBeReadHasNoSittingStart(String startTime) {
        assertThat(CrownOnlinePublicTransformer.sittingStart(startTime, DAY)).isEmpty();
    }

    private static String sittingsPayload(String... sittings) {
        return "{\"courtLists\":[{\"sittings\":[" + String.join(",", sittings) + "]}]}";
    }

    private static String sitting(String courtRoomName, String judiciary, String... hearings) {
        return "{\"sittingDate\":\"" + DAY + "\",\"courtRoomName\":\"" + courtRoomName + "\",\"judiciary\":"
                + judiciary + ",\"hearings\":[" + String.join(",", hearings) + "]}";
    }

    private static String hearing(String caseReference, String startTime) {
        return "{" + (startTime == null ? "" : "\"startTime\":\"" + startTime + "\",")
                + "\"caseIdentifier\":{\"caseReference\":\"" + caseReference + "\"},"
                + "\"defendants\":[{\"firstName\":\"Ann\",\"lastName\":\"Smith\"}]}";
    }

    private static JsonNode document(CrownOnlinePublicTransformer.Result result) throws IOException {
        return OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(result.document()));
    }

    private static JsonObject read(String json) {
        try (JsonReader reader = Json.createReader(new StringReader(json))) {
            return reader.readObject();
        }
    }

    private String resource(String name) throws IOException {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static final String PAYLOAD = """
            {
              "isWelsh": false,
              "courtLists": [{
                "crestCourtSite": {
                  "courtCentreAddress1": "Cardiff Crown Court",
                  "courtCentreAddress2": "2 Park Street",
                  "courtCentreAddress3": " ",
                  "courtCentreAddress4": "Cardiff",
                  "courtCentrePostcode": "CF10 1ET"
                },
                "sittings": [
                  {
                    "sittingDate": "2026-06-09",
                    "courtRoomName": "Court Room 1",
                    "judiciary": [
                      { "judiciaryName": "Recorder Evans" },
                      { "judiciaryName": "His Honour Judge Williams", "isBenchChairman": true }
                    ],
                    "hearings": [
                      {
                        "startTime": "2026-06-09T10:00:00",
                        "hearingType": { "description": "Trial" },
                        "caseIdentifier": { "caseReference": "T20260002" },
                        "prosecutor": { "organisationName": "Crown Prosecution Service" },
                        "defendants": [
                          { "firstName": "Dafydd", "lastName": "Jones",
                            "offences": [
                              { "statementOfOffence": { "title": "Theft" },
                                "reportingRestrictions": [{ "label": "Reporting restriction: Victim anonymity" }] },
                              { "statementOfOffence": { "title": "Burglary" },
                                "reportingRestrictions": [{ "label": "Reporting restriction: Victim anonymity" },
                                                          { "label": "Section 45 order" }] }
                            ] },
                          { "organisationName": "Acme Ltd" }
                        ]
                      },
                      {
                        "startTime": "2026-06-09T10:00:00",
                        "hearingType": { "description": "Mention" },
                        "caseIdentifier": { "caseReference": "T20260003" },
                        "defendants": [{ "firstName": "Ann", "lastName": "Smith" }]
                      },
                      {
                        "hearingType": { "description": "No start time" },
                        "caseIdentifier": { "caseReference": "T20260098" },
                        "defendants": [{ "firstName": "Dan", "lastName": "White" }]
                      },
                      {
                        "startTime": "2026-06-09T12:00:00",
                        "hearingType": { "description": "No reference" },
                        "defendants": [{ "firstName": "Bob", "lastName": "Brown" }]
                      },
                      {
                        "startTime": "2026-06-09T14:00:00",
                        "hearingType": { "description": "Application" },
                        "applicationReference": "APP20260002",
                        "caseIdentifier": { "caseReference": "APP20260002" },
                        "applicant": { "firstName": "Sian", "lastName": "Morgan" },
                        "respondents": [{ "organisationName": "Crown Prosecution Service" }],
                        "subject": { "firstName": "Gareth", "lastName": "Hughes" }
                      }
                    ]
                  },
                  {
                    "sittingDate": "2026-06-10",
                    "courtRoomName": "Court Room 2",
                    "hearings": [{
                      "startTime": "2026-06-10T10:00:00",
                      "caseIdentifier": { "caseReference": "T20260099" },
                      "defendants": [{ "firstName": "Cat", "lastName": "Green" }]
                    }]
                  }
                ]
              }]
            }
            """;
}
