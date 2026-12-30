package uk.gov.hmcts.cp.services.crown;

import jakarta.json.Json;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import uk.gov.hmcts.cp.config.ObjectMapperConfig;
import uk.gov.hmcts.cp.models.crown.CrownListPayload;

import java.io.StringReader;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CrownListRedactorTest {

    private static final String SITTING_DATE = "2026-06-09";

    @Test
    void removesRestrictedHearingsDefendantsOffencesAndParties() {
        JsonObject payload = payload(sitting("Court 2",
                hearing("T20260040", "\"restrictFromCourtList\":true", defendant("Ann", "Smith", false)),
                hearing("T20260041", "\"publicListNote\":\"note\"", defendant("Bob", "One", true), defendant("Cat", "Two", true)),
                application("APP20260042", "\"applicant\":" + party("Dee", "Three", true)),
                hearing("T20260043", null, defendant("Hidden", "Person", true),
                        "{\"firstName\":\"Shown\",\"lastName\":\"Person\",\"restrictFromCourtList\":false,\"offences\":["
                                + "{\"offenceCode\":\"SECRET01\",\"restrictFromCourtList\":true},"
                                + "{\"offenceCode\":\"OPEN01\",\"restrictFromCourtList\":false}]}"),
                application("APP20260044", "\"subject\":" + party("Eve", "Four", false)
                        + ",\"applicant\":" + party("Hidden", "Applicant", true)
                        + ",\"respondents\":[" + party("Hidden", "Respondent", true) + "," + party("Shown", "Respondent", false) + "]")));

        String redacted = CrownListRedactor.redact(payload).toString();

        assertThat(redacted)
                .doesNotContain("T20260040", "T20260041", "APP20260042", "Hidden", "SECRET01", "\"note\"")
                .contains("T20260043", "\"Shown\"", "OPEN01", "APP20260044", "Eve", "Shown\",\"lastName\":\"Respondent");
    }

    @Test
    void removesPartiesWithoutANameButKeepsACompanyDefendant() {
        JsonObject payload = payload(sitting("Court 2",
                hearing("T20260060", null, defendant("Ann", "Smith", false),
                        "{\"firstName\":\" \",\"restrictFromCourtList\":false,\"offences\":[{\"offenceCode\":\"NONAME01\"}]}",
                        "{\"organisationName\":\"Acme Haulage Ltd\",\"restrictFromCourtList\":false,\"offences\":[]}"),
                application("APP20260061", "\"subject\":" + party("Eve", "Four", false)
                        + ",\"applicant\":{\"restrictFromCourtList\":false}"
                        + ",\"respondents\":[{\"lastName\":\"\",\"respondentRef\":\"NAMELESSRESPONDENT\"}," + party("Shown", "Respondent", false) + "]")));

        JsonObject redacted = CrownListRedactor.redact(payload);

        assertThat(redacted.toString()).doesNotContain("NONAME01", "NAMELESSRESPONDENT")
                .contains("Ann", "Acme Haulage Ltd", "Eve", "Shown");
        JsonObject application = redacted.getJsonArray("courtLists").getJsonObject(0).getJsonArray("sittings")
                .getJsonObject(0).getJsonArray("hearings").getJsonObject(1);
        assertThat(application.containsKey("applicant")).as("applicant without a name").isFalse();
    }

    @Test
    void removesASittingAndACourtListLeftWithoutHearings() {
        JsonObject payload = payload(
                sitting("Court 1", hearing("T1", "\"restrictFromCourtList\":true", defendant("Ann", "Smith", false))),
                sitting("Court 2", hearing("T2", null, defendant("Bob", "Brown", false))));

        JsonObject redacted = CrownListRedactor.redact(payload);

        assertThat(redacted.getJsonArray("courtLists")).hasSize(1);
        assertThat(redacted.getJsonArray("courtLists").getJsonObject(0).getJsonArray("sittings")).hasSize(1);
        assertThat(redacted.toString()).doesNotContain("Court 1").contains("Court 2");

        JsonObject allRestricted = payload(
                sitting("Court 1", hearing("T1", "\"restrictFromCourtList\":true", defendant("Ann", "Smith", false))));
        assertThat(CrownListRedactor.redact(allRestricted).getJsonArray("courtLists")).isEmpty();
    }

    @Test
    void leavesAnUnrestrictedPayloadAndItsEmptySittingsAsTheyAre() {
        JsonObject payload = parse("{\"documentType\":\"FINAL\",\"isWelsh\":false,\"courtLists\":[{\"crestCourtSite\":{\"crestCourtId\":\"404\"},"
                + "\"sittings\":[{\"courtRoomName\":\"Court 3\",\"hearings\":[]}]}]}");
        JsonObject unrestricted = payload(sitting("Court 2", hearing("T2", null, defendant("Bob", "Brown", false))));

        assertThat(CrownListRedactor.redact(payload)).isEqualTo(payload);
        assertThat(CrownListRedactor.redact(unrestricted)).isEqualTo(unrestricted);
        JsonObject noCourtLists = parse("{\"isWelsh\":true}");
        assertThat(CrownListRedactor.redact(noCourtLists)).isEqualTo(noCourtLists);
    }

    /** The PDF must never show a case the CaTH list leaves out for a restriction. */
    @ParameterizedTest
    @EnumSource(value = CrownListType.class, mode = EnumSource.Mode.EXCLUDE, names = "ONLINE_PUBLIC")
    void keepsTheSameCasesAsTheCaTHList(CrownListType type) throws Exception {
        String json = payload(sitting("Court 2",
                hearing("T20260040", "\"restrictFromCourtList\":true", defendant("Ann", "Smith", false)),
                hearing("T20260041", null, defendant("Bob", "One", true)),
                application("APP20260042", "\"applicant\":" + party("Dee", "Three", true)),
                hearing("T20260043", null, defendant("Hidden", "Person", true), defendant("Shown", "Person", false),
                        "{\"lastName\":\" \",\"restrictFromCourtList\":false,\"offences\":[{\"offenceCode\":\"NONAME01\"}]}"),
                application("APP20260044", "\"subject\":" + party("Eve", "Four", false)))).toString();
        LocalDate date = LocalDate.parse(SITTING_DATE);
        LocalDate start = type.weekCommencing() ? date.minusDays(1) : date;
        LocalDate end = type.weekCommencing() ? start.plusDays(6) : date;
        CrownPublishRequest request = new CrownPublishRequest(UUID.randomUUID(), UUID.randomUUID(), type, start, end,
                "user-id", "404", null);

        String cath = new CrownListTransformer().transform(request, ObjectMapperConfig.getObjectMapper().readValue(json, CrownListPayload.class))
                .document().toString();
        String pdf = CrownListRedactor.redact(parse(json)).toString();

        for (String value : new String[] {"T20260040", "T20260041", "APP20260042", "T20260043", "APP20260044", "Hidden", "Shown", "NONAME01"}) {
            assertThat(pdf.contains(value)).as("%s in the PDF payload as in the CaTH list", value).isEqualTo(cath.contains(value));
        }
    }

    /** As above for a Crown Court's ONLINE_PUBLIC list, which CaTH gets from the redacted PDF payload. */
    @Test
    void keepsTheSameCasesAsTheOnlinePublicCaTHList() {
        JsonObject payload = payload(sitting("Court 2",
                hearing("T20260040", "\"restrictFromCourtList\":true", defendant("Ann", "Smith", false)),
                hearing("T20260041", null, defendant("Bob", "One", true)),
                application("APP20260042", "\"applicant\":" + party("Dee", "Three", true)),
                hearing("T20260043", null, defendant("Hidden", "Person", true), defendant("Shown", "Person", false),
                        "{\"lastName\":\" \",\"restrictFromCourtList\":false,\"offences\":[{\"offenceCode\":\"NONAME01\"}]}"),
                application("APP20260044", "\"subject\":" + party("Eve", "Four", false))));
        JsonObject redacted = CrownListRedactor.redact(payload);

        String cath = new CrownOnlinePublicTransformer().transform(redacted, LocalDate.parse(SITTING_DATE))
                .document().toString();
        String pdf = redacted.toString();

        for (String value : new String[] {"T20260040", "T20260041", "APP20260042", "T20260043", "APP20260044", "Hidden", "Shown"}) {
            assertThat(pdf.contains(value)).as("%s in the PDF payload as in the CaTH list", value).isEqualTo(cath.contains(value));
        }
    }

    // ---- payload builders ------------------------------------------------------------------------------------

    private static JsonObject payload(String... sittings) {
        return parse("{\"documentType\":\"FINAL\",\"isWelsh\":false,\"courtLists\":[{\"crestCourtSite\":"
                + "{\"crestCourtId\":\"404\",\"courtType\":\"CROWN\"},\"sittings\":[" + String.join(",", sittings) + "]}]}");
    }

    private static String sitting(String courtRoomName, String... hearings) {
        return "{\"sittingDate\":\"" + SITTING_DATE + "\",\"courtRoomName\":\"" + courtRoomName + "\",\"judiciary\":[],"
                + "\"hearings\":[" + String.join(",", hearings) + "]}";
    }

    private static String hearing(String caseReference, String extra, String... defendants) {
        return "{\"startTime\":\"" + SITTING_DATE + "T10:00:00\",\"restrictFromCourtList\":false,"
                + (extra == null ? "" : extra + ",")
                + "\"caseIdentifier\":{\"caseReference\":\"" + caseReference + "\"},"
                + "\"defendants\":[" + String.join(",", defendants) + "]}";
    }

    private static String application(String applicationReference, String parties) {
        return "{\"startTime\":\"" + SITTING_DATE + "T11:00:00\",\"restrictFromCourtList\":false,"
                + "\"applicationReference\":\"" + applicationReference + "\"," + parties + ",\"defendants\":[]}";
    }

    private static String defendant(String firstName, String lastName, boolean restricted) {
        return "{\"firstName\":\"" + firstName + "\",\"lastName\":\"" + lastName + "\",\"restrictFromCourtList\":"
                + restricted + ",\"offences\":[]}";
    }

    private static String party(String firstName, String lastName, boolean restricted) {
        return "{\"firstName\":\"" + firstName + "\",\"lastName\":\"" + lastName + "\",\"restrictFromCourtList\":" + restricted + "}";
    }

    private static JsonObject parse(String json) {
        try (JsonReader reader = Json.createReader(new StringReader(json))) {
            return reader.readObject();
        }
    }
}
