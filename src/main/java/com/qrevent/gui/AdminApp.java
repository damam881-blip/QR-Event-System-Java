package com.qrevent.gui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ChoiceDialog;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputDialog;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * Administrator front end: events dashboard and lifecycle, event-scoped
 * registration review, attendees &amp; ticket QR codes, CSV reports, and
 * volunteer accounts with per-event assignments.
 */
public class AdminApp extends Gui {

    /** Event currently chosen in the event pickers; kept across view rebuilds. */
    private long selectedEventId;

    @Override
    protected void onLogout() {
        selectedEventId = 0;
    }

    @Override
    protected Node view() {
        if (token == null) {
            return loginView();
        }
        TabPane tabs = new TabPane();
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        tabs.getTabs().addAll(
                tab("events", eventsTab()),
                tab("registrations", registrationsTab()),
                tab("tickets", attendeesTab()),
                tab("reports", reportsTab()),
                tab("volunteers", volunteersTab()));
        return tabs;
    }

    private Tab tab(String key, Node content) {
        Tab tab = new Tab(t(key), content);
        tab.setClosable(false);
        return tab;
    }

    // ------------------------------------------------------------------
    // login
    // ------------------------------------------------------------------

    private Node loginView() {
        TextField user = field("username");
        PasswordField pass = passwordField("password");
        Button login = button("login", () -> {
        });
        login.setOnAction(e -> {
            login.setDisable(true);
            call("ADMIN_LOGIN", json("username", user.getText(), "password", pass.getText()), r -> {
                token = str(r, "sessionToken");
                selectedEventId = 0;
                show();
            }, m -> {
                login.setDisable(false);
                error(m);
            });
        });
        pass.setOnAction(e -> login.fire());
        VBox content = box(card(titleLabel(t("login")), user, pass, login));
        content.setMaxWidth(520);
        BorderPane pane = new BorderPane(content);
        pane.setPadding(new Insets(40));
        return pane;
    }

    // ------------------------------------------------------------------
    // shared: localized event option + picker
    // ------------------------------------------------------------------

    private final class EventOption {
        private final long id;
        private final String name;
        private final String status;

        EventOption(long id, String name, String status) {
            this.id = id;
            this.name = name == null ? "" : name;
            this.status = status == null ? "" : status;
        }

        long id() {
            return id;
        }

        @Override
        public String toString() {
            if (id <= 0) {
                return name;
            }
            return "#" + id + " · " + name + (status.isBlank() ? "" : " (" + locStatus(status) + ")");
        }
    }

    private List<EventOption> optionsFrom(JsonObject response) {
        List<EventOption> options = new ArrayList<>();
        for (JsonElement element : arr(response, "events")) {
            if (element != null && element.isJsonObject()) {
                JsonObject event = element.getAsJsonObject();
                options.add(new EventOption(lng(event, "id"), str(event, "name"), str(event, "status")));
            }
        }
        return options;
    }

    private void loadEventOptions(java.util.function.Consumer<List<EventOption>> consumer) {
        call("GET_ADMIN_EVENTS", json(), r -> consumer.accept(optionsFrom(r)));
    }

    /** Combo box listing all admin events; keeps {@link #selectedEventId} in sync. */
    private final class EventPicker {
        private final ComboBox<EventOption> combo = new ComboBox<>();
        private final Runnable onChange;
        private boolean loading;

        EventPicker(Runnable onChange) {
            this.onChange = onChange;
            combo.setMaxWidth(Double.MAX_VALUE);
            combo.setConverter(stringConverter(EventOption::toString));
            combo.getSelectionModel().selectedItemProperty().addListener((obs, old, sel) -> {
                if (loading || sel == null) {
                    return;
                }
                selectedEventId = sel.id();
                onChange.run();
            });
        }

        void reload() {
            call("GET_ADMIN_EVENTS", json(), r -> {
                List<EventOption> options = optionsFrom(r);
                EventOption keep = null;
                for (EventOption option : options) {
                    if (option.id() == selectedEventId) {
                        keep = option;
                        break;
                    }
                }
                if (keep == null && !options.isEmpty()) {
                    keep = options.get(0);
                }
                selectedEventId = keep == null ? 0 : keep.id();
                loading = true;
                try {
                    combo.getItems().setAll(options);
                    combo.setValue(keep);
                } finally {
                    loading = false;
                }
                onChange.run();
            });
        }
    }

    private Label statValue() {
        Label label = new Label("0");
        label.getStyleClass().add("statValue");
        return label;
    }

    private Node statCard(String titleKey, Label value) {
        Label title = new Label(t(titleKey));
        title.getStyleClass().add("statLabel");
        VBox card = card(value, title);
        card.setMinWidth(132);
        return card;
    }

    private static Region spacer() {
        Region region = new Region();
        HBox.setHgrow(region, Priority.ALWAYS);
        return region;
    }

    private static HBox pair(Node first, Node second) {
        HBox line = new HBox(10, first, second);
        HBox.setHgrow(first, Priority.ALWAYS);
        HBox.setHgrow(second, Priority.ALWAYS);
        return line;
    }

    private VBox fieldBox(String labelKey, Node control) {
        Label label = new Label(t(labelKey));
        label.getStyleClass().add("fieldLabel");
        if (control instanceof Region region) {
            region.setMaxWidth(Double.MAX_VALUE);
        }
        return new VBox(4, label, control);
    }

    private static void showFormError(Label label, String message) {
        label.setText(message == null ? "" : message);
        label.setVisible(true);
        label.setManaged(true);
    }

    // ------------------------------------------------------------------
    // events tab
    // ------------------------------------------------------------------

    private Node eventsTab() {
        Label dashTotal = statValue();
        Label dashPublished = statValue();
        Label dashDraft = statValue();
        Label dashClosed = statValue();
        Label dashCancelled = statValue();
        Label dashRegs = statValue();
        Label dashAttendees = statValue();
        FlowPane dashboard = new FlowPane(12, 12,
                statCard("totalEvents", dashTotal),
                statCard("publishedEvents", dashPublished),
                statCard("draftEvents", dashDraft),
                statCard("closedEvents", dashClosed),
                statCard("cancelledEvents", dashCancelled),
                statCard("totalRegistrations", dashRegs),
                statCard("totalApprovedAttendees", dashAttendees));

        TableView<JsonObject> events = grid(
                col("id", e -> String.valueOf(lng(e, "id"))),
                col("eventName", e -> str(e, "name")),
                col("status", e -> locStatus(str(e, "status"))),
                col("availability", e -> locAvailability(str(e, "availability"))),
                col("startDatetime", e -> dateText(str(e, "startDatetime"))),
                col("eventLocationLabel", e -> str(e, "location")),
                col("seatsUsed", e -> lng(e, "reservedSeats") + " / " + lng(e, "maxCapacity")),
                col("pending", e -> String.valueOf(lng(e, "pendingRegistrations"))),
                col("approvedAttendees", e -> String.valueOf(lng(e, "approvedAttendees"))),
                col("checkedInAttendees", e -> String.valueOf(lng(e, "checkedInAttendees"))),
                col("attendance", e -> dbl(e, "attendancePercentage") + "%"));

        ComboBox<String> statusFilter = new ComboBox<>();
        statusFilter.getItems().addAll("ALL", "DRAFT", "PUBLISHED", "CLOSED", "CANCELLED");
        statusFilter.setValue("ALL");
        statusFilter.setConverter(stringConverter(v -> "ALL".equals(v) ? t("all") : locStatus(v)));
        TextField search = field("search");

        Runnable[] loadAll = new Runnable[1];
        Runnable[] syncButtons = new Runnable[1];

        Button create = button("createEvent", () -> eventDialog(null, () -> loadAll[0].run()));
        Button details = button("details", () -> {
        });
        Button edit = button("edit", () -> {
        });
        Button publish = button("publish", () -> {
        });
        Button closeReg = button("closeRegistration", () -> {
        });
        Button cancel = button("cancelEvent", () -> {
        });
        details.setOnAction(e -> {
            JsonObject row = selected(events);
            if (row == null) {
                info(t("selectRow"));
            } else {
                openDetails(row);
            }
        });
        edit.setOnAction(e -> {
            JsonObject row = selected(events);
            if (row == null) {
                info(t("selectRow"));
            } else {
                eventDialog(row, () -> loadAll[0].run());
            }
        });
        publish.setOnAction(e -> lifecycle(events, "PUBLISH_EVENT", "confirmPublish", loadAll[0]));
        closeReg.setOnAction(e -> lifecycle(events, "CLOSE_EVENT_REGISTRATION", "confirmClose", loadAll[0]));
        cancel.setOnAction(e -> lifecycle(events, "CANCEL_EVENT", "confirmCancel", loadAll[0]));
        onDoubleClick(events, () -> {
            JsonObject row = selected(events);
            if (row != null) {
                openDetails(row);
            }
        });

        syncButtons[0] = () -> {
            JsonObject row = selected(events);
            boolean has = row != null;
            String status = has ? str(row, "status") : "";
            details.setDisable(!has);
            edit.setDisable(!has || "CANCELLED".equals(status));
            publish.setDisable(!has || !("DRAFT".equals(status) || "CLOSED".equals(status)));
            closeReg.setDisable(!has || !"PUBLISHED".equals(status));
            cancel.setDisable(!has || "CANCELLED".equals(status));
        };
        events.getSelectionModel().selectedItemProperty().addListener((obs, old, sel) -> {
            if (syncButtons[0] != null) {
                syncButtons[0].run();
            }
        });

        loadAll[0] = () -> {
            syncButtons[0].run();
            call("GET_ADMIN_EVENTS", json("status", statusFilter.getValue(), "query", search.getText()), r -> {
                fill(events, arr(r, "events"));
                JsonObject d = obj(r, "dashboard");
                dashTotal.setText(String.valueOf(lng(d, "totalEvents")));
                dashPublished.setText(String.valueOf(lng(d, "publishedEvents")));
                dashDraft.setText(String.valueOf(lng(d, "draftEvents")));
                dashClosed.setText(String.valueOf(lng(d, "closedEvents")));
                dashCancelled.setText(String.valueOf(lng(d, "cancelledEvents")));
                dashRegs.setText(String.valueOf(lng(d, "totalRegistrations")));
                dashAttendees.setText(String.valueOf(lng(d, "totalApprovedAttendees")));
                syncButtons[0].run();
            });
        };
        statusFilter.setOnAction(e -> loadAll[0].run());
        search.setOnAction(e -> loadAll[0].run());

        HBox filters = row(statusFilter, search, button("search", () -> loadAll[0].run()), spacer(),
                button("refresh", () -> loadAll[0].run()));
        HBox actions = row(create, details, edit, publish, closeReg, cancel);
        VBox content = new VBox(12, dashboard, filters, events, actions);
        content.setPadding(new Insets(16));
        VBox.setVgrow(events, Priority.ALWAYS);
        loadAll[0].run();
        return content;
    }

    private void lifecycle(TableView<JsonObject> table, String command, String confirmKey, Runnable after) {
        JsonObject row = selected(table);
        if (row == null) {
            info(t("selectRow"));
            return;
        }
        if (!confirm(t(confirmKey) + "\n" + str(row, "name"))) {
            return;
        }
        call(command, json("eventId", lng(row, "id")), r -> after.run());
    }

    private void openDetails(JsonObject row) {
        long id = lng(row, "id");
        call("GET_EVENT_STATISTICS", json("eventId", id), stats -> showDetails(row, stats));
    }

    private void showDetails(JsonObject row, JsonObject stats) {
        long id = lng(row, "id");
        GridPane info = new GridPane();
        info.setHgap(16);
        info.setVgap(6);
        addStat(info, t("status"), locStatus(str(stats, "status")));
        addStat(info, t("availability"), locAvailability(str(stats, "availability")));
        addStat(info, t("startDatetime"), dateText(str(stats, "startDatetime")));
        addStat(info, t("endDatetime"), dateText(str(stats, "endDatetime")));
        addStat(info, t("eventLocationLabel"), str(stats, "location"));
        addStat(info, t("price"), priceText(dbl(stats, "ticketPrice"), str(stats, "currency")));
        addStat(info, t("registrationDeadline"), dateText(str(stats, "registrationDeadline")));
        addStat(info, t("registrationOpens"), dateText(str(row, "registrationOpens")));
        addStat(info, t("maxCapacity"), String.valueOf(lng(stats, "maxCapacity")));
        addStat(info, t("reservedSeats"), String.valueOf(lng(stats, "reservedSeats")));
        addStat(info, t("remainingSeats"), String.valueOf(lng(stats, "remainingCapacity")));
        addStat(info, t("totalRegistrations"), String.valueOf(lng(stats, "totalRegistrations")));
        addStat(info, t("pendingRegistrations"), String.valueOf(lng(stats, "pendingRegistrations")));
        addStat(info, t("approvedRegistrations"), String.valueOf(lng(stats, "approvedRegistrations")));
        addStat(info, t("rejectedRegistrations"), String.valueOf(lng(stats, "rejectedRegistrations")));
        addStat(info, t("approvedAttendees"), String.valueOf(lng(stats, "approvedAttendees")));
        addStat(info, t("rejectedAttendees"), String.valueOf(lng(stats, "rejectedAttendees")));
        addStat(info, t("checkedInAttendees"), String.valueOf(lng(stats, "checkedInAttendees")));
        addStat(info, t("attendance"), dbl(stats, "attendancePercentage") + "%");

        StringBuilder extra = new StringBuilder();
        if (!str(row, "description").isBlank()) {
            appendLine(extra, str(row, "description"));
            extra.append('\n');
        }
        if (boolv(row, "paymentRequired")) {
            appendLine(extra, t("paymentRequired"));
        }
        if (!str(row, "paymentInstructions").isBlank()) {
            appendLine(extra, t("paymentInstructions") + ": " + str(row, "paymentInstructions"));
        }
        if (!str(row, "vodafoneCash").isBlank()) {
            appendLine(extra, t("vodafoneCash") + ": " + str(row, "vodafoneCash"));
        }
        if (!str(row, "instapay").isBlank()) {
            appendLine(extra, t("instapay") + ": " + str(row, "instapay"));
        }
        Label extraLabel = wrappedLabel(extra.toString().trim());
        extraLabel.setVisible(!extra.isEmpty());
        extraLabel.setManaged(!extra.isEmpty());

        ImageView imageView = new ImageView();
        imageView.setFitWidth(320);
        imageView.setPreserveRatio(true);
        imageView.setVisible(false);
        imageView.setManaged(false);

        VBox content = box(titleLabel(str(row, "name") + " (#" + id + ")"), info, extraLabel, imageView);
        ScrollPane pane = scroll(content);
        pane.setPrefViewportWidth(620);
        pane.setPrefViewportHeight(540);
        popup(pane);

        if (boolv(row, "imageAvailable")) {
            call("GET_EVENT_IMAGE", json("eventId", id), img -> {
                Image image = imageFromBase64(str(img, "data"));
                if (image != null) {
                    imageView.setImage(image);
                    imageView.setVisible(true);
                    imageView.setManaged(true);
                }
            }, m -> {
            });
        }
    }

    private static void addStat(GridPane pane, String label, String value) {
        int index = pane.getRowCount();
        Label name = new Label(label);
        name.getStyleClass().add("fieldLabel");
        Label text = new Label(value == null || value.isBlank() ? "—" : value);
        text.setWrapText(true);
        pane.add(name, 0, index);
        pane.add(text, 1, index);
    }

    private static void appendLine(StringBuilder builder, String line) {
        if (!builder.isEmpty()) {
            builder.append('\n');
        }
        builder.append(line);
    }

    private static double parsePrice(String text) {
        String value = text == null ? "" : text.trim();
        if (value.isEmpty()) {
            return 0.0;
        }
        double parsed = Double.parseDouble(value);
        if (Double.isNaN(parsed) || Double.isInfinite(parsed) || parsed < 0) {
            throw new NumberFormatException("invalid price");
        }
        return parsed;
    }

    private static int parseCapacity(String text) {
        String value = text == null ? "" : text.trim();
        if (value.isEmpty()) {
            return 0;
        }
        int parsed = Integer.parseInt(value);
        if (parsed < 0) {
            throw new NumberFormatException("invalid capacity");
        }
        return parsed;
    }

    private static String plainNumber(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.valueOf(value);
    }

    // ------------------------------------------------------------------
    // create / edit event dialog
    // ------------------------------------------------------------------

    private void eventDialog(JsonObject existing, Runnable onSaved) {
        boolean creating = existing == null;
        Dialog<Void> dialog = new Dialog<>();
        dialog.initOwner(stage);
        dialog.setTitle(t(creating ? "createEvent" : "editEvent"));

        TextField name = textField("eventName", creating ? "" : str(existing, "name"));
        TextArea description = area("eventDescription", creating ? "" : str(existing, "description"), 3);
        TextField location = textField("eventLocation", creating ? "" : str(existing, "location"));
        TextField start = textField("datePrompt", creating ? "" : str(existing, "startDatetime"));
        TextField end = textField("datePrompt", creating ? "" : str(existing, "endDatetime"));
        TextField deadline = textField("datePrompt", creating ? "" : str(existing, "registrationDeadline"));
        TextField opens = textField("datePrompt", creating ? "" : str(existing, "registrationOpens"));
        TextField price = textField("ticketPrice", creating ? "" : plainNumber(dbl(existing, "ticketPrice")));
        TextField currency = textField("currency", creating ? "EGP" : str(existing, "currency"));
        TextField capacity = textField("maxCapacity", creating ? "" : String.valueOf(lng(existing, "maxCapacity")));
        CheckBox paymentRequired = new CheckBox(t("paymentRequired"));
        paymentRequired.setSelected(!creating && boolv(existing, "paymentRequired"));
        TextArea instructions = area("paymentInstructions",
                creating ? "" : str(existing, "paymentInstructions"), 2);
        TextField vodafone = textField("vodafoneCash", creating ? "" : str(existing, "vodafoneCash"));
        TextField instapay = textField("instapay", creating ? "" : str(existing, "instapay"));

        Label errorLabel = wrappedLabel("");
        errorLabel.setStyle("-fx-text-fill:#B00020;");
        errorLabel.setVisible(false);
        errorLabel.setManaged(false);

        // Payment required follows the price for new events until the admin toggles it manually.
        boolean[] paymentTouched = {!creating};
        paymentRequired.setOnAction(e -> paymentTouched[0] = true);
        price.textProperty().addListener((obs, old, value) -> {
            if (creating && !paymentTouched[0]) {
                double parsed;
                try {
                    parsed = parsePrice(value);
                } catch (NumberFormatException ex) {
                    parsed = 0.0;
                }
                paymentRequired.setSelected(parsed > 0);
            }
        });

        // ---- image selection ----
        File[] chosenImage = {null};
        boolean[] removeImage = {false};
        boolean[] imageExists = {!creating && boolv(existing, "imageAvailable")};
        ImageView preview = new ImageView();
        preview.setFitWidth(220);
        preview.setPreserveRatio(true);
        preview.setVisible(false);
        preview.setManaged(false);
        Label imageName = new Label();
        Button remove = button("removeImage", () -> {
        });
        Button choose = button("chooseImage", () -> {
        });
        Runnable[] syncImage = new Runnable[1];
        syncImage[0] = () -> {
            imageName.setText(chosenImage[0] != null ? chosenImage[0].getName()
                    : imageExists[0] ? t("eventImage") : t("none"));
            remove.setDisable(chosenImage[0] == null && !imageExists[0]);
        };
        choose.setOnAction(e -> {
            FileChooser chooser = new FileChooser();
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                    "Images (JPG, PNG, WebP)", "*.jpg", "*.jpeg", "*.png", "*.webp"));
            File file = chooser.showOpenDialog(stage);
            if (file == null) {
                return;
            }
            if (file.length() > MAX_IMAGE_BYTES) {
                error(t("imageTooLarge"));
                return;
            }
            chosenImage[0] = file;
            removeImage[0] = false;
            try {
                Image image = new Image(file.toURI().toString());
                if (!image.isError()) {
                    preview.setImage(image);
                    preview.setVisible(true);
                    preview.setManaged(true);
                }
            } catch (RuntimeException ignored) {
                // Preview is optional; the server validates the image on save.
            }
            syncImage[0].run();
        });
        remove.setOnAction(e -> {
            chosenImage[0] = null;
            removeImage[0] = true;
            imageExists[0] = false;
            preview.setImage(null);
            preview.setVisible(false);
            preview.setManaged(false);
            syncImage[0].run();
        });
        syncImage[0].run();
        if (!creating && boolv(existing, "imageAvailable")) {
            call("GET_EVENT_IMAGE", json("eventId", lng(existing, "id")), img -> {
                Image image = imageFromBase64(str(img, "data"));
                if (image != null && chosenImage[0] == null && !removeImage[0]) {
                    preview.setImage(image);
                    preview.setVisible(true);
                    preview.setManaged(true);
                }
            }, m -> {
            });
        }

        VBox contentBox = new VBox(10,
                fieldBox("eventName", name),
                fieldBox("eventDescription", description),
                pair(fieldBox("eventLocation", location), fieldBox("startDatetime", start)),
                pair(fieldBox("endDatetime", end), fieldBox("registrationDeadline", deadline)),
                pair(fieldBox("registrationOpens", opens), fieldBox("maxCapacity", capacity)),
                pair(fieldBox("ticketPrice", price), fieldBox("currency", currency)),
                paymentRequired,
                fieldBox("paymentInstructions", instructions),
                pair(fieldBox("vodafoneCash", vodafone), fieldBox("instapay", instapay)),
                fieldBox("eventImage", row(choose, remove, imageName)),
                preview,
                errorLabel);
        contentBox.setPadding(new Insets(12));
        ScrollPane scroll = scroll(contentBox);
        scroll.setPrefViewportWidth(640);
        scroll.setPrefViewportHeight(560);
        dialog.getDialogPane().setContent(scroll);

        ButtonType saveType = new ButtonType(t("save"), ButtonBar.ButtonData.OK_DONE);
        ButtonType cancelType = new ButtonType(t("cancel"), ButtonBar.ButtonData.CANCEL_CLOSE);
        dialog.getDialogPane().getButtonTypes().addAll(saveType, cancelType);
        Button saveButton = (Button) dialog.getDialogPane().lookupButton(saveType);
        saveButton.addEventFilter(ActionEvent.ACTION, event -> {
            errorLabel.setVisible(false);
            errorLabel.setManaged(false);
            double parsedPrice;
            int parsedCapacity;
            try {
                parsedPrice = parsePrice(price.getText());
                parsedCapacity = parseCapacity(capacity.getText());
            } catch (NumberFormatException ex) {
                showFormError(errorLabel, t("invalidNumber"));
                event.consume();
                return;
            }
            JsonObject payload = json(
                    "name", name.getText(),
                    "description", description.getText(),
                    "location", location.getText(),
                    "startDatetime", toApiDateTime(start.getText()),
                    "endDatetime", toApiDateTime(end.getText()),
                    "registrationDeadline", toApiDateTime(deadline.getText()),
                    "registrationOpens", toApiDateTime(opens.getText()),
                    "ticketPrice", parsedPrice,
                    "currency", currency.getText().trim(),
                    "maxCapacity", parsedCapacity,
                    "paymentRequired", paymentRequired.isSelected(),
                    "paymentInstructions", instructions.getText(),
                    "vodafoneCash", vodafone.getText(),
                    "instapay", instapay.getText());
            if (!creating) {
                payload.addProperty("eventId", lng(existing, "id"));
            }
            if (removeImage[0]) {
                payload.addProperty("removeImage", true);
            }
            if (chosenImage[0] != null) {
                try {
                    payload.addProperty("imageBase64", Base64.getEncoder()
                            .encodeToString(Files.readAllBytes(chosenImage[0].toPath())));
                } catch (IOException ex) {
                    showFormError(errorLabel, t("failed"));
                    event.consume();
                    return;
                }
            }
            saveButton.setDisable(true);
            event.consume();
            call(creating ? "CREATE_EVENT" : "UPDATE_EVENT", payload, r -> {
                dialog.setResult(null);
                dialog.close();
                javafx.application.Platform.runLater(() -> {
                    info(t("eventSaved"));
                    onSaved.run();
                });
            }, m -> {
                saveButton.setDisable(false);
                showFormError(errorLabel, m);
            });
        });
        dialog.showAndWait();
    }

    // ------------------------------------------------------------------
    // registrations tab
    // ------------------------------------------------------------------

    private Node registrationsTab() {
        Runnable[] reload = new Runnable[1];
        EventPicker picker = new EventPicker(() -> reload[0].run());
        picker.combo.setPrefWidth(380);

        ComboBox<String> status = new ComboBox<>();
        status.getItems().addAll("pending", "accepted", "rejected");
        status.setValue("pending");
        status.setConverter(stringConverter(this::locStatus));
        TextField query = field("search");

        Label eventName = titleLabel(t("noEventSelected"));
        Label counts = wrappedLabel("");
        VBox summary = card(eventName, counts);

        TableView<JsonObject> table = grid(
                col("id", r -> String.valueOf(lng(r, "id"))),
                col("name", r -> str(r, "name")),
                col("phone", r -> str(r, "phone")),
                col("email", r -> str(r, "email")),
                col("status", r -> locStatus(str(r, "status"))),
                col("attendeesCount", r -> String.valueOf(arr(r, "attendees").size())),
                col("paymentProofAvailable", r -> yesNo(boolv(r, "paymentProofAvailable"))),
                col("note", r -> str(r, "note")),
                col("createdAt", r -> dateText(str(r, "createdAt"))));

        Button approve = button("accept", () -> decide(table, "accept", reload[0]));
        Button reject = button("reject", () -> decide(table, "reject", reload[0]));
        Button proof = button("proof", () -> {
            JsonObject row = selected(table);
            if (row == null) {
                info(t("selectRow"));
                return;
            }
            if (!boolv(row, "paymentProofAvailable")) {
                info(t("noPaymentProof"));
                return;
            }
            call("ADMIN_GET_PAYMENT_PROOF",
                    json("eventId", selectedEventId, "registrationId", lng(row, "id")),
                    r -> popupImage(r, t("paymentProof") + " — " + str(row, "name")));
        });
        Button tickets = button("tickets", () -> {
            JsonObject row = selected(table);
            if (row == null) {
                info(t("selectRow"));
                return;
            }
            VBox list = box(titleLabel(t("ticketsFor") + ": " + str(row, "name")));
            JsonArray attendees = arr(row, "attendees");
            if (attendees.isEmpty()) {
                list.getChildren().add(wrappedLabel(t("none")));
            }
            for (JsonElement element : attendees) {
                JsonObject attendee = element.getAsJsonObject();
                Button button = new Button(str(attendee, "name") + " · " + str(attendee, "email")
                        + (boolv(attendee, "used") ? " · " + t("used") : ""));
                button.setOnAction(e -> call("ADMIN_GET_TICKET_QR",
                        json("eventId", selectedEventId, "attendeeId", lng(attendee, "id")),
                        r -> popupImage(r, str(r, "name") + " · " + str(r, "ticketStatus"))));
                list.getChildren().add(button);
            }
            popup(list);
        });

        reload[0] = () -> {
            if (selectedEventId <= 0) {
                fill(table, new JsonArray());
                eventName.setText(t("noEventSelected"));
                counts.setText("");
                return;
            }
            call("ADMIN_LIST_REGISTRATIONS",
                    json("eventId", selectedEventId, "status", status.getValue(), "query", query.getText()), r -> {
                        fill(table, arr(r, "rows"));
                        eventName.setText(str(r, "eventName"));
                        JsonObject c = obj(r, "counts");
                        counts.setText(t("pending") + ": " + lng(c, "pending")
                                + "   " + t("accepted") + ": " + lng(c, "accepted")
                                + "   " + t("rejected") + ": " + lng(c, "rejected"));
                    });
        };
        status.setOnAction(e -> reload[0].run());
        query.setOnAction(e -> reload[0].run());

        HBox pickerRow = row(new Label(t("event")), picker.combo);
        HBox filters = row(status, query, button("search", () -> reload[0].run()));
        HBox actions = row(approve, reject, proof, tickets);
        VBox content = new VBox(12, pickerRow, summary, filters, table, actions);
        content.setPadding(new Insets(16));
        VBox.setVgrow(table, Priority.ALWAYS);
        picker.reload();
        return content;
    }

    private void decide(TableView<JsonObject> table, String action, Runnable reload) {
        JsonObject row = selected(table);
        if (row == null) {
            info(t("selectRow"));
            return;
        }
        String question = "accept".equals(action) ? t("decideAccept") : t("decideReject");
        if (!confirm(question + ": " + str(row, "name") + "?")) {
            return;
        }
        TextInputDialog noteDialog = new TextInputDialog();
        noteDialog.initOwner(stage);
        noteDialog.setTitle(t("accept".equals(action) ? "accept" : "reject"));
        noteDialog.setHeaderText(str(row, "name"));
        noteDialog.setContentText(t("notePrompt"));
        Optional<String> note = noteDialog.showAndWait();
        if (note.isEmpty()) {
            return;
        }
        call("ADMIN_DECIDE", json("eventId", selectedEventId, "registrationId", lng(row, "id"),
                "action", action, "note", note.get()), r -> reload.run());
    }

    // ------------------------------------------------------------------
    // attendees & QR tab
    // ------------------------------------------------------------------

    private Node attendeesTab() {
        Runnable[] reload = new Runnable[1];
        EventPicker picker = new EventPicker(() -> reload[0].run());
        picker.combo.setPrefWidth(380);
        TextField query = field("search");
        Label eventName = wrappedLabel("");

        TableView<JsonObject> table = grid(
                col("id", a -> String.valueOf(lng(a, "attendeeId"))),
                col("registrationId", a -> String.valueOf(lng(a, "registrationId"))),
                col("name", a -> str(a, "name")),
                col("email", a -> str(a, "email")),
                col("leader", a -> yesNo(boolv(a, "leader"))),
                col("status", a -> locStatus(str(a, "registrationStatus"))),
                col("ticketStatus", a -> boolv(a, "used") ? t("used") : t("valid")),
                col("checkedInAt", a -> dateText(str(a, "usedAt"))));

        Button ticket = button("ticketQr", () -> {
            JsonObject row = selected(table);
            if (row == null) {
                info(t("selectRow"));
                return;
            }
            if (!boolv(row, "ticketAvailable")) {
                info(t("noTicketYet"));
                return;
            }
            call("ADMIN_GET_TICKET_QR",
                    json("eventId", selectedEventId, "attendeeId", lng(row, "attendeeId")),
                    r -> popupImage(r, str(r, "name") + " · " + str(r, "ticketStatus")));
        });
        Button resend = button("resendTicket", () -> {
            JsonObject row = selected(table);
            if (row == null) {
                info(t("selectRow"));
                return;
            }
            if (!boolv(row, "ticketAvailable")) {
                info(t("noTicketYet"));
                return;
            }
            call("ADMIN_RESEND_TICKET",
                    json("eventId", selectedEventId, "attendeeId", lng(row, "attendeeId")),
                    r -> info(boolv(r, "sent") ? t("resendSent") : t("resendFailed")));
        });
        onDoubleClick(table, () -> {
            if (selected(table) != null && !ticket.isDisable()) {
                ticket.fire();
            }
        });

        reload[0] = () -> {
            eventName.setText("");
            if (selectedEventId <= 0) {
                fill(table, new JsonArray());
                return;
            }
            call("ADMIN_LIST_ATTENDEES", json("eventId", selectedEventId, "query", query.getText()), r -> {
                fill(table, arr(r, "attendees"));
                eventName.setText(str(r, "eventName"));
            });
        };
        query.setOnAction(e -> reload[0].run());

        HBox pickerRow = row(new Label(t("event")), picker.combo, eventName);
        HBox filters = row(query, button("search", () -> reload[0].run()), spacer(),
                button("refresh", () -> reload[0].run()));
        HBox actions = row(ticket, resend);
        VBox content = new VBox(12, pickerRow, filters, table, actions);
        content.setPadding(new Insets(16));
        VBox.setVgrow(table, Priority.ALWAYS);
        picker.reload();
        return content;
    }

    // ------------------------------------------------------------------
    // reports tab
    // ------------------------------------------------------------------

    private Node reportsTab() {
        Runnable[] reload = new Runnable[1];
        EventPicker picker = new EventPicker(() -> reload[0].run());
        picker.combo.setPrefWidth(380);

        Label stats = wrappedLabel("");
        Label rows = wrappedLabel("");
        TextArea preview = area("", "", 14);
        preview.setEditable(false);
        preview.getStyleClass().add("csv");
        String[] csv = {null};
        String[] filename = {null};

        Button generate = button("generateReport", () -> {
            if (selectedEventId <= 0) {
                info(t("noEventSelected"));
                return;
            }
            call("ADMIN_REPORT_CSV", json("eventId", selectedEventId), r -> {
                csv[0] = str(r, "csv");
                filename[0] = str(r, "filename");
                preview.setText(csv[0]);
                rows.setText(t("reportRows") + ": " + lng(r, "rowCount") + " — " + str(r, "eventName"));
            });
        });
        Button save = button("saveCsv", () -> {
            if (csv[0] == null) {
                info(t("generateReport"));
                return;
            }
            FileChooser chooser = new FileChooser();
            chooser.setInitialFileName(filename[0] == null || filename[0].isBlank()
                    ? "report.csv" : filename[0]);
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV", "*.csv"));
            File file = chooser.showSaveDialog(stage);
            if (file == null) {
                return;
            }
            try (OutputStream out = Files.newOutputStream(file.toPath())) {
                out.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
                out.write(csv[0].getBytes(StandardCharsets.UTF_8));
                info(t("csvSaved"));
            } catch (IOException ex) {
                error(t("failed"));
            }
        });

        reload[0] = () -> {
            csv[0] = null;
            filename[0] = null;
            preview.clear();
            rows.setText("");
            if (selectedEventId <= 0) {
                stats.setText(t("noEventSelected"));
                return;
            }
            call("GET_EVENT_STATISTICS", json("eventId", selectedEventId), r -> {
                stats.setText(t("status") + ": " + locStatus(str(r, "status"))
                        + " · " + locAvailability(str(r, "availability"))
                        + "\n" + t("reservedSeats") + ": " + lng(r, "reservedSeats")
                        + " / " + lng(r, "maxCapacity")
                        + "   " + t("remainingSeats") + ": " + lng(r, "remainingCapacity")
                        + "\n" + t("totalRegistrations") + ": " + lng(r, "totalRegistrations")
                        + "   " + t("pendingRegistrations") + ": " + lng(r, "pendingRegistrations")
                        + "   " + t("approvedRegistrations") + ": " + lng(r, "approvedRegistrations")
                        + "   " + t("rejectedRegistrations") + ": " + lng(r, "rejectedRegistrations")
                        + "\n" + t("approvedAttendees") + ": " + lng(r, "approvedAttendees")
                        + "   " + t("checkedInAttendees") + ": " + lng(r, "checkedInAttendees")
                        + "   " + t("attendance") + ": " + dbl(r, "attendancePercentage") + "%");
            });
        };

        HBox pickerRow = row(new Label(t("event")), picker.combo);
        HBox actions = row(generate, save, rows);
        VBox content = new VBox(12, pickerRow, card(stats), actions, preview);
        content.setPadding(new Insets(16));
        VBox.setVgrow(preview, Priority.ALWAYS);
        picker.reload();
        return content;
    }

    // ------------------------------------------------------------------
    // volunteers tab
    // ------------------------------------------------------------------

    private Node volunteersTab() {
        TextField name = field("name");
        ComboBox<EventOption> eventChoice = new ComboBox<>();
        eventChoice.setMaxWidth(Double.MAX_VALUE);
        eventChoice.setConverter(stringConverter(EventOption::toString));
        eventChoice.setDisable(true);
        eventChoice.setPrefWidth(300);

        TableView<JsonObject> table = grid(
                col("id", v -> String.valueOf(lng(v, "id"))),
                col("name", v -> str(v, "name")),
                col("active", v -> yesNo(boolv(v, "active"))),
                col("lastSeen", v -> dateText(str(v, "lastSeen"))),
                col("assignedEvents", v -> {
                    List<String> names = new ArrayList<>();
                    for (JsonElement element : arr(v, "events")) {
                        if (element != null && element.isJsonObject()) {
                            names.add(str(element.getAsJsonObject(), "name"));
                        }
                    }
                    return names.isEmpty() ? t("noAssignedEvents")
                            : String.join(isArabic() ? "، " : ", ", names);
                }));

        Runnable[] load = new Runnable[1];
        Runnable[] syncButtons = new Runnable[1];
        Runnable[] refreshChoices = new Runnable[1];

        Button[] addRef = new Button[1];
        Button add = button("addVolunteer", () -> {
            JsonObject payload = json("name", name.getText());
            EventOption choice = eventChoice.getValue();
            if (choice != null && choice.id() > 0) {
                payload.addProperty("eventId", choice.id());
            }
            addRef[0].setDisable(true);
            call("ADMIN_ADD_VOLUNTEER", payload, r -> {
                addRef[0].setDisable(false);
                name.clear();
                showVolunteerToken(r);
                load[0].run();
                refreshChoices[0].run();
            }, m -> {
                addRef[0].setDisable(false);
                error(m);
            });
        });
        addRef[0] = add;
        name.setOnAction(e -> add.fire());

        Button toggle = button("toggle", () -> {
            JsonObject row = selected(table);
            if (row == null) {
                info(t("selectRow"));
                return;
            }
            if (!confirm(t("confirmToggleVolunteer") + "\n" + str(row, "name"))) {
                return;
            }
            call("ADMIN_TOGGLE_VOLUNTEER",
                    json("volunteerId", lng(row, "id"), "active", !boolv(row, "active")),
                    r -> load[0].run());
        });
        Button assign = button("assignTo", () -> {
            JsonObject row = selected(table);
            if (row == null) {
                info(t("selectRow"));
                return;
            }
            loadEventOptions(options -> {
                if (options.isEmpty()) {
                    info(t("noEvents"));
                    return;
                }
                ChoiceDialog<EventOption> choice = new ChoiceDialog<>(options.get(0), options);
                choice.initOwner(stage);
                choice.setTitle(t("assignTo"));
                choice.setHeaderText(str(row, "name"));
                choice.setContentText(t("event"));
                choice.showAndWait().ifPresent(option -> call("ADMIN_ASSIGN_VOLUNTEER",
                        json("volunteerId", lng(row, "id"), "eventId", option.id()),
                        r -> load[0].run()));
            });
        });
        Button unassign = button("removeFrom", () -> {
            JsonObject row = selected(table);
            if (row == null) {
                info(t("selectRow"));
                return;
            }
            List<EventOption> options = new ArrayList<>();
            for (JsonElement element : arr(row, "events")) {
                if (element != null && element.isJsonObject()) {
                    JsonObject event = element.getAsJsonObject();
                    options.add(new EventOption(lng(event, "id"), str(event, "name"), str(event, "status")));
                }
            }
            if (options.isEmpty()) {
                info(t("noAssignedEvents"));
                return;
            }
            ChoiceDialog<EventOption> choice = new ChoiceDialog<>(options.get(0), options);
            choice.initOwner(stage);
            choice.setTitle(t("removeFrom"));
            choice.setHeaderText(str(row, "name"));
            choice.setContentText(t("event"));
            choice.showAndWait().ifPresent(option -> call("ADMIN_UNASSIGN_VOLUNTEER",
                    json("volunteerId", lng(row, "id"), "eventId", option.id()),
                    r -> load[0].run()));
        });

        syncButtons[0] = () -> {
            boolean none = selected(table) == null;
            toggle.setDisable(none);
            assign.setDisable(none);
            unassign.setDisable(none);
        };
        table.getSelectionModel().selectedItemProperty().addListener((obs, old, sel) -> {
            if (syncButtons[0] != null) {
                syncButtons[0].run();
            }
        });

        load[0] = () -> call("ADMIN_LIST_VOLUNTEERS", json(), r -> {
            fill(table, arr(r, "volunteers"));
            syncButtons[0].run();
        });
        refreshChoices[0] = () -> loadEventOptions(options -> {
            List<EventOption> choices = new ArrayList<>();
            choices.add(new EventOption(0, t("none"), ""));
            choices.addAll(options);
            EventOption keep = choices.get(0);
            EventOption previous = eventChoice.getValue();
            if (previous != null) {
                for (EventOption option : choices) {
                    if (option.id() == previous.id()) {
                        keep = option;
                        break;
                    }
                }
            }
            eventChoice.getItems().setAll(choices);
            eventChoice.setValue(keep);
            eventChoice.setDisable(false);
        });

        HBox addRow = row(name, eventChoice, add, spacer(), button("refresh", () -> {
            load[0].run();
            refreshChoices[0].run();
        }));
        HBox actions = row(toggle, assign, unassign);
        VBox content = new VBox(12, addRow, table, actions);
        content.setPadding(new Insets(16));
        VBox.setVgrow(table, Priority.ALWAYS);
        load[0].run();
        refreshChoices[0].run();
        return content;
    }

    private void showVolunteerToken(JsonObject response) {
        TextField tokenField = new TextField(str(response, "token"));
        tokenField.setEditable(false);
        tokenField.setPrefWidth(360);
        Button copy = button("copy", () -> {
            ClipboardContent clipboard = new ClipboardContent();
            clipboard.putString(tokenField.getText());
            Clipboard.getSystemClipboard().setContent(clipboard);
        });
        StringBuilder events = new StringBuilder();
        for (JsonElement element : arr(response, "events")) {
            if (element != null && element.isJsonObject()) {
                appendLine(events, str(element.getAsJsonObject(), "name"));
            }
        }
        VBox content = box(titleLabel(t("volunteerAdded") + ": " + str(response, "name")),
                wrappedLabel(t("volunteerLink")),
                row(tokenField, copy));
        if (!events.isEmpty()) {
            content.getChildren().add(wrappedLabel(t("assignedEvents") + ": " + events));
        }
        popup(content);
    }
}
