package uk.gov.hmcts.cp.services.crown;

import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import jakarta.json.JsonValue;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import uk.gov.hmcts.cp.models.transformed.CourtListDocument;
import uk.gov.hmcts.cp.models.transformed.schema.AddressSchema;
import uk.gov.hmcts.cp.models.transformed.schema.Application;
import uk.gov.hmcts.cp.models.transformed.schema.CaseSchema;
import uk.gov.hmcts.cp.models.transformed.schema.CourtHouse;
import uk.gov.hmcts.cp.models.transformed.schema.CourtList;
import uk.gov.hmcts.cp.models.transformed.schema.CourtRoomSchema;
import uk.gov.hmcts.cp.models.transformed.schema.DocumentSchema;
import uk.gov.hmcts.cp.models.transformed.schema.HearingSchema;
import uk.gov.hmcts.cp.models.transformed.schema.IndividualDetails;
import uk.gov.hmcts.cp.models.transformed.schema.Judiciary;
import uk.gov.hmcts.cp.models.transformed.schema.OffenceSchema;
import uk.gov.hmcts.cp.models.transformed.schema.OrganisationDetails;
import uk.gov.hmcts.cp.models.transformed.schema.Party;
import uk.gov.hmcts.cp.models.transformed.schema.SessionSchema;
import uk.gov.hmcts.cp.models.transformed.schema.Sitting;
import uk.gov.hmcts.cp.models.transformed.schema.Venue;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Builds the CaTH online public list ({@code MAGISTRATES_PUBLIC_LIST}, {@code online-public-court-list-schema.json})
 * of a Crown Court from listing's daily list payload, the payload the list's PDF is rendered from. The payload must
 * already have been through {@link CrownListRedactor}: restricted parties are already masked and restricted offences
 * and parties with no name removed, so they are not looked at again here.
 *
 * <ul>
 *   <li>Only the sittings on the list's day are used.</li>
 *   <li>Each court room is listed once, with one session, even when listing returns more than one sitting for it:
 *   the judiciary of its sittings (the bench chairman, or else the first judge, presides), and its hearings grouped
 *   by start time, earliest first. Start times are UK wall-clock times and are sent in UTC, as for a magistrates'
 *   court. A hearing without a readable start time is listed last, in the room's last start time; a room with no
 *   readable start time at all is left out (and logged), as the schema requires one.</li>
 *   <li>A case hearing has one case per defendant: name or organisation, offence titles, and the prosecutor. The
 *   labels of the defendant's offences' {@code reportingRestrictions} are the case's and each offence's reporting
 *   restriction details, as on a magistrates' court's online public list. An application hearing
 *   ({@code applicationReference}) has one application with its type ({@code applicationType}, or the hearing type
 *   while listing does not send one), applicant, respondents and subject. A hearing with
 *   neither, a court room left without hearings, and an empty list are left out.</li>
 *   <li>The venue address is the first court site's address.</li>
 * </ul>
 */
@Component
@Slf4j
public class CrownOnlinePublicTransformer {

    private static final ZoneId COURT_TIME_ZONE = ZoneId.of("Europe/London");
    private static final DateTimeFormatter CATH_DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");
    private static final String COURT_LISTS = "courtLists";
    private static final String SITTINGS = "sittings";
    private static final String HEARINGS = "hearings";

    private final Clock clock;

    public CrownOnlinePublicTransformer() {
        this(Clock.systemUTC());
    }

    CrownOnlinePublicTransformer(Clock clock) {
        this.clock = clock;
    }

    /**
     * @param document         the CaTH document
     * @param hearingsListed   hearings in the document
     */
    public record Result(CourtListDocument document, int hearingsListed) {
    }

    /** The online public document for {@code day} from the redacted payload. */
    public Result transform(JsonObject payload, LocalDate day) {
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(day, "day");
        // listing can return more than one sitting for a room (morning and afternoon): CaTH shows the room once
        Map<String, List<JsonObject>> sittingsByRoom = new LinkedHashMap<>();
        for (JsonObject courtList : objects(payload, COURT_LISTS)) {
            for (JsonObject sitting : objects(courtList, SITTINGS)) {
                if (day.toString().equals(string(sitting, "sittingDate"))) {
                    sittingsByRoom.computeIfAbsent(string(sitting, "courtRoomName"), room -> new ArrayList<>()).add(sitting);
                }
            }
        }
        List<CourtRoomSchema> courtRooms = new ArrayList<>();
        int hearingsListed = 0;
        for (Map.Entry<String, List<JsonObject>> room : sittingsByRoom.entrySet()) {
            List<JsonObject> roomSittings = room.getValue();
            List<Sitting> sittings = sittings(room.getKey(), roomSittings, day);
            if (sittings.isEmpty()) {
                continue;
            }
            hearingsListed += sittings.stream().mapToInt(s -> s.getHearing().size()).sum();
            courtRooms.add(CourtRoomSchema.builder()
                    .courtRoomName(room.getKey())
                    .session(List.of(SessionSchema.builder()
                            .judiciary(judiciary(roomSittings.stream().flatMap(s -> objects(s, "judiciary").stream()).toList()))
                            .sittings(sittings)
                            .build()))
                    .build());
        }

        List<CourtList> courtLists = courtRooms.isEmpty() ? List.of()
                : List.of(CourtList.builder().courtHouse(CourtHouse.builder().courtRoom(courtRooms).build()).build());
        CourtListDocument document = CourtListDocument.builder()
                .document(DocumentSchema.builder().publicationDate(OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC)
                        .format(CATH_DATE_TIME)).build())
                .venue(Venue.builder().venueAddress(venueAddress(payload)).build())
                .courtLists(courtLists)
                .build();
        return new Result(document, hearingsListed);
    }

    /** Every hearing in the payload, on any day, as {@link CrownListTransformer.Result#hearingsInPayload()} counts. */
    public static int countHearings(JsonObject payload) {
        int count = 0;
        for (JsonObject courtList : objects(payload, COURT_LISTS)) {
            for (JsonObject sitting : objects(courtList, SITTINGS)) {
                count += objects(sitting, HEARINGS).size();
            }
        }
        return count;
    }

    // ---- sittings ------------------------------------------------------------------------------------------------

    /**
     * The room's hearings grouped by start time, earliest first. A hearing without a readable start time is listed
     * after the timed ones, in the last start time's group, as the PDDA lists and the PDF list it last. A room in
     * which no hearing has a readable start time is left out (the schema requires one), and logged.
     */
    private List<Sitting> sittings(String courtRoomName, List<JsonObject> roomSittings, LocalDate day) {
        // the UTC times all have the same format, so their text order is their time order
        TreeMap<String, List<HearingSchema>> byStart = new TreeMap<>();
        List<HearingSchema> untimed = new ArrayList<>();
        for (JsonObject sitting : roomSittings) {
            for (JsonObject hearing : objects(sitting, HEARINGS)) {
                HearingSchema schema = hearing(hearing);
                if (schema == null) {
                    continue;
                }
                Optional<String> start = sittingStart(string(hearing, "startTime"), day);
                if (start.isPresent()) {
                    byStart.computeIfAbsent(start.get(), key -> new ArrayList<>()).add(schema);
                } else {
                    untimed.add(schema);
                }
            }
        }
        if (byStart.isEmpty()) {
            if (!untimed.isEmpty()) {
                log.warn("Crown online public list: court room {} left out, none of its {} hearings has a readable "
                        + "start time", safe(courtRoomName), untimed.size());
            }
            return List.of();
        }
        byStart.lastEntry().getValue().addAll(untimed);
        List<Sitting> sittings = new ArrayList<>();
        byStart.forEach((start, hearings) -> sittings.add(Sitting.builder().sittingStart(start).hearing(hearings).build()));
        return sittings;
    }

    private static String safe(String value) {
        return value == null ? null : value.replace("\n", "").replace("\r", "");
    }

    /**
     * The hearing's start on {@code day} in UTC, read as {@link CrownListTransformer#startTime} reads it (UK
     * wall-clock time, or a time with an offset); empty when listing sent none or one that cannot be read.
     */
    static Optional<String> sittingStart(String startTime, LocalDate day) {
        return CrownListTransformer.startTime(startTime).map(time -> sittingStart(day, time));
    }

    private static String sittingStart(LocalDate day, LocalTime time) {
        return day.atTime(time).atZone(COURT_TIME_ZONE).withZoneSameInstant(ZoneOffset.UTC).format(CATH_DATE_TIME);
    }

    /**
     * The room's judges, each once (a judge sitting in more than one of the room's sittings); the first bench
     * chairman presides, or the first judge when there is none.
     */
    private static List<Judiciary> judiciary(List<JsonObject> judges) {
        List<String> names = new ArrayList<>();
        int presiding = -1;
        for (JsonObject judge : judges) {
            String name = string(judge, "judiciaryName");
            if (name == null || names.contains(name)) {
                continue;
            }
            if (presiding < 0 && judge.getBoolean("isBenchChairman", false)) {
                presiding = names.size();
            }
            names.add(name);
        }
        if (presiding < 0) {
            presiding = 0;
        }
        List<Judiciary> judiciary = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            judiciary.add(Judiciary.builder().johKnownAs(names.get(i)).isPresiding(i == presiding).build());
        }
        return judiciary;
    }

    // ---- hearings ------------------------------------------------------------------------------------------------

    private static HearingSchema hearing(JsonObject hearing) {
        String hearingType = string(object(hearing, "hearingType"), "description");
        String applicationReference = string(hearing, "applicationReference");
        if (applicationReference != null) {
            // the court application's own type, as the magistrates' list sends it; listing's daily list payload
            // does not carry it yet, and until it does the hearing type (e.g. "Application") stands in for it
            String applicationType = Optional.ofNullable(string(hearing, "applicationType")).orElse(hearingType);
            return HearingSchema.builder()
                    .hearingType(hearingType)
                    .caseList(List.of())
                    .channel(new ArrayList<>())
                    .application(List.of(application(hearing, applicationReference, applicationType)))
                    .build();
        }
        String caseUrn = string(object(hearing, "caseIdentifier"), "caseReference");
        List<CaseSchema> cases = caseUrn == null ? List.of() : cases(hearing, caseUrn);
        if (cases.isEmpty()) {
            return null;
        }
        return HearingSchema.builder()
                .hearingType(hearingType)
                .caseList(cases)
                .channel(new ArrayList<>())
                .application(List.of())
                .build();
    }

    private static List<CaseSchema> cases(JsonObject hearing, String caseUrn) {
        Party prosecutor = prosecutor(string(object(hearing, "prosecutor"), "organisationName"));
        List<CaseSchema> cases = new ArrayList<>();
        for (JsonObject defendant : objects(hearing, "defendants")) {
            Party party = party(defendant, "DEFENDANT", false);
            if (party == null) {
                continue;
            }
            List<JsonObject> defendantOffences = objects(defendant, "offences");
            List<String> restrictions = reportingRestrictions(defendantOffences);
            List<OffenceSchema> offences = offences(defendantOffences, restrictions);
            party.setOffence(offences.isEmpty() ? null : offences);
            List<Party> parties = new ArrayList<>();
            parties.add(party);
            if (prosecutor != null) {
                parties.add(prosecutor);
            }
            cases.add(CaseSchema.builder()
                    .caseUrn(caseUrn)
                    .reportingRestriction(!restrictions.isEmpty())
                    .reportingRestrictionDetails(restrictions.isEmpty() ? null : restrictions)
                    .party(parties)
                    .build());
        }
        return cases;
    }

    private static Application application(JsonObject hearing, String applicationReference, String applicationType) {
        List<Party> parties = new ArrayList<>();
        addIfNotNull(parties, party(object(hearing, "applicant"), "APPLICANT", false));
        for (JsonObject respondent : objects(hearing, "respondents")) {
            addIfNotNull(parties, party(respondent, "RESPONDENT", false));
        }
        addIfNotNull(parties, party(object(hearing, "subject"), "SUBJECT", true));
        return Application.builder()
                .applicationReference(applicationReference)
                .applicationType(applicationType)
                .party(parties.isEmpty() ? null : parties)
                .build();
    }

    /** A person or organisation party; null when it has no name. */
    private static Party party(JsonObject source, String role, boolean subject) {
        if (source == null) {
            return null;
        }
        String firstName = string(source, "firstName");
        String lastName = string(source, "lastName");
        String organisationName = string(source, "organisationName");
        if (firstName == null && lastName == null && organisationName == null) {
            return null;
        }
        return Party.builder()
                .partyRole(role)
                .individualDetails(firstName == null && lastName == null ? null
                        : IndividualDetails.builder().individualForenames(firstName).individualSurname(lastName).build())
                .organisationDetails(organisationName == null ? null
                        : OrganisationDetails.builder().organisationName(organisationName).build())
                .subject(subject)
                .build();
    }

    private static Party prosecutor(String organisationName) {
        return organisationName == null ? null : Party.builder()
                .partyRole("PROSECUTING_AUTHORITY")
                .organisationDetails(OrganisationDetails.builder().organisationName(organisationName).build())
                .build();
    }

    /**
     * The defendant's offences, each with the defendant's reporting restriction details, as the magistrates' online
     * public list sends them.
     */
    private static List<OffenceSchema> offences(List<JsonObject> offences, List<String> restrictions) {
        List<OffenceSchema> result = new ArrayList<>();
        for (JsonObject offence : offences) {
            String title = string(object(offence, "statementOfOffence"), "title");
            if (title != null) {
                result.add(OffenceSchema.builder()
                        .offenceTitle(title)
                        .reportingRestriction(!restrictions.isEmpty())
                        .reportingRestrictionDetails(restrictions.isEmpty() ? null : restrictions)
                        .build());
            }
        }
        return result;
    }

    /** The distinct labels of the reporting restrictions on the defendant's offences, in order. */
    private static List<String> reportingRestrictions(List<JsonObject> offences) {
        Set<String> labels = new LinkedHashSet<>();
        for (JsonObject offence : offences) {
            for (JsonObject restriction : objects(offence, "reportingRestrictions")) {
                addIfNotNull(labels, string(restriction, "label"));
            }
        }
        return List.copyOf(labels);
    }

    // ---- venue ---------------------------------------------------------------------------------------------------

    private static AddressSchema venueAddress(JsonObject payload) {
        List<JsonObject> courtLists = objects(payload, COURT_LISTS);
        JsonObject site = courtLists.isEmpty() ? null : object(courtLists.get(0), "crestCourtSite");
        List<String> lines = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            addIfNotNull(lines, string(site, "courtCentreAddress" + i));
        }
        String postcode = string(site, "courtCentrePostcode");
        return AddressSchema.builder().line(lines).postCode(postcode == null ? "" : postcode).build();
    }

    // ---- JSON helpers ----------------------------------------------------------------------------------------------

    private static <T> void addIfNotNull(Collection<T> values, T value) {
        if (value != null) {
            values.add(value);
        }
    }

    /** The trimmed string value, or null when it is missing, not a string, or blank. */
    private static String string(JsonObject object, String key) {
        if (object == null || !(object.get(key) instanceof jakarta.json.JsonString value)) {
            return null;
        }
        String trimmed = value.getString().trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static JsonObject object(JsonObject object, String key) {
        return object != null && object.get(key) instanceof JsonObject value ? value : null;
    }

    private static List<JsonObject> objects(JsonObject object, String key) {
        if (object == null || !(object.get(key) instanceof JsonArray array)) {
            return List.of();
        }
        List<JsonObject> result = new ArrayList<>();
        for (JsonValue value : array) {
            if (value instanceof JsonObject item) {
                result.add(item);
            }
        }
        return result;
    }
}
