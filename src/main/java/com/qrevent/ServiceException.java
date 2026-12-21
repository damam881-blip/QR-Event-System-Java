package com.qrevent;

import com.qrevent.protocol.ResponseCode;

/**
 * An expected, safe failure mapped to a protocol error response. Messages must
 * never contain secrets, SQL, paths, or personal data.
 */
public final class ServiceException extends Exception {

    private final ResponseCode code;

    public ServiceException(ResponseCode code, String message) {
        super(message);
        this.code = code;
        if (code == null || code == ResponseCode.OK) {
            throw new IllegalArgumentException("ServiceException needs a non-OK code");
        }
    }

    public ResponseCode getCode() {
        return code;
    }
}
