package uk.gov.hmcts.cp.services.crown;

import uk.gov.hmcts.cp.openapi.model.CourtListType;
import uk.gov.hmcts.cp.services.PublicationSchema;

import java.util.Arrays;
import java.util.Optional;

/**
 * The crown court lists published to CaTH as PDDA lists (schemas in {@code hmcts/pip-data-management}), and the
 * Common Platform list each is built from. A DRAFT list is published exactly as the FINAL daily list is: same CaTH
 * list type, document, schema and PDF template. CaTH has no draft daily list, so a DRAFT and a FINAL list for the same
 * court and day are the same CaTH publication, and the later one replaces the earlier.
 *
 * <p>ONLINE_PUBLIC is a Crown Court's online public list. It is not a PDDA list: it has no PDDA root element or
 * document type, and is published to CaTH as a {@code MAGISTRATES_PUBLIC_LIST}, validated against the online public
 * schema, as a magistrates' court's online public list is.
 */
public enum CrownListType {

    DAILY(CourtListType.FINAL, "CROWN_DAILY_PDDA_LIST", "DailyList", "DL", PublicationSchema.CROWN_DAILY_PDDA, false),
    DRAFT(CourtListType.DRAFT, "CROWN_DAILY_PDDA_LIST", "DailyList", "DL", PublicationSchema.CROWN_DAILY_PDDA, false),
    FIRM(CourtListType.FIRM, "CROWN_FIRM_PDDA_LIST", "FirmList", "FL", PublicationSchema.CROWN_FIRM_PDDA, true),
    WARNED(CourtListType.WARN, "CROWN_ADVANCE_PDDA_LIST", "WarnedList", "WL", PublicationSchema.CROWN_ADVANCE_PDDA, true),
    ONLINE_PUBLIC(CourtListType.ONLINE_PUBLIC, "MAGISTRATES_PUBLIC_LIST", null, null, PublicationSchema.ONLINE_PUBLIC, false);

    private final CourtListType courtListType;
    private final String cathListType;
    private final String rootElement;
    private final String documentType;
    private final PublicationSchema schema;
    private final boolean weekCommencing;

    CrownListType(CourtListType courtListType, String cathListType, String rootElement, String documentType,
                  PublicationSchema schema, boolean weekCommencing) {
        this.courtListType = courtListType;
        this.cathListType = cathListType;
        this.rootElement = rootElement;
        this.documentType = documentType;
        this.schema = schema;
        this.weekCommencing = weekCommencing;
    }

    /** The crown list for a Common Platform list type; empty when the type is not published as a crown list. */
    public static Optional<CrownListType> from(CourtListType courtListType) {
        return Arrays.stream(values()).filter(type -> type.courtListType == courtListType).findFirst();
    }

    public CourtListType courtListType() {
        return courtListType;
    }

    /** CaTH {@code x-list-type}. */
    public String cathListType() {
        return cathListType;
    }

    /** True for the lists published to CaTH as PDDA lists (all but ONLINE_PUBLIC). */
    public boolean pdda() {
        return rootElement != null;
    }

    /** Top-level property of the CaTH document, e.g. {@code DailyList}; null when the list is not a PDDA list. */
    public String rootElement() {
        return rootElement;
    }

    /** {@code DocumentID.DocumentType}; null when the list is not a PDDA list. */
    public String documentType() {
        return documentType;
    }

    public PublicationSchema schema() {
        return schema;
    }

    /** True for the lists that cover a week commencing range rather than one day. */
    public boolean weekCommencing() {
        return weekCommencing;
    }
}
