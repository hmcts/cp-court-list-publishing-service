package uk.gov.hmcts.cp.services.crown;

import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonArrayBuilder;
import jakarta.json.JsonObject;
import jakarta.json.JsonObjectBuilder;
import jakarta.json.JsonString;
import jakarta.json.JsonValue;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Masks restricted data in listing's crown list payload before it is rendered as a PDF, with the same rules
 * {@link CrownListTransformer} applies to the CaTH document. Listing flags restricted data with
 * {@code restrictFromCourtList} but leaves it in this payload, and the crown templates print every hearing,
 * defendant and offence they are given.
 *
 * <ul>
 *   <li>No hearing, sitting or court list is removed: every hearing listing returns is listed.</li>
 *   <li>A restricted party is masked: it is replaced by one that holds only {@code lastName} = the placeholder for its
 *   role ({@link MaskedPartyName}: "Defendant", "Applicant", "Respondent" or "Subject", in Welsh on a Welsh list).
 *   When a hearing has more than one masked defendant they are numbered in listing order ("Defendant 1",
 *   "Defendant 2"). A masked defendant has no offences. Nothing else of the party is kept: not their name, date of birth, address,
 *   counsel or charges.</li>
 *   <li>On a hearing with {@code restrictFromCourtList=true}, every party is masked, restricted or not.</li>
 *   <li>Restricted offences of the other defendants are removed, and so are parties with no name. A party is named by
 *   a first name, a last name or an organisation name: the crown templates print a company defendant's
 *   {@code organisationName}, so a company is kept (the CaTH document, whose schema only takes a person's name,
 *   leaves it out).</li>
 * </ul>
 *
 * <p>Everything else in the payload is passed on unchanged.
 */
@Slf4j
public final class CrownListRedactor {

    private static final String RESTRICT_FROM_COURT_LIST = "restrictFromCourtList";
    private static final String COURT_LISTS = "courtLists";
    private static final String SITTINGS = "sittings";
    private static final String HEARINGS = "hearings";
    private static final String DEFENDANTS = "defendants";
    private static final String OFFENCES = "offences";
    private static final String RESPONDENTS = "respondents";
    private static final String APPLICANT = "applicant";
    private static final String SUBJECT = "subject";
    private static final String LAST_NAME = "lastName";
    private static final String IS_WELSH = "isWelsh";
    private static final List<String> NAME_FIELDS = List.of("firstName", LAST_NAME, "organisationName");

    private CrownListRedactor() {
    }

    /** The payload with its restricted data masked or removed. */
    public static JsonObject redact(JsonObject payload) {
        Objects.requireNonNull(payload, "payload");
        Counter counter = new Counter(payload.get(IS_WELSH) == JsonValue.TRUE);
        JsonObject redacted = replaceArray(payload, COURT_LISTS, courtLists -> eachObject(courtLists,
                courtList -> replaceArray(courtList, SITTINGS, sittings -> eachObject(sittings,
                        sitting -> replaceArray(sitting, HEARINGS, hearings -> eachObject(hearings,
                                hearing -> redactHearing(hearing, counter)))))));
        if (counter.partiesMasked > 0) {
            log.info("Crown list document: {} restricted party name(s) masked", counter.partiesMasked);
        }
        return redacted;
    }

    private static JsonObject redactHearing(JsonObject hearing, Counter counter) {
        boolean hearingRestricted = isRestricted(hearing);
        JsonObject redacted = replaceArray(hearing, DEFENDANTS,
                defendants -> redactDefendants(defendants, hearingRestricted, counter));
        redacted = replaceArray(redacted, RESPONDENTS,
                respondents -> redactParties(respondents, MaskedPartyName.RESPONDENT, hearingRestricted, counter));
        redacted = redactParty(redacted, APPLICANT, MaskedPartyName.APPLICANT, hearingRestricted, counter);
        return redactParty(redacted, SUBJECT, MaskedPartyName.SUBJECT, hearingRestricted, counter);
    }

    private static JsonArray redactDefendants(JsonArray defendants, boolean hearingRestricted, Counter counter) {
        JsonArrayBuilder kept = Json.createArrayBuilder();
        long toMask = objects(defendants).stream()
                .filter(defendant -> hearingRestricted || isRestricted(defendant)).count();
        int number = 0;
        for (JsonObject defendant : objects(defendants)) {
            if (hearingRestricted || isRestricted(defendant)) {
                counter.partiesMasked++;
                String name = MaskedPartyName.DEFENDANT.text(counter.welsh, ++number, (int) toMask);
                kept.add(Json.createObjectBuilder().add(LAST_NAME, name).add(OFFENCES, Json.createArrayBuilder()));
            } else if (isNamed(defendant)) {
                kept.add(replaceArray(defendant, OFFENCES, CrownListRedactor::withoutRestricted));
            }
        }
        return kept.build();
    }

    private static JsonArray redactParties(JsonArray parties, MaskedPartyName role, boolean hearingRestricted,
                                           Counter counter) {
        JsonArrayBuilder kept = Json.createArrayBuilder();
        for (JsonValue value : parties) {
            if (!(value instanceof JsonObject party)) {
                kept.add(value);
            } else if (hearingRestricted || isRestricted(party)) {
                counter.partiesMasked++;
                kept.add(masked(role, counter.welsh));
            } else if (isNamed(party)) {
                kept.add(party);
            }
        }
        return kept.build();
    }

    /** The hearing with its single party under {@code key} masked, or left out when it has no name. */
    private static JsonObject redactParty(JsonObject hearing, String key, MaskedPartyName role,
                                          boolean hearingRestricted, Counter counter) {
        JsonObject party = object(hearing, key);
        if (party == null) {
            return hearing;
        }
        if (hearingRestricted || isRestricted(party)) {
            counter.partiesMasked++;
            return Json.createObjectBuilder(hearing).add(key, masked(role, counter.welsh)).build();
        }
        if (!isNamed(party)) {
            JsonObjectBuilder builder = Json.createObjectBuilder(hearing);
            builder.remove(key);
            return builder.build();
        }
        return hearing;
    }

    /** Only the placeholder name: nothing else of a restricted party reaches the templates or ONLINE_PUBLIC. */
    private static JsonObject masked(MaskedPartyName role, boolean welsh) {
        return Json.createObjectBuilder().add(LAST_NAME, role.text(welsh)).build();
    }

    private static JsonArray withoutRestricted(JsonArray values) {
        JsonArrayBuilder kept = Json.createArrayBuilder();
        for (JsonValue value : values) {
            if (!(value instanceof JsonObject object && isRestricted(object))) {
                kept.add(value);
            }
        }
        return kept.build();
    }

    /** Unlike in {@code CrownListTransformer}, an organisation name counts as a name: the crown templates print it. */
    private static boolean isNamed(JsonObject party) {
        boolean named = NAME_FIELDS.stream()
                .anyMatch(field -> party.get(field) instanceof JsonString name && !name.getString().isBlank());
        if (!named) {
            log.warn("Crown list document: party without a name left out");
        }
        return named;
    }

    private static boolean isRestricted(JsonObject object) {
        return object.get(RESTRICT_FROM_COURT_LIST) == JsonValue.TRUE;
    }

    // ---- JSON helpers ----------------------------------------------------------------------------------------

    /** The object with the array under {@code key} replaced; unchanged when there is no such array. */
    private static JsonObject replaceArray(JsonObject object, String key,
                                           UnaryOperator<JsonArray> replacement) {
        JsonArray array = array(object, key);
        if (array == null) {
            return object;
        }
        return Json.createObjectBuilder(object).add(key, replacement.apply(array)).build();
    }

    /** The array with every object in it replaced; values that are not objects are kept as they are. */
    private static JsonArray eachObject(JsonArray array, UnaryOperator<JsonObject> replacement) {
        JsonArrayBuilder builder = Json.createArrayBuilder();
        for (JsonValue value : array) {
            builder.add(value instanceof JsonObject object ? replacement.apply(object) : value);
        }
        return builder.build();
    }

    private static JsonArray array(JsonObject object, String key) {
        return object.get(key) instanceof JsonArray array ? array : null;
    }

    private static JsonObject object(JsonObject object, String key) {
        return object.get(key) instanceof JsonObject value ? value : null;
    }

    private static List<JsonObject> objects(JsonArray array) {
        return array == null ? List.of()
                : array.stream().filter(JsonObject.class::isInstance).map(JsonObject.class::cast).toList();
    }

    /** What one redaction masked, and the list's language. */
    private static final class Counter {
        private final boolean welsh;
        private int partiesMasked;

        Counter(boolean welsh) {
            this.welsh = welsh;
        }
    }
}
