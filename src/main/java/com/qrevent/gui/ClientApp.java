package com.qrevent.gui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.OverrunStyle;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.TilePane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import javafx.stage.FileChooser;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Participant front end: discover published events as image cards, open the
 * details of one event, register for that exact event (with companions and
 * optional payment proof), and look up an existing registration with its
 * registration id + email to see its status and ticket QR codes.
 */
public class ClientApp extends Gui {

    private static final double CARD_WIDTH = 304;
    private static final double CARD_IMAGE_HEIGHT = 171; // 16:9 cover area
    private static final double CARD_HEIGHT = 440;
    private static final double CARD_GAP = 18;
    private static final double DETAIL_IMAGE_MAX_WIDTH = 860;
    private static final double DETAIL_IMAGE_MAX_HEIGHT = 320;

    /** Kept across language switches so the selected event stays selected. */
    private long selectedEventId;

    // ---- decoded event cover images (FX thread only) ----
    private final EventImageCache imageCache = new EventImageCache();
    private final Set<Long> imageFailed = new HashSet<>();
    private final Map<Long, List<ImageWaiter>> imageWaiters = new HashMap<>();

    private record ImageWaiter(Consumer<Image> onLoaded, Runnable onUnavailable) {
    }

    @Override
    protected Node view() {
        TabPane tabs = new TabPane();
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        tabs.getTabs().addAll(tab("availableEvents", new EventsTab().node()), tab("myRegistrations", lookupTab()));
        return tabs;
    }

    private Tab tab(String key, Node content) {
        Tab tab = new Tab(t(key), content);
        tab.setClosable(false);
        return tab;
    }

    // ------------------------------------------------------------------
    // event images: one request per event, decoded off the FX thread, cached
    // ------------------------------------------------------------------

    /**
     * Delivers the decoded cover image of {@code eventId} on the FX thread.
     * Cached images are returned immediately; concurrent requests for the same
     * event share one network call; failures fall back to the placeholder and
     * are not retried until the list is explicitly refreshed.
     */
    private void loadEventImage(long eventId, Consumer<Image> onLoaded, Runnable onUnavailable) {
        if (eventId <= 0) {
            onUnavailable.run();
            return;
        }
        Image cached = imageCache.get(eventId);
        if (cached != null) {
            onLoaded.accept(cached);
            return;
        }
        if (imageFailed.contains(eventId)) {
            onUnavailable.run();
            return;
        }
        List<ImageWaiter> pending = imageWaiters.get(eventId);
        if (pending != null) {
            pending.add(new ImageWaiter(onLoaded, onUnavailable));
            return;
        }
        pending = new ArrayList<>();
        pending.add(new ImageWaiter(onLoaded, onUnavailable));
        imageWaiters.put(eventId, pending);

        callSilent("GET_EVENT_IMAGE", json("eventId", eventId), response -> {
            // Never attach an image the server labelled as a different event.
            long answeredId = lng(response, "eventId");
            String data = str(response, "data");
            if ((answeredId != 0 && answeredId != eventId) || !EventImageCache.acceptable(data)) {
                finishEventImage(eventId, null);
                return;
            }
            CompletableFuture.supplyAsync(() -> EventImageCache.decode(data))
                    .whenComplete((image, failure) -> Platform.runLater(
                            () -> finishEventImage(eventId, failure == null ? image : null)));
        }, message -> finishEventImage(eventId, null));
    }

    private void finishEventImage(long eventId, Image image) {
        if (image != null) {
            imageCache.put(eventId, image);
            imageFailed.remove(eventId);
        } else {
            imageFailed.add(eventId);
        }
        List<ImageWaiter> waiters = imageWaiters.remove(eventId);
        if (waiters == null) {
            return;
        }
        for (ImageWaiter waiter : waiters) {
            try {
                if (image != null) {
                    waiter.onLoaded().accept(image);
                } else {
                    waiter.onUnavailable().run();
                }
            } catch (RuntimeException ignored) {
                // A detached card must not stop the other waiters from updating.
            }
        }
    }

    // ------------------------------------------------------------------
    // available events (card grid + details + registration)
    // ------------------------------------------------------------------

    private final class EventsTab {

        private final StackPane pages = new StackPane();
        private final VBox browse = new VBox(8);
        private final BorderPane detailPage = new BorderPane();
        private final TilePane cardGrid = new TilePane();
        private final ScrollPane cardsScroll = new ScrollPane(cardGrid);
        private final Label empty = wrappedLabel(t("noEvents"));
        private final Label loadError = wrappedLabel("");
        private final VBox detailHolder = new VBox(14);
        private final ScrollPane detailScroll;
        private final Button refresh;

        // registration form (kept in sync with the event shown in details)
        private final TextField name = field("fullName");
        private final TextField email = field("email");
        private final TextField phone = field("phone");
        private final VBox companionBox = new VBox(6);
        private final List<TextField[]> companions = new ArrayList<>();
        private final List<HBox> companionRows = new ArrayList<>();
        private final Button addCompanion = button("companion", () -> {
        });
        private final Label note = wrappedLabel("");
        private final File[] proof = {null};
        private final Label proofName = new Label(t("noFile"));
        private final Button pickProof;
        private final Button submit = button("register", () -> {
        });
        private final VBox formFields;
        private final VBox registerCard;

        private JsonObject selectedEvent;
        private long formEventId;
        private long detailEventId;
        private long detailRequest;

        EventsTab() {
            // ---- browse page: responsive card grid ----
            refresh = button("refresh", () -> loadEvents(true));
            HBox header = row(titleLabel(t("availableEvents")), spacer(), refresh);

            empty.getStyleClass().add("eventsPlaceholder");
            empty.setMaxWidth(Double.MAX_VALUE);
            empty.setMaxHeight(Double.MAX_VALUE);
            empty.setAlignment(Pos.CENTER);
            setShown(empty, false);

            loadError.getStyleClass().add("eventsError");
            setShown(loadError, false);

            cardGrid.setHgap(CARD_GAP);
            cardGrid.setVgap(CARD_GAP);
            cardGrid.setAlignment(Pos.TOP_CENTER);
            cardGrid.setPrefTileWidth(CARD_WIDTH);
            cardGrid.setPrefTileHeight(CARD_HEIGHT);
            cardGrid.setPrefColumns(3);
            cardGrid.setPadding(new Insets(6, 6, 26, 6));

            cardsScroll.setFitToWidth(true);
            cardsScroll.setFitToHeight(true);
            cardsScroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            cardsScroll.setPannable(true);
            cardsScroll.getStyleClass().add("cardsScroll");
            cardsScroll.viewportBoundsProperty().addListener((obs, old, bounds) -> {
                // grid padding (6px each side) plus a small margin for the vertical scrollbar
                double usable = bounds.getWidth() - 12 - 4;
                int columns = (int) Math.max(1, Math.floor((usable + CARD_GAP) / (CARD_WIDTH + CARD_GAP)));
                if (columns != cardGrid.getPrefColumns()) {
                    cardGrid.setPrefColumns(columns);
                }
            });

            VBox.setVgrow(cardsScroll, Priority.ALWAYS);
            setShown(cardsScroll, false);
            browse.getChildren().addAll(header, loadError, empty, cardsScroll);
            browse.setPadding(new Insets(14, 18, 14, 18));

            // ---- details page ----
            detailHolder.setMaxWidth(980);
            VBox detailWrapper = new VBox(detailHolder);
            detailWrapper.setAlignment(Pos.TOP_CENTER);
            detailWrapper.setPadding(new Insets(8, 18, 26, 18));
            detailScroll = new ScrollPane(detailWrapper);
            detailScroll.setFitToWidth(true);
            detailScroll.getStyleClass().add("cardsScroll");
            Button back = button("backToEvents", this::closeDetails);
            HBox detailHeader = row(back, spacer());
            detailHeader.setPadding(new Insets(14, 18, 0, 18));
            detailPage.setTop(detailHeader);
            detailPage.setCenter(detailScroll);
            setShown(detailPage, false);

            pages.getChildren().addAll(browse, detailPage);

            // ---- registration form ----
            note.getStyleClass().add("registerNote");
            setShown(note, false);
            pickProof = button("paymentProof", this::chooseProof);
            addCompanion.setOnAction(e -> addCompanion());
            addCompanion.setDisable(true);
            submit.setOnAction(e -> submitRegistration());
            submit.setDisable(true);

            formFields = new VBox(8,
                    new Label(t("fullName")), name,
                    new Label(t("email")), email,
                    new Label(t("phone")), phone,
                    addCompanion, companionBox,
                    row(pickProof, proofName));
            formFields.setDisable(true);
            registerCard = card(titleLabel(t("registerTitle")), note, formFields, submit);
        }

        Node node() {
            loadEvents(false);
            return pages;
        }

        // ---------- browse ----------

        private void loadEvents(boolean clearImages) {
            if (clearImages) {
                imageCache.clear();
                imageFailed.clear();
            }
            call("GET_PUBLISHED_EVENTS", json(), response -> {
                setShown(loadError, false);
                JsonArray events = arr(response, "events");
                List<Node> cards = new ArrayList<>();
                boolean selectedStillListed = false;
                for (JsonElement element : events) {
                    if (element == null || !element.isJsonObject()) {
                        continue;
                    }
                    JsonObject event = element.getAsJsonObject();
                    long id = lng(event, "id");
                    if (id <= 0) {
                        continue;
                    }
                    cards.add(buildCard(event));
                    if (selectedEventId > 0 && id == selectedEventId) {
                        selectedStillListed = true;
                    }
                }
                cardGrid.getChildren().setAll(cards);
                boolean any = !cards.isEmpty();
                setShown(cardsScroll, any);
                setShown(empty, !any);
                if (selectedEventId > 0 && selectedStillListed) {
                    // Restore the open event, e.g. after switching language.
                    openDetails(selectedEventId);
                } else {
                    selectedEventId = 0;
                }
            }, message -> {
                loadError.setText(t("eventsLoadError"));
                setShown(loadError, true);
            });
        }

        private VBox buildCard(JsonObject event) {
            long eventId = lng(event, "id");
            String availability = EventPresentation.availability(event);

            // image area: real cover from GET_EVENT_IMAGE, spinner while loading, placeholder otherwise
            StackPane imageArea = new StackPane();
            imageArea.getStyleClass().add("eventImageArea");
            imageArea.setMinSize(CARD_WIDTH, CARD_IMAGE_HEIGHT);
            imageArea.setPrefSize(CARD_WIDTH, CARD_IMAGE_HEIGHT);
            imageArea.setMaxSize(CARD_WIDTH, CARD_IMAGE_HEIGHT);

            ProgressIndicator spinner = new ProgressIndicator();
            spinner.setPrefSize(28, 28);
            spinner.setMaxSize(28, 28);
            spinner.getStyleClass().add("eventSpinner");

            Label placeholder = new Label(t("noEventImage"));
            placeholder.getStyleClass().add("eventImagePlaceholder");
            placeholder.setWrapText(true);
            placeholder.setMaxWidth(CARD_WIDTH - 48);

            ImageView imageView = new ImageView();
            imageView.setFitWidth(CARD_WIDTH);
            imageView.setFitHeight(CARD_IMAGE_HEIGHT);
            imageView.setPreserveRatio(true);
            imageView.setSmooth(true);
            Rectangle clip = new Rectangle(CARD_WIDTH, CARD_IMAGE_HEIGHT);
            clip.setArcWidth(24);
            clip.setArcHeight(24);
            imageView.setClip(clip);

            Label badge = new Label(locAvailability(availability));
            badge.getStyleClass().addAll("badge", EventPresentation.badgeStyleClass(event));
            StackPane.setAlignment(badge, Pos.TOP_LEFT);
            StackPane.setMargin(badge, new Insets(10));

            setShown(imageView, false);
            setShown(spinner, false);
            setShown(placeholder, false);
            imageArea.getChildren().addAll(placeholder, imageView, spinner, badge);

            if (boolv(event, "imageAvailable")) {
                setShown(spinner, true);
                loadEventImage(eventId, image -> {
                    imageView.setImage(image);
                    setShown(imageView, true);
                    setShown(spinner, false);
                    setShown(placeholder, false);
                }, () -> {
                    setShown(spinner, false);
                    setShown(placeholder, true);
                });
            } else {
                setShown(placeholder, true);
            }

            // text content
            String eventName = str(event, "name");
            Label title = new Label(eventName);
            title.getStyleClass().add("eventCardTitle");
            title.setMaxWidth(Double.MAX_VALUE);
            title.setTextOverrun(OverrunStyle.ELLIPSIS);
            title.setTooltip(new Tooltip(eventName));

            Label description = new Label(EventPresentation.shortDescription(event, 120));
            description.getStyleClass().add("eventCardDesc");
            description.setWrapText(true);
            description.setMaxWidth(Double.MAX_VALUE);
            description.setMinHeight(38);
            description.setPrefHeight(38);
            description.setMaxHeight(38);

            String location = str(event, "location").trim();
            if (location.isEmpty()) {
                location = "—";
            }
            Label locationLine = cardInfo(t("eventLocationLabel") + ": " + location);
            locationLine.setTooltip(new Tooltip(location));
            Label priceLine = cardInfo(t("price") + ": " + EventPresentation.priceLabel(event, ClientApp.this::t));
            priceLine.getStyleClass().add("eventCardPrice");
            VBox info = new VBox(4,
                    cardInfo(t("eventDateTime") + ": " + dateText(str(event, "startDatetime"))),
                    locationLine,
                    priceLine,
                    cardInfo(EventPresentation.seatsText(event, ClientApp.this::t)));

            Button details = button("viewDetails", () -> openDetails(eventId));
            details.getStyleClass().add("eventCardButton");
            details.setMaxWidth(Double.MAX_VALUE);

            Region gap = new Region();
            VBox.setVgrow(gap, Priority.ALWAYS);
            VBox body = new VBox(6, title, description, info, gap, details);
            body.setPadding(new Insets(12, 14, 14, 14));
            body.setMaxHeight(Double.MAX_VALUE);

            VBox card = new VBox(0, imageArea, body);
            card.getStyleClass().add("eventCard");
            card.setMinSize(CARD_WIDTH, CARD_HEIGHT);
            card.setPrefSize(CARD_WIDTH, CARD_HEIGHT);
            card.setMaxSize(CARD_WIDTH, CARD_HEIGHT);
            card.setCursor(Cursor.HAND);
            VBox.setVgrow(body, Priority.ALWAYS);
            card.setOnMouseClicked(e -> {
                if (!insideButton(e.getTarget())) {
                    openDetails(eventId);
                }
            });
            return card;
        }

        // ---------- details ----------

        private void openDetails(long eventId) {
            if (eventId <= 0) {
                return;
            }
            detailEventId = eventId;
            long request = ++detailRequest;

            VBox loading = new VBox(12);
            loading.setAlignment(Pos.CENTER);
            loading.setPadding(new Insets(70, 20, 70, 20));
            ProgressIndicator progress = new ProgressIndicator();
            progress.setPrefSize(36, 36);
            progress.setMaxSize(36, 36);
            loading.getChildren().addAll(progress, wrappedLabel(t("loading")));
            detailHolder.getChildren().setAll(loading);
            showPage(true);

            call("GET_EVENT_DETAILS", json("eventId", eventId), response -> {
                if (request != detailRequest || detailEventId != eventId) {
                    return;
                }
                JsonObject event = obj(response, "event");
                if (lng(event, "id") != eventId || str(event, "name").isBlank()) {
                    showDetailsError();
                    return;
                }
                detailHolder.getChildren().setAll(buildDetails(event));
            }, message -> {
                if (request != detailRequest || detailEventId != eventId) {
                    return;
                }
                showDetailsError();
            });
        }

        private void closeDetails() {
            detailRequest++;
            detailEventId = 0;
            selectedEvent = null;
            selectedEventId = 0;
            showPage(false);
        }

        private void showPage(boolean detail) {
            setShown(browse, !detail);
            setShown(detailPage, detail);
            if (detail) {
                detailScroll.setVvalue(0);
            }
        }

        private void showDetailsError() {
            selectedEvent = null;
            Label message = wrappedLabel(t("detailsLoadError"));
            message.getStyleClass().add("eventsError");
            message.setMaxWidth(520);
            Button retry = button("refresh", () -> {
                if (detailEventId > 0) {
                    openDetails(detailEventId);
                }
            });
            VBox box = new VBox(12, message, retry);
            box.setAlignment(Pos.CENTER);
            box.setPadding(new Insets(60, 20, 60, 20));
            detailHolder.getChildren().setAll(box);
        }

        private List<Node> buildDetails(JsonObject event) {
            long eventId = lng(event, "id");
            if (formEventId != 0 && formEventId != eventId) {
                resetForm();
                addCompanion.setDisable(true);
            }
            formEventId = eventId;
            selectedEventId = eventId;
            selectedEvent = event;

            boolean open = EventPresentation.canRegister(event);
            boolean paymentRequired = EventPresentation.paymentRequired(event);
            String availability = EventPresentation.availability(event);

            // ---- hero image ----
            ImageView heroImage = new ImageView();
            heroImage.setFitWidth(DETAIL_IMAGE_MAX_WIDTH);
            heroImage.setFitHeight(DETAIL_IMAGE_MAX_HEIGHT);
            heroImage.setPreserveRatio(true);
            heroImage.setSmooth(true);
            Rectangle heroClip = new Rectangle();
            heroClip.setArcWidth(28);
            heroClip.setArcHeight(28);
            heroImage.layoutBoundsProperty().addListener((obs, old, bounds) -> {
                heroClip.setWidth(bounds.getWidth());
                heroClip.setHeight(bounds.getHeight());
            });
            heroImage.setClip(heroClip);

            ProgressIndicator heroSpinner = new ProgressIndicator();
            heroSpinner.setPrefSize(34, 34);
            heroSpinner.setMaxSize(34, 34);
            heroSpinner.getStyleClass().add("eventSpinner");

            Label heroPlaceholder = new Label(t("noEventImage"));
            heroPlaceholder.getStyleClass().add("eventImagePlaceholder");

            StackPane hero = new StackPane(heroPlaceholder, heroImage, heroSpinner);
            hero.getStyleClass().add("eventHero");
            hero.setMinHeight(200);
            hero.setPrefHeight(320);

            setShown(heroImage, false);
            setShown(heroSpinner, false);
            setShown(heroPlaceholder, false);
            if (boolv(event, "imageAvailable")) {
                setShown(heroSpinner, true);
                loadEventImage(eventId, image -> {
                    heroImage.setImage(image);
                    setShown(heroImage, true);
                    setShown(heroSpinner, false);
                    setShown(heroPlaceholder, false);
                }, () -> {
                    setShown(heroSpinner, false);
                    setShown(heroPlaceholder, true);
                });
            } else {
                hero.setPrefHeight(180);
                setShown(heroPlaceholder, true);
            }

            // ---- title + availability badge ----
            Label title = titleLabel(str(event, "name"));
            title.getStyleClass().add("detailTitle");
            title.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(title, Priority.ALWAYS);
            Label badge = new Label(locAvailability(availability));
            badge.getStyleClass().addAll("badge", EventPresentation.badgeStyleClass(event));
            badge.setMinWidth(Region.USE_PREF_SIZE);
            HBox titleRow = row(title, badge);
            titleRow.setAlignment(Pos.CENTER_LEFT);

            // ---- key facts ----
            String location = str(event, "location").trim();
            GridPane facts = new GridPane();
            facts.getStyleClass().add("eventDetailPanel");
            facts.setHgap(18);
            facts.setVgap(12);
            ColumnConstraints half1 = new ColumnConstraints();
            half1.setPercentWidth(50);
            half1.setHgrow(Priority.ALWAYS);
            ColumnConstraints half2 = new ColumnConstraints();
            half2.setPercentWidth(50);
            half2.setHgrow(Priority.ALWAYS);
            facts.getColumnConstraints().addAll(half1, half2);

            List<Node> cells = new ArrayList<>();
            cells.add(infoCell(t("startDatetime"), dateText(str(event, "startDatetime"))));
            cells.add(infoCell(t("endDatetime"), dateText(str(event, "endDatetime"))));
            cells.add(infoCell(t("eventLocationLabel"), location.isEmpty() ? "—" : location));
            cells.add(infoCell(t("price"), EventPresentation.priceLabel(event, ClientApp.this::t)));
            cells.add(infoCell(t("seats"),
                    Math.max(0, lng(event, "remainingSeats")) + " / " + lng(event, "maxCapacity")));
            cells.add(infoCell(t("availability"), locAvailability(availability)));
            cells.add(infoCell(t("registrationDeadline"), dateText(str(event, "registrationDeadline"))));
            cells.add(infoCell(t("registrationOpens"), dateText(str(event, "registrationOpens"))));
            for (int i = 0; i < cells.size(); i++) {
                facts.add(cells.get(i), i % 2, i / 2);
            }

            List<Node> content = new ArrayList<>();
            content.add(hero);
            content.add(titleRow);
            content.add(facts);

            // ---- full description ----
            String description = EventPresentation.description(event);
            content.add(section(t("eventDescription"), description.isEmpty() ? "—" : description));

            // ---- payment details only when the event requires payment ----
            if (paymentRequired) {
                List<String> lines = EventPresentation.paymentLines(event, ClientApp.this::t);
                if (!lines.isEmpty()) {
                    VBox payment = new VBox(4);
                    Label caption = new Label(t("paymentDetails"));
                    caption.getStyleClass().add("fieldLabel");
                    payment.getChildren().add(caption);
                    for (String line : lines) {
                        Label lineLabel = wrappedLabel(line);
                        lineLabel.getStyleClass().add("detailText");
                        payment.getChildren().add(lineLabel);
                    }
                    content.add(payment);
                }
            }

            // ---- registration (only for the event loaded from GET_EVENT_DETAILS) ----
            note.setText(t(EventPresentation.registrationNoteKey(event)));
            setShown(note, true);
            formFields.setDisable(!open);
            submit.setDisable(!open);
            addCompanion.setDisable(!open || companions.size() >= intg(event, "maxCompanions"));
            content.add(registerCard);
            return content;
        }

        private VBox infoCell(String caption, String value) {
            Label header = new Label(caption);
            header.getStyleClass().add("fieldLabel");
            Label body = new Label(value == null || value.isBlank() ? "—" : value);
            body.getStyleClass().add("detailValue");
            body.setWrapText(true);
            body.setMaxWidth(Double.MAX_VALUE);
            VBox cell = new VBox(2, header, body);
            cell.setMaxWidth(Double.MAX_VALUE);
            GridPane.setHgrow(cell, Priority.ALWAYS);
            return cell;
        }

        private VBox section(String caption, String text) {
            Label header = new Label(caption);
            header.getStyleClass().add("fieldLabel");
            Label body = wrappedLabel(text);
            body.getStyleClass().add("detailText");
            return new VBox(4, header, body);
        }

        // ---------- registration form ----------

        private void chooseProof() {
            FileChooser chooser = new FileChooser();
            chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                    "Images (JPG, PNG, WebP)", "*.jpg", "*.jpeg", "*.png", "*.webp"));
            File chosen = chooser.showOpenDialog(stage);
            if (chosen == null) {
                return;
            }
            if (chosen.length() > MAX_IMAGE_BYTES) {
                error(t("tooLarge"));
                return;
            }
            proof[0] = chosen;
            proofName.setText(chosen.getName());
        }

        private void addCompanion() {
            int max = selectedEvent == null ? 0 : intg(selectedEvent, "maxCompanions");
            if (companions.size() >= max) {
                return;
            }
            TextField companionName = field("fullName");
            TextField companionEmail = field("email");
            HBox.setHgrow(companionName, Priority.ALWAYS);
            HBox.setHgrow(companionEmail, Priority.ALWAYS);
            TextField[] pair = {companionName, companionEmail};
            HBox line = row(companionName, companionEmail);
            Button remove = buttonText(t("remove"), () -> {
                companions.remove(pair);
                companionRows.remove(line);
                companionBox.getChildren().remove(line);
                addCompanion.setDisable(companions.size() >= max);
            });
            line.getChildren().add(remove);
            companions.add(pair);
            companionRows.add(line);
            companionBox.getChildren().add(line);
            addCompanion.setDisable(companions.size() >= max);
        }

        private void resetForm() {
            name.clear();
            email.clear();
            phone.clear();
            companions.clear();
            companionBox.getChildren().clear();
            companionRows.clear();
            proof[0] = null;
            proofName.setText(t("noFile"));
        }

        private void submitRegistration() {
            JsonObject event = selectedEvent;
            if (event == null) {
                info(t("selectEvent"));
                return;
            }
            if (!EventPresentation.canRegister(event)) {
                info(t(EventPresentation.registrationNoteKey(event)));
                return;
            }
            if (name.getText().isBlank() || email.getText().isBlank() || phone.getText().isBlank()) {
                info(t("missing"));
                return;
            }
            File file = proof[0];
            if (EventPresentation.paymentRequired(event) && file == null) {
                info(t("missing"));
                return;
            }
            JsonArray others = new JsonArray();
            for (TextField[] companion : companions) {
                others.add(json("name", companion[0].getText(), "email", companion[1].getText()));
            }
            JsonObject payload = json("eventId", lng(event, "id"), "name", name.getText(),
                    "email", email.getText(), "phone", phone.getText(), "companions", others);
            if (file != null) {
                try {
                    payload.add("paymentProof", json(
                            "data", Base64.getEncoder().encodeToString(Files.readAllBytes(file.toPath())),
                            "fileName", file.getName()));
                } catch (IOException ex) {
                    error(t("failed"));
                    return;
                }
            }
            submit.setDisable(true);
            call("REGISTER", payload, r -> {
                info(t("registrationSuccess") + " #" + str(r, "registrationId"));
                show();
            }, m -> {
                submit.setDisable(!EventPresentation.canRegister(event));
                error(m);
            });
        }
    }

    private static Label cardInfo(String text) {
        Label label = new Label(text);
        label.getStyleClass().add("eventCardInfo");
        label.setMaxWidth(Double.MAX_VALUE);
        label.setTextOverrun(OverrunStyle.ELLIPSIS);
        return label;
    }

    private static void setShown(Node node, boolean shown) {
        node.setVisible(shown);
        node.setManaged(shown);
    }

    private static boolean insideButton(Object target) {
        Node node = target instanceof Node n ? n : null;
        while (node != null) {
            if (node instanceof Button) {
                return true;
            }
            node = node.getParent();
        }
        return false;
    }

    private static Region spacer() {
        Region region = new Region();
        HBox.setHgrow(region, Priority.ALWAYS);
        return region;
    }

    // ------------------------------------------------------------------
    // my registrations lookup
    // ------------------------------------------------------------------

    private Node lookupTab() {
        TextField reference = textField("registrationReference", "");
        TextField lookupEmail = textField("email", "");
        Button lookup = button("lookup", () -> {
        });

        Label summary = wrappedLabel("");
        TableView<JsonObject> attendees = grid(
                col("fullName", a -> str(a, "name")),
                col("leader", a -> yesNo(boolv(a, "leader"))),
                col("status", a -> boolv(a, "checkedIn") ? t("checkedIn") : t("notCheckedIn")));
        Button ticket = button("ticketButton", () -> {
        });
        VBox resultCard = card(summary, attendees, row(ticket));
        resultCard.setVisible(false);
        resultCard.setManaged(false);

        long[] shownRegistrationId = {0};
        String[] shownEmail = {""};

        lookup.setOnAction(e -> {
            String referenceText = reference.getText().trim();
            long registrationId;
            try {
                registrationId = Long.parseLong(referenceText);
            } catch (NumberFormatException ex) {
                error(t("registrationNotFound"));
                return;
            }
            String emailText = lookupEmail.getText().trim();
            if (registrationId <= 0 || emailText.isBlank()) {
                error(t("missing"));
                return;
            }
            lookup.setDisable(true);
            call("GET_REGISTRATION_STATUS", json("registrationId", registrationId, "email", emailText), r -> {
                lookup.setDisable(false);
                shownRegistrationId[0] = registrationId;
                shownEmail[0] = emailText;
                StringBuilder text = new StringBuilder();
                text.append(t("registrationFound")).append(" #").append(lng(r, "registrationId"));
                if (!str(r, "eventName").isBlank()) {
                    text.append(" — ").append(str(r, "eventName"));
                }
                text.append('\n').append(t("status")).append(": ").append(locStatus(str(r, "status")));
                if (!str(r, "note").isBlank()) {
                    text.append('\n').append(t("decisionNote")).append(": ").append(str(r, "note"));
                }
                if (!str(r, "eventStartDatetime").isBlank()) {
                    text.append('\n').append(t("eventStarts")).append(": ")
                            .append(dateText(str(r, "eventStartDatetime")))
                            .append("   ").append(t("eventLocationLabel")).append(": ")
                            .append(str(r, "eventLocation"));
                }
                if (!str(r, "ticketPrice").isBlank()) {
                    text.append('\n').append(t("price")).append(": ")
                            .append(priceText(dbl(r, "ticketPrice"), str(r, "currency")));
                }
                summary.setText(text.toString());
                fill(attendees, arr(r, "attendees"));
                boolean hasAttendees = !attendees.getItems().isEmpty();
                attendees.setVisible(hasAttendees);
                attendees.setManaged(hasAttendees);
                ticket.setDisable(!hasAttendees);
                resultCard.setVisible(true);
                resultCard.setManaged(true);
            }, m -> {
                lookup.setDisable(false);
                resultCard.setVisible(false);
                resultCard.setManaged(false);
                error("Registration not found".equals(m) ? t("registrationNotFound") : m);
            });
        });
        reference.setOnAction(e -> lookup.fire());
        lookupEmail.setOnAction(e -> lookup.fire());

        ticket.setOnAction(e -> {
            JsonObject attendee = selected(attendees);
            if (attendee == null) {
                info(t("selectRow"));
                return;
            }
            if (!boolv(attendee, "ticketAvailable")) {
                info(t("noTicketYet"));
                return;
            }
            call("GET_MY_TICKET_QR", json("registrationId", shownRegistrationId[0],
                    "attendeeId", lng(attendee, "attendeeId"), "email", shownEmail[0]), tq -> {
                String caption = str(tq, "eventName") + " — " + str(tq, "attendeeName")
                        + " · " + str(tq, "ticketStatus");
                popupImage(tq, caption);
            });
        });

        VBox form = card(titleLabel(t("myRegistrationsTitle")), wrappedLabel(t("lookupHint")),
                new Label(t("registrationReference")), reference,
                new Label(t("email")), lookupEmail,
                row(lookup));
        VBox content = box(form, resultCard);
        content.setMaxWidth(820);
        BorderPane pane = new BorderPane(scroll(content));
        pane.setPadding(new Insets(10, 40, 10, 40));
        return pane;
    }
}
