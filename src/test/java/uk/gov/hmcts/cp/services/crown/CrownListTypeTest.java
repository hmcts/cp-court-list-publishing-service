package uk.gov.hmcts.cp.services.crown;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import uk.gov.hmcts.cp.openapi.model.CourtListType;
import uk.gov.hmcts.cp.services.PublicationSchema;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CrownListTypeTest {

    @ParameterizedTest
    @EnumSource(value = CrownListType.class, mode = EnumSource.Mode.EXCLUDE, names = "ONLINE_PUBLIC")
    void everyPddaListHasARootElementAndADocumentType(CrownListType type) {
        assertThat(type.pdda()).isTrue();
        assertThat(type.rootElement()).isNotBlank();
        assertThat(type.documentType()).isNotBlank();
    }

    @Test
    void aCrownCourtsOnlinePublicListIsPublishedAsTheMagistratesPublicList() {
        CrownListType type = CrownListType.from(CourtListType.ONLINE_PUBLIC).orElseThrow();

        assertThat(type).isEqualTo(CrownListType.ONLINE_PUBLIC);
        assertThat(type.pdda()).isFalse();
        assertThat(type.cathListType()).isEqualTo("MAGISTRATES_PUBLIC_LIST");
        assertThat(type.schema()).isEqualTo(PublicationSchema.ONLINE_PUBLIC);
        assertThat(type.weekCommencing()).isFalse();
    }

    @Test
    void aCrownCourtsOnlinePublicListCoversOneDay() {
        LocalDate day = LocalDate.of(2026, 12, 14);

        CrownPublishRequest.validateDates(CrownListType.ONLINE_PUBLIC, day, day);
        assertThatThrownBy(() -> CrownPublishRequest.validateDates(CrownListType.ONLINE_PUBLIC, day, day.plusDays(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("startDate and endDate must be equal for a ONLINE_PUBLIC list");
    }
}
