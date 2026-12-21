package com.qrevent.protocol;

/**
 * Every command the server understands. Commands outside this list are
 * rejected with {@link ResponseCode#UNKNOWN_COMMAND}.
 */
public enum Command {
    // Public
    PING,
    /** Deprecated single-event compatibility view; use GET_PUBLISHED_EVENTS / GET_EVENT_DETAILS. */
    GET_PUBLIC_CONFIG,
    GET_PUBLISHED_EVENTS,
    GET_EVENT_DETAILS,
    GET_EVENT_IMAGE,
    GET_REGISTRATION_STATUS,
    GET_MY_TICKET_QR,
    REGISTER,

    // Admin: session
    ADMIN_LOGIN,
    LOGOUT,

    // Admin: events
    CREATE_EVENT,
    UPDATE_EVENT,
    PUBLISH_EVENT,
    CLOSE_EVENT_REGISTRATION,
    CANCEL_EVENT,
    GET_ADMIN_EVENTS,
    GET_EVENT_STATISTICS,

    // Admin: event-scoped registrations, attendees, tickets, reports
    ADMIN_LIST_REGISTRATIONS,
    ADMIN_GET_PAYMENT_PROOF,
    ADMIN_DECIDE,
    ADMIN_GET_TICKET_QR,
    ADMIN_RESEND_TICKET,
    ADMIN_LIST_ATTENDEES,
    ADMIN_REPORT_CSV,

    // Admin: volunteers and event assignments
    ADMIN_LIST_VOLUNTEERS,
    ADMIN_ADD_VOLUNTEER,
    ADMIN_TOGGLE_VOLUNTEER,
    ADMIN_ASSIGN_VOLUNTEER,
    ADMIN_UNASSIGN_VOLUNTEER,

    // Volunteer (event-scoped)
    VOLUNTEER_LOGIN,
    VOLUNTEER_PING,
    VOLUNTEER_EVENTS,
    VOLUNTEER_CHECK_TICKET,
    VOLUNTEER_CHECK_ATTENDEE,
    VOLUNTEER_LOOKUP
}
