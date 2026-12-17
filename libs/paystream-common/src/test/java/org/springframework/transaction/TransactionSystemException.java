package org.springframework.transaction;

/**
 * Test stand-in with the name and accessor of Spring's class (paystream-common has no Spring
 * dependency): what TemporaryFailures reads when a rollback failure replaced the real error.
 */
public class TransactionSystemException extends RuntimeException {

    private final Throwable applicationException;

    public TransactionSystemException(String message, Throwable cause, Throwable application) {
        super(message, cause);
        this.applicationException = application;
    }

    public Throwable getApplicationException() {
        return applicationException;
    }
}
