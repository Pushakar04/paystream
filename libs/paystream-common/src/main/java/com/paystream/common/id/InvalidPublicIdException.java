package com.paystream.common.id;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;

/** A client supplied an identifier that is malformed or of the wrong type. */
public class InvalidPublicIdException extends PaystreamException {

    public InvalidPublicIdException(String detail) {
        super(ErrorCode.VALIDATION_FAILED, detail);
    }
}
