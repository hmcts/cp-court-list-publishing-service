package uk.gov.hmcts.cp.services;

/** Reference data could not be asked, or answered with an error, so what it holds is not known. */
public class ReferenceDataUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ReferenceDataUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
