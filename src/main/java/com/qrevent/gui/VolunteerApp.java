package com.qrevent.gui;

import com.google.gson.JsonObject;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

/**
 * Volunteer front end: sign in with a volunteer token, pick one of the events
 * the volunteer is assigned to, then check tickets in for that event either by
 * scanned QR content / raw ticket token or by a manual attendee lookup.
 */
public class VolunteerApp extends Gui {

    private String volunteerName = "";
    private long selectedEventId;
    private String selectedEventName = "";

    @Override
    protected void onLogout() {
        volunteerName = "";
        selectedEventId = 0;
        selectedEventName = "";
    }

    @Override
    protected Node view() {
        if (token == null) {
            return loginView();
        }
        if (selectedEventId <= 0) {
            return eventsView();
        }
        return checkInView();
    }

    // ------------------------------------------------------------------
    // login
    // ------------------------------------------------------------------

    private Node loginView() {
        PasswordField code = new PasswordField();
        code.setPromptText(t("volunteerToken"));
        Button login = button("login", () -> {
        });
        login.setDisable(true);
        code.textProperty().addListener((obs, old, value) -> login.setDisable(value.trim().isEmpty()));
        login.setOnAction(e -> {
            if (code.getText().trim().isEmpty()) {
                info(t("missing"));
                return;
            }
            login.setDisable(true);
            call("VOLUNTEER_LOGIN", json("token", code.getText().trim()), r -> {
                token = str(r, "sessionToken");
                volunteerName = str(r, "name");
                selectedEventId = 0;
                selectedEventName = "";
                show();
            }, m -> {
                login.setDisable(false);
                error(m);
            });
        });
        code.setOnAction(e -> {
            if (!login.isDisable()) {
                login.fire();
            }
        });
        VBox content = box(card(titleLabel(t("volunteerToken")), code, login));
        content.setMaxWidth(520);
        BorderPane pane = new BorderPane(content);
        pane.setPadding(new Insets(40));
        return pane;
    }

    // ------------------------------------------------------------------
    // event selection
    // ------------------------------------------------------------------

    private Node eventsView() {
        TableView<JsonObject> events = grid(
                col("eventName", e -> str(e, "name")),
                col("startDatetime", e -> dateText(str(e, "startDatetime"))),
                col("eventLocationLabel", e -> str(e, "location")),
                col("status", e -> locStatus(str(e, "status"))),
                col("availability", e -> locAvailability(str(e, "availability"))),
                col("checkedInAttendees", e -> String.valueOf(lng(e, "checkedInAttendees"))));
        Label empty = wrappedLabel(t("noVolunteerEvents"));
        empty.setVisible(false);
        empty.setManaged(false);

        Button proceed = button("continueToCheckIn", () -> {
            JsonObject event = selected(events);
            if (event == null) {
                info(t("selectRow"));
                return;
            }
            selectedEventId = lng(event, "id");
            selectedEventName = str(event, "name");
            show();
        });
        proceed.setDisable(true);
        events.getSelectionModel().selectedItemProperty().addListener(
                (obs, old, sel) -> proceed.setDisable(sel == null));
        onDoubleClick(events, () -> {
            if (selected(events) != null) {
                proceed.fire();
            }
        });

        Runnable[] load = new Runnable[1];
        load[0] = () -> call("VOLUNTEER_EVENTS", json(), r -> {
            if (!str(r, "volunteer").isBlank()) {
                volunteerName = str(r, "volunteer");
            }
            fill(events, arr(r, "events"));
            boolean any = !events.getItems().isEmpty();
            empty.setVisible(!any);
            empty.setManaged(!any);
            proceed.setDisable(events.getSelectionModel().getSelectedItem() == null);
        });

        Label who = wrappedLabel(volunteerName.isEmpty() ? ""
                : t("volunteer") + ": " + volunteerName);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox header = row(titleLabel(t("selectVolunteerEvent")), spacer, button("refresh", () -> load[0].run()));
        VBox content = box(who, header, empty, events, row(proceed));
        load[0].run();
        return content;
    }

    // ------------------------------------------------------------------
    // check-in
    // ------------------------------------------------------------------

    private Node checkInView() {
        Label result = wrappedLabel("");
        result.setMaxWidth(Double.MAX_VALUE);
        result.setVisible(false);
        result.setManaged(false);

        TextField ticket = field("scanOrType");
        Button scan = button("checkInButton", () -> {
        });
        scan.setOnAction(e -> {
            if (ticket.getText().trim().isEmpty()) {
                info(t("missing"));
                return;
            }
            check("VOLUNTEER_CHECK_TICKET",
                    json("eventId", selectedEventId, "qrContent", ticket.getText().trim()), result, null);
            ticket.clear();
        });
        ticket.setOnAction(e -> scan.fire());

        TextField query = field("lookupByName");
        Button search = button("search", () -> {
        });
        TableView<JsonObject> table = grid(
                col("fullName", a -> str(a, "name")),
                col("email", a -> str(a, "email")),
                col("phone", a -> str(a, "phone")),
                col("leader", a -> yesNo(boolv(a, "leader"))),
                col("status", a -> boolv(a, "used")
                        ? t("checkedIn") + (str(a, "usedAt").isBlank() ? "" : " · " + str(a, "usedAt"))
                        : t("notCheckedIn")));
        Runnable[] lookup = new Runnable[1];
        lookup[0] = () -> call("VOLUNTEER_LOOKUP",
                json("eventId", selectedEventId, "query", query.getText().trim()), r -> {
                    fill(table, arr(r, "results"));
                });
        search.setOnAction(e -> lookup[0].run());
        query.setOnAction(e -> search.fire());

        Button manual = button("manualCheckIn", () -> {
            JsonObject attendee = selected(table);
            if (attendee == null) {
                info(t("selectRow"));
                return;
            }
            check("VOLUNTEER_CHECK_ATTENDEE",
                    json("eventId", selectedEventId, "attendeeId", lng(attendee, "attendeeId")),
                    result, () -> lookup[0].run());
        });

        Button change = button("changeEvent", () -> {
            selectedEventId = 0;
            selectedEventName = "";
            show();
        });

        Label current = titleLabel(t("currentEvent") + ": " + selectedEventName);
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox header = row(current, spacer, change);

        VBox qrCard = card(titleLabel(t("checkInTitle")), wrappedLabel(t("cameraNote")),
                new Label(t("ticketCode")), row(ticket, scan), result);
        VBox manualCard = card(titleLabel(t("manualCheckIn")), wrappedLabel(t("lookupByName")),
                row(query, search), table, row(manual));

        VBox content = box(header, qrCard, manualCard);
        BorderPane pane = new BorderPane(scroll(content));
        pane.setPadding(new Insets(6, 30, 6, 30));
        return pane;
    }

    private void check(String command, JsonObject payload, Label result, Runnable afterSuccess) {
        call(command, payload, r -> {
            String outcome = str(r, "outcome");
            String heading = "VALID".equals(outcome) ? t("outcome_valid") : t("outcome_" + outcome.toLowerCase());
            mark(result, "ok", heading + " — " + str(r, "name") + " · " + str(r, "email"));
            if (afterSuccess != null) {
                afterSuccess.run();
            }
        }, m -> mark(result, "bad", outcomeText(m)));
    }

    private String outcomeText(String message) {
        if (message == null) {
            return t("failed");
        }
        if (message.equals("Ticket already used")) {
            return t("outcome_used");
        }
        if (message.equals("Ticket not found")) {
            return t("outcome_invalid");
        }
        if (message.startsWith("Wrong event")) {
            return t("outcome_wrong_event");
        }
        if (message.startsWith("Volunteer is not authorized")) {
            return t("outcome_unauthorized");
        }
        if (message.startsWith("Event is cancelled")) {
            return t("outcome_cancelled");
        }
        if (message.startsWith("Event is not open for check-in")) {
            return t("outcome_not_open");
        }
        if (message.startsWith("Registration is not accepted")) {
            return t("outcome_not_accepted");
        }
        return message;
    }

    private void mark(Label label, String style, String text) {
        label.getStyleClass().setAll("label", style);
        label.setText(text);
        label.setVisible(true);
        label.setManaged(true);
        label.setAlignment(Pos.CENTER_LEFT);
    }
}
