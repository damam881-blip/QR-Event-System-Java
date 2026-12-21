package com.qrevent.protocol;

/**
 * Outcome codes returned in protocol responses.
 */
public enum ResponseCode {
    OK,
    VALIDATION_ERROR,
    UNAUTHORIZED,
    FORBIDDEN,
    NOT_FOUND,
    CONFLICT,
    CAPACITY_FULL,
    RATE_LIMITED,
    PAYLOAD_TOO_LARGE,
    UNSUPPORTED_MEDIA_TYPE,
    SERVER_BUSY,
    SESSION_EXPIRED,
    UNKNOWN_COMMAND,
    PROTOCOL_ERROR,
    INTERNAL_ERROR
}
