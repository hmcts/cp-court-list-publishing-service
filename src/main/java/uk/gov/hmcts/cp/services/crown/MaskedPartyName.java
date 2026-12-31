package uk.gov.hmcts.cp.services.crown;

/**
 * The name a restricted party is published under on a Crown court list, in place of their own: the list still shows
 * that the hearing has the party, without naming them. Used by {@link CrownListTransformer} (CaTH documents) and
 * {@link CrownListRedactor} (PDF, ONLINE_PUBLIC and download), so every output shows the same text.
 */
enum MaskedPartyName {

    DEFENDANT("Defendant", "Diffynnydd"),
    APPLICANT("Applicant", "Ceisydd"),
    RESPONDENT("Respondent", "Atebydd"),
    SUBJECT("Subject", "Gwrthrych");

    private final String english;
    private final String welsh;

    MaskedPartyName(String english, String welsh) {
        this.english = english;
        this.welsh = welsh;
    }

    /** The placeholder in the list's language. */
    String text(boolean welshList) {
        return welshList ? welsh : english;
    }

    /**
     * The placeholder for the {@code number}th (from 1) of {@code count} parties of this role masked on one hearing:
     * numbered ("Defendant 1", "Defendant 2") when the hearing has more than one, so they can be told apart.
     */
    String text(boolean welshList, int number, int count) {
        return count > 1 ? text(welshList) + " " + number : text(welshList);
    }
}
