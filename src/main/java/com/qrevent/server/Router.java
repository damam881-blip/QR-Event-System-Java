package com.qrevent.server;

import com.google.gson.JsonObject;
import com.qrevent.Auth;
import com.qrevent.ServiceException;
import com.qrevent.admin.AdminService;
import com.qrevent.event.EventService;
import com.qrevent.protocol.Message;
import com.qrevent.protocol.ResponseCode;
import com.qrevent.registration.RegistrationService;
import com.qrevent.volunteer.VolunteerService;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Dispatches one parsed request to the right service and always returns a
 * protocol response. No database or crypto work happens here beyond session
 * lookups, which are in-memory.
 */
public final class Router {

    private static final Logger LOGGER = Logger.getLogger(Router.class.getName());

    private final EventService events;
    private final RegistrationService registration;
    private final AdminService admin;
    private final VolunteerService volunteer;
    private final Auth.Sessions sessions;

    public Router(EventService events,
                  RegistrationService registration,
                  AdminService admin,
                  VolunteerService volunteer,
                  Auth.Sessions sessions) {
        this.events = events;
        this.registration = registration;
        this.admin = admin;
        this.volunteer = volunteer;
        this.sessions = sessions;
    }

    public Message.Response route(Message.Request request, String remoteAddress) {
        String requestId = request.requestId();
        if (request.command() == null) {
            return Message.Response.error(requestId, ResponseCode.UNKNOWN_COMMAND,
                    "Unknown or unsupported command");
        }
        try {
            JsonObject payload = request.payload() == null ? new JsonObject() : request.payload();
            switch (request.command()) {
                // ---------- public ----------
                case PING:
                    return ok(requestId, pong());

                case GET_PUBLIC_CONFIG:
                    return ok(requestId, events.legacyPublicConfig());

                case GET_PUBLISHED_EVENTS:
                    return ok(requestId, events.publishedEvents());

                case GET_EVENT_DETAILS:
                    return ok(requestId, events.eventDetails(payload));

                case GET_EVENT_IMAGE:
                    return ok(requestId, events.eventImage(payload));

                case GET_REGISTRATION_STATUS:
                    return ok(requestId, registration.registrationStatus(payload, remoteAddress));

                case GET_MY_TICKET_QR:
                    return ok(requestId, registration.myTicketQr(payload, remoteAddress));

                case REGISTER: {
                    long id = registration.register(payload, remoteAddress);
                    JsonObject result = new JsonObject();
                    result.addProperty("registrationId", id);
                    result.addProperty("status", "pending");
                    result.addProperty("eventId", com.qrevent.protocol.Payload.positiveLong(payload, "eventId"));
                    return ok(requestId, result);
                }

                // ---------- authentication ----------
                case ADMIN_LOGIN:
                    return ok(requestId, admin.login(payload, remoteAddress));

                case VOLUNTEER_LOGIN:
                    return ok(requestId, volunteer.login(payload, remoteAddress));

                case LOGOUT:
                    return ok(requestId, admin.logout(request.sessionToken()));

                // ---------- admin: events ----------
                case CREATE_EVENT:
                    adminSession(request);
                    return ok(requestId, events.createEvent(payload));

                case UPDATE_EVENT:
                    adminSession(request);
                    return ok(requestId, events.updateEvent(payload));

                case PUBLISH_EVENT:
                    adminSession(request);
                    return ok(requestId, events.publishEvent(payload));

                case CLOSE_EVENT_REGISTRATION:
                    adminSession(request);
                    return ok(requestId, events.closeEventRegistration(payload));

                case CANCEL_EVENT:
                    adminSession(request);
                    return ok(requestId, events.cancelEvent(payload));

                case GET_ADMIN_EVENTS:
                    adminSession(request);
                    return ok(requestId, events.adminEvents(payload));

                case GET_EVENT_STATISTICS:
                    adminSession(request);
                    return ok(requestId, events.eventStatistics(payload));

                // ---------- admin: event-scoped operations ----------
                case ADMIN_LIST_REGISTRATIONS:
                    adminSession(request);
                    return ok(requestId, admin.listRegistrations(payload));

                case ADMIN_GET_PAYMENT_PROOF:
                    adminSession(request);
                    return ok(requestId, admin.paymentProof(payload));

                case ADMIN_DECIDE:
                    adminSession(request);
                    return ok(requestId, admin.decide(payload));

                case ADMIN_GET_TICKET_QR:
                    adminSession(request);
                    return ok(requestId, admin.ticketQr(payload));

                case ADMIN_RESEND_TICKET:
                    adminSession(request);
                    return ok(requestId, admin.resendTicket(payload));

                case ADMIN_LIST_ATTENDEES:
                    adminSession(request);
                    return ok(requestId, admin.listAttendees(payload));

                case ADMIN_REPORT_CSV:
                    adminSession(request);
                    return ok(requestId, admin.reportCsv(payload));

                // ---------- admin: volunteers ----------
                case ADMIN_LIST_VOLUNTEERS:
                    adminSession(request);
                    return ok(requestId, admin.listVolunteers());

                case ADMIN_ADD_VOLUNTEER:
                    adminSession(request);
                    return ok(requestId, admin.addVolunteer(payload));

                case ADMIN_TOGGLE_VOLUNTEER:
                    adminSession(request);
                    return ok(requestId, admin.toggleVolunteer(payload));

                case ADMIN_ASSIGN_VOLUNTEER:
                    adminSession(request);
                    return ok(requestId, admin.assignVolunteer(payload));

                case ADMIN_UNASSIGN_VOLUNTEER:
                    adminSession(request);
                    return ok(requestId, admin.unassignVolunteer(payload));

                // ---------- volunteer (event-scoped) ----------
                case VOLUNTEER_PING: {
                    Auth.Session session = volunteerSession(request);
                    return ok(requestId, volunteer.ping(session));
                }

                case VOLUNTEER_EVENTS: {
                    Auth.Session session = volunteerSession(request);
                    return ok(requestId, volunteer.events(session));
                }

                case VOLUNTEER_CHECK_TICKET: {
                    Auth.Session session = volunteerSession(request);
                    return ok(requestId, volunteer.checkTicket(payload, session));
                }

                case VOLUNTEER_CHECK_ATTENDEE: {
                    Auth.Session session = volunteerSession(request);
                    return ok(requestId, volunteer.checkAttendee(payload, session));
                }

                case VOLUNTEER_LOOKUP: {
                    Auth.Session session = volunteerSession(request);
                    return ok(requestId, volunteer.lookup(payload, session));
                }

                default:
                    return Message.Response.error(requestId, ResponseCode.UNKNOWN_COMMAND,
                            "Unknown or unsupported command");
            }
        } catch (ServiceException e) {
            return Message.Response.error(requestId, e.getCode(), e.getMessage());
        } catch (RuntimeException e) {
            LOGGER.log(Level.SEVERE, "Unhandled error for command "
                    + request.command() + ": " + e.getClass().getSimpleName());
            return Message.Response.error(requestId, ResponseCode.INTERNAL_ERROR, "Internal server error");
        }
    }

    private Auth.Session adminSession(Message.Request request) throws ServiceException {
        return sessions.require(request.sessionToken(), Auth.Role.ADMIN);
    }

    private Auth.Session volunteerSession(Message.Request request) throws ServiceException {
        return sessions.require(request.sessionToken(), Auth.Role.VOLUNTEER);
    }

    private static JsonObject pong() {
        JsonObject payload = new JsonObject();
        payload.addProperty("pong", true);
        return payload;
    }

    private static Message.Response ok(String requestId, JsonObject payload) {
        return Message.Response.ok(requestId, payload);
    }
}
