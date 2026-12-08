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
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * Removes restricted data from listing's crown list payload before it is rendered as a PDF, with the same rules
 * {@link CrownListTransformer} applies to the CaTH document. Listing flags restricted data with
 * {@code restrictFromCourtList} but does not remove it from this payload, and the crown templates print every
 * hearing, defendant and offence they are given.
 *
 * <ul>
 *   <li>A hearing with {@code restrictFromCourtList=true} is removed.</li>
 *   <li>A hearing whose defendants are all restricted is removed; for an application hearing without defendants,
 *   one whose subject (or, without a subject, applicant) is restricted.</li>
 *   <li>Restricted defendants, offences, respondents, applicants and subjects are removed from the hearings that
 *   remain, and so are parties with no name. A party is named by a first name, a last name or an organisation name:
 *   the crown templates print a company defendant's {@code organisationName}, so a company is kept (the CaTH document,
 *   whose schema only takes a person's name, leaves it out).</li>
 *   <li>A sitting, or a court list, left without hearings by the above is removed, so an empty court room does not
 *   point at a restricted case. Ones listing returned without hearings are kept as they are.</li>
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
    private static final List<String> NAME_FIELDS = List.of("firstName", "lastName", "organisationName");

    private CrownListRedactor() {
    }

    /** The payload without its restricted data. */
    public static JsonObject redact(JsonObject payload) {
        Objects.requireNonNull(payload, "payload");
        Counter counter = new Counter();
        JsonObject redacted = replaceArray(payload, COURT_LISTS, courtLists -> redactCourtLists(courtLists, counter));
        if (counter.hearingsRemoved > 0) {
            log.info("Crown list document: {} restricted hearing(s) left out", counter.hearingsRemoved);
        }
        return redacted;
    }

    private static JsonArray redactCourtLists(JsonArray courtLists, Counter counter) {
        JsonArrayBuilder kept = Json.createArrayBuilder();
        for (JsonObject courtList : objects(courtLists)) {
            JsonArray sittings = array(courtList, SITTINGS);
            JsonObject redacted = replaceArray(courtList, SITTINGS, list -> redactSittings(list, counter));
            if (sittings != null && !sittings.isEmpty() && array(redacted, SITTINGS).isEmpty()) {
                continue;
            }
            kept.add(redacted);
        }
        return kept.build();
    }

    private static JsonArray redactSittings(JsonArray sittings, Counter counter) {
        JsonArrayBuilder kept = Json.createArrayBuilder();
        for (JsonObject sitting : objects(sittings)) {
            JsonArray hearings = array(sitting, HEARINGS);
            JsonObject redacted = replaceArray(sitting, HEARINGS, list -> redactHearings(list, counter));
            if (hearings != null && !hearings.isEmpty() && array(redacted, HEARINGS).isEmpty()) {
                continue;
            }
            kept.add(redacted);
        }
        return kept.build();
    }

    private static JsonArray redactHearings(JsonArray hearings, Counter counter) {
        JsonArrayBuilder kept = Json.createArrayBuilder();
        for (JsonObject hearing : objects(hearings)) {
            if (isRestricted(hearing) || allPartiesRestricted(hearing)) {
                counter.hearingsRemoved++;
                continue;
            }
            kept.add(redactParties(hearing));
        }
        return kept.build();
    }

    /**
     * Same rule as {@code CrownListTransformer.allPartiesRestricted}: listing it without them would still reveal
     * the case number, prosecutor and list note of a restricted case. A hearing without parties is kept.
     */
    private static boolean allPartiesRestricted(JsonObject hearing) {
        List<JsonObject> defendants = objects(array(hearing, DEFENDANTS));
        if (!defendants.isEmpty()) {
            return defendants.stream().allMatch(CrownListRedactor::isRestricted);
        }
        return firstParty(hearing).map(CrownListRedactor::isRestricted).orElse(false);
    }

    private static Optional<JsonObject> firstParty(JsonObject hearing) {
        return Stream.of(SUBJECT, APPLICANT).map(key -> object(hearing, key)).filter(Objects::nonNull).findFirst();
    }

    private static JsonObject redactParties(JsonObject hearing) {
        JsonObject redacted = replaceArray(hearing, DEFENDANTS, CrownListRedactor::redactDefendants);
        redacted = replaceArray(redacted, RESPONDENTS, CrownListRedactor::publishableParties);
        return without(redacted, Stream.of(APPLICANT, SUBJECT)
                .filter(key -> object(hearing, key) != null && !isPublishable(object(hearing, key)))
                .toList());
    }

    private static JsonArray redactDefendants(JsonArray defendants) {
        JsonArrayBuilder kept = Json.createArrayBuilder();
        objects(defendants).stream()
                .filter(CrownListRedactor::isPublishable)
                .map(defendant -> replaceArray(defendant, OFFENCES, CrownListRedactor::withoutRestricted))
                .forEach(kept::add);
        return kept.build();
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

    private static JsonArray publishableParties(JsonArray parties) {
        JsonArrayBuilder kept = Json.createArrayBuilder();
        for (JsonValue value : parties) {
            if (!(value instanceof JsonObject party) || isPublishable(party)) {
                kept.add(value);
            }
        }
        return kept.build();
    }

    /**
     * As in {@code CrownListTransformer}, a party is left out when it is restricted or has no name; unlike there, an
     * organisation name counts as a name, because the crown templates print it.
     */
    private static boolean isPublishable(JsonObject party) {
        if (isRestricted(party)) {
            return false;
        }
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

    private static JsonObject without(JsonObject object, List<String> keys) {
        if (keys.isEmpty()) {
            return object;
        }
        JsonObjectBuilder builder = Json.createObjectBuilder(object);
        keys.forEach(builder::remove);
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

    private static final class Counter {
        private int hearingsRemoved;
    }
}
