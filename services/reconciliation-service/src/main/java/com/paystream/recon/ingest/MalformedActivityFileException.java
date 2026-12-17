package com.paystream.recon.ingest;

/** The file can't be trusted as a whole (P9-9): not a single record of it is used. */
public class MalformedActivityFileException extends RuntimeException {

    public MalformedActivityFileException(String message) {
        super(message);
    }
}
