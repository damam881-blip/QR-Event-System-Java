package com.qrevent.gui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.qrevent.protocol.Codec;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.property.SimpleStringProperty;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.MissingResourceException;
import java.util.ResourceBundle;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Shared window, theme, language, async request handling and TLS client for
 * the three JavaFX front ends. Network calls never run on the JavaFX thread;
 * a busy indicator is shown while any request is in flight.
 */
public abstract class Gui extends Application {

    protected Stage stage;
    protected String token;
    private Locale locale = Locale.ENGLISH;
    private int busy;
    private ProgressIndicator busyIndicator;
    private Label busyLabel;

    @Override
    public void start(Stage s) {
        stage = s;
        s.setScene(new Scene(new BorderPane(), 1180, 780));
        s.getScene().getStylesheets().add(getClass().getResource("/i18n/app.css").toExternalForm());
        s.setMinWidth(980);
        s.setMinHeight(660);
        show();
        s.show();
    }

    /** Builds the main content for the current session and language. */
    protected abstract Node view();

    /** Called whenever the session ends (logout, expiry, or role change). */
    protected void onLogout() {
    }

    protected boolean isArabic() {
        return "ar".equals(locale.getLanguage());
    }

    /** Localized text; a missing key falls back to the key instead of crashing the window. */
    protected String t(String key) {
        if (key == null) {
            return "";
        }
        try {
            return ResourceBundle.getBundle("i18n.text", locale).getString(key);
        } catch (MissingResourceException e) {
            return key;
        }
    }

    protected void show() {
        if (stage == null || stage.getScene() == null) {
            return;
        }
        stage.setTitle(t("appTitle"));
        Button lang = buttonText(t("language"), () -> {
            locale = isArabic() ? Locale.ENGLISH : Locale.of("ar");
            show();
        });
        lang.getStyleClass().add("barButton");
        Label brand = new Label(t("appTitle"));
        brand.getStyleClass().add("brand");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        busyIndicator = new ProgressIndicator();
        busyIndicator.setPrefSize(20, 20);
        busyIndicator.setMaxSize(20, 20);
        busyIndicator.getStyleClass().add("busy");
        busyLabel = new Label(t("loading"));
        busyLabel.getStyleClass().add("barText");
        HBox bar = new HBox(12, brand, spacer, busyIndicator, busyLabel, lang);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.getStyleClass().add("bar");
        if (token != null) {
            Button logout = button("logout", () -> {
                call("LOGOUT", new JsonObject(), r -> {
                }, message -> {
                });
                endSession();
            });
            logout.getStyleClass().add("barButton");
            bar.getChildren().add(logout);
        }
        BorderPane root = (BorderPane) stage.getScene().getRoot();
        root.setNodeOrientation(orientationFor(isArabic()));
        root.setTop(bar);
        root.setCenter(view());
        applyBusy();
    }

    /** Layout direction for a language: Arabic is right-to-left, everything else LTR. */
    protected static javafx.geometry.NodeOrientation orientationFor(boolean arabic) {
        return arabic ? javafx.geometry.NodeOrientation.RIGHT_TO_LEFT
                : javafx.geometry.NodeOrientation.LEFT_TO_RIGHT;
    }

    private void applyBusy() {
        boolean active = busy > 0;
        Scene scene = stage == null ? null : stage.getScene();
        if (scene != null && scene.getRoot() != null) {
            scene.getRoot().setDisable(active);
            scene.setCursor(active ? Cursor.WAIT : Cursor.DEFAULT);
        }
        if (busyIndicator != null) {
            busyIndicator.setVisible(active);
            busyIndicator.setManaged(active);
        }
        if (busyLabel != null) {
            busyLabel.setVisible(active);
            busyLabel.setManaged(active);
        }
    }

    private void endSession() {
        token = null;
        onLogout();
        show();
    }

    // ------------------------------------------------------------------
    // networking
    // ------------------------------------------------------------------

    protected void call(String command, JsonObject payload, Consumer<JsonObject> ok) {
        call(command, payload, ok, this::info);
    }

    /**
     * Sends one request on a background thread and delivers the result on the
     * JavaFX thread. Successful responses go to {@code ok}; failures go to
     * {@code fail} with the server's message. Expired/invalid sessions end the
     * session and return to the sign-in view.
     */
    protected void call(String command, JsonObject payload, Consumer<JsonObject> ok, Consumer<String> fail) {
        dispatch(command, payload, ok, fail, true);
    }

    /**
     * Background request that does not toggle the window-wide busy indicator or
     * disable the scene. Used for optional work such as loading event card
     * images, where each card shows its own placeholder/spinner and failures
     * must not interrupt the participant.
     */
    protected void callSilent(String command, JsonObject payload, Consumer<JsonObject> ok, Consumer<String> fail) {
        dispatch(command, payload, ok, fail, false);
    }

    private void dispatch(String command, JsonObject payload, Consumer<JsonObject> ok, Consumer<String> fail,
                          boolean showBusy) {
        String session = token;
        if (showBusy) {
            busy++;
            applyBusy();
        }
        CompletableFuture.supplyAsync(() -> send(command, session, payload)).whenComplete((r, e) -> Platform.runLater(() -> {
            if (showBusy) {
                busy = Math.max(0, busy - 1);
            }
            if (e != null) {
                if (showBusy) {
                    applyBusy();
                }
                fail.accept(t("offline"));
                return;
            }
            if (r != null && r.has("success") && r.get("success").getAsBoolean()) {
                try {
                    ok.accept(r.has("payload") && r.get("payload").isJsonObject()
                            ? r.getAsJsonObject("payload") : new JsonObject());
                } catch (RuntimeException ex) {
                    if (showBusy) {
                        applyBusy();
                    }
                    fail.accept(t("failed"));
                    return;
                }
                if (showBusy) {
                    applyBusy();
                }
                return;
            }
            String code = str(r, "code");
            if (session != null && ("UNAUTHORIZED".equals(code) || "SESSION_EXPIRED".equals(code))) {
                endSession();
                fail.accept(str(r, "message"));
                return;
            }
            if (showBusy) {
                applyBusy();
            }
            fail.accept(r == null ? t("failed") : str(r, "message"));
        }));
    }

    private static JsonObject send(String command, String session, JsonObject payload) {
        JsonObject request = json("version", 1, "requestId", UUID.randomUUID().toString(),
                "command", command, "payload", payload == null ? new JsonObject() : payload);
        if (session != null) {
            request.addProperty("sessionToken", session);
        }
        try (SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket()) {
            socket.connect(new InetSocketAddress(System.getProperty("qr.host", "localhost"),
                    Integer.getInteger("qr.port", 9000)), 5000);
            socket.setSoTimeout(20000);
            SSLParameters p = socket.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(p);
            Codec.writeFrame(socket.getOutputStream(), request.toString().getBytes(StandardCharsets.UTF_8));
            return JsonParser.parseString(Codec.decodeUtf8(Codec.readFrame(socket.getInputStream())))
                    .getAsJsonObject();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ------------------------------------------------------------------
    // widgets
    // ------------------------------------------------------------------

    protected Button button(String key, Runnable action) {
        return buttonText(t(key), action);
    }

    protected Button buttonText(String text, Runnable action) {
        Button b = new Button(text);
        b.setOnAction(e -> action.run());
        return b;
    }

    protected TextField field(String key) {
        TextField f = new TextField();
        f.setPromptText(key == null ? "" : t(key));
        return f;
    }

    protected TextField textField(String promptKey, String value) {
        TextField f = new TextField(value == null ? "" : value);
        f.setPromptText(t(promptKey));
        return f;
    }

    protected PasswordField passwordField(String promptKey) {
        PasswordField f = new PasswordField();
        f.setPromptText(t(promptKey));
        return f;
    }

    protected TextArea area(String promptKey, String value, int rows) {
        TextArea a = new TextArea(value == null ? "" : value);
        a.setPromptText(t(promptKey));
        a.setPrefRowCount(rows);
        a.setWrapText(true);
        return a;
    }

    protected Label label(String key) {
        return new Label(t(key));
    }

    protected Label titleLabel(String text) {
        Label l = new Label(text);
        l.getStyleClass().add("title");
        l.setWrapText(true);
        return l;
    }

    protected Label wrappedLabel(String text) {
        Label l = new Label(text);
        l.setWrapText(true);
        return l;
    }

    protected VBox box(Node... nodes) {
        VBox v = new VBox(12, nodes);
        v.setPadding(new Insets(20));
        return v;
    }

    protected VBox card(Node... nodes) {
        VBox v = new VBox(8, nodes);
        v.getStyleClass().add("card");
        return v;
    }

    protected HBox row(Node... nodes) {
        HBox h = new HBox(8, nodes);
        h.setAlignment(Pos.CENTER_LEFT);
        return h;
    }

    protected ScrollPane scroll(Node content) {
        ScrollPane pane = new ScrollPane(content);
        pane.setFitToWidth(true);
        return pane;
    }

    protected void info(String text) {
        alert(Alert.AlertType.INFORMATION, t("infoTitle"), text);
    }

    protected void error(String text) {
        alert(Alert.AlertType.WARNING, t("errorTitle"), text);
    }

    private void alert(Alert.AlertType type, String title, String text) {
        Alert alert = new Alert(type);
        alert.initOwner(stage);
        alert.setTitle(title);
        alert.setHeaderText(null);
        alert.setContentText(text);
        alert.getDialogPane().setMinHeight(Region.USE_PREF_SIZE);
        alert.showAndWait();
    }

    protected boolean confirm(String text) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
        alert.initOwner(stage);
        alert.setTitle(t("confirmTitle"));
        alert.setHeaderText(null);
        alert.setContentText(text);
        ButtonType yes = new ButtonType(t("yes"), ButtonBar.ButtonData.OK_DONE);
        ButtonType no = new ButtonType(t("cancel"), ButtonBar.ButtonData.CANCEL_CLOSE);
        alert.getButtonTypes().setAll(yes, no);
        return alert.showAndWait().filter(b -> b.getButtonData() == ButtonBar.ButtonData.OK_DONE).isPresent();
    }

    protected void popup(Node content) {
        Dialog<Void> dialog = new Dialog<>();
        dialog.initOwner(stage);
        dialog.setTitle(t("appTitle"));
        dialog.getDialogPane().setContent(content);
        dialog.getDialogPane().getButtonTypes().add(new ButtonType(t("close"), ButtonBar.ButtonData.CANCEL_CLOSE));
        dialog.show();
    }

    // ------------------------------------------------------------------
    // JSON helpers
    // ------------------------------------------------------------------

    protected static JsonObject json(Object... kv) {
        JsonObject o = new JsonObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            String key = (String) kv[i];
            Object value = kv[i + 1];
            if (value == null) {
                o.add(key, com.google.gson.JsonNull.INSTANCE);
            } else if (value instanceof JsonElement element) {
                o.add(key, element);
            } else if (value instanceof Boolean b) {
                o.addProperty(key, b);
            } else if (value instanceof Number n) {
                o.addProperty(key, n);
            } else {
                o.addProperty(key, value.toString());
            }
        }
        return o;
    }

    protected static String str(JsonObject o, String k) {
        return o != null && o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : "";
    }

    protected static long lng(JsonObject o, String k) {
        try {
            return o != null && o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsLong() : 0L;
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    protected static int intg(JsonObject o, String k) {
        try {
            return o != null && o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsInt() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    protected static double dbl(JsonObject o, String k) {
        try {
            return o != null && o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsDouble() : 0.0;
        } catch (RuntimeException e) {
            return 0.0;
        }
    }

    protected static boolean boolv(JsonObject o, String k) {
        try {
            return o != null && o.has(k) && !o.get(k).isJsonNull() && o.get(k).getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    protected static JsonArray arr(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonArray() ? o.getAsJsonArray(k) : new JsonArray();
    }

    protected static JsonObject obj(JsonObject o, String k) {
        return o != null && o.has(k) && o.get(k).isJsonObject() ? o.getAsJsonObject(k) : new JsonObject();
    }

    /** Formats a stored/API date-time ({@code 2026-05-01T18:00}) for display. */
    protected static String dateText(String iso) {
        return iso == null || iso.isBlank() ? "—" : iso.replace('T', ' ');
    }

    /** Converts user input ({@code 2026-05-01 18:00} or with T) to the API format. */
    protected static String toApiDateTime(String input) {
        if (input == null) {
            return "";
        }
        String trimmed = input.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        String normalized = trimmed.replace(' ', 'T');
        // Accept "yyyy-MM-ddTHH:mm" and "yyyy-MM-ddTHH:mm:ss" only; anything else
        // is passed through so the server can return a precise validation error.
        return normalized.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(:\\d{2})?") ? normalized : trimmed;
    }

    // ------------------------------------------------------------------
    // localization helpers
    // ------------------------------------------------------------------

    protected String locStatus(String status) {
        return status == null || status.isBlank() ? "" : t("status_" + status.toLowerCase(Locale.ROOT));
    }

    protected String locAvailability(String availability) {
        return availability == null || availability.isBlank() ? ""
                : t("avail_" + availability.toLowerCase(Locale.ROOT));
    }

    protected String yesNo(boolean value) {
        return t(value ? "yes" : "no");
    }

    protected String priceText(double price, String currency) {
        if (price <= 0) {
            return t("free");
        }
        String amount = price == Math.rint(price) ? String.valueOf((long) price) : String.valueOf(price);
        return amount + " " + (currency == null ? "" : currency);
    }

    // ------------------------------------------------------------------
    // tables
    // ------------------------------------------------------------------

    /** Table whose columns use the same key for the localized header and the JSON field. */
    protected TableView<JsonObject> table(String... keys) {
        TableView<JsonObject> table = new TableView<>();
        for (String k : keys) {
            TableColumn<JsonObject, String> c = new TableColumn<>(t(k));
            c.setCellValueFactory(d -> new SimpleStringProperty(str(d.getValue(), k)));
            table.getColumns().add(c);
        }
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        VBox.setVgrow(table, Priority.ALWAYS);
        return table;
    }

    protected TableColumn<JsonObject, String> col(String titleKey, Function<JsonObject, String> getter) {
        TableColumn<JsonObject, String> c = new TableColumn<>(t(titleKey));
        c.setCellValueFactory(d -> new SimpleStringProperty(getter.apply(d.getValue())));
        return c;
    }

    @SafeVarargs
    protected final TableView<JsonObject> grid(TableColumn<JsonObject, String>... cols) {
        TableView<JsonObject> table = new TableView<>();
        table.getColumns().addAll(Arrays.asList(cols));
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        table.setPrefHeight(240);
        table.setMinHeight(140);
        VBox.setVgrow(table, Priority.ALWAYS);
        return table;
    }

    protected static void fill(TableView<JsonObject> table, JsonArray rows) {
        List<JsonObject> items = new ArrayList<>();
        if (rows != null) {
            for (JsonElement element : rows) {
                if (element != null && element.isJsonObject()) {
                    items.add(element.getAsJsonObject());
                }
            }
        }
        table.getItems().setAll(items);
    }

    protected static JsonObject selected(TableView<JsonObject> table) {
        return table == null ? null : table.getSelectionModel().getSelectedItem();
    }

    protected static void onDoubleClick(TableView<JsonObject> table, Runnable action) {
        table.setRowFactory(tv -> {
            TableRow<JsonObject> row = new TableRow<>();
            row.setOnMouseClicked(e -> {
                if (e.getClickCount() == 2 && !row.isEmpty()) {
                    table.getSelectionModel().select(row.getIndex());
                    action.run();
                }
            });
            return row;
        });
    }

    // ------------------------------------------------------------------
    // images
    // ------------------------------------------------------------------

    protected static Image imageFromBase64(String data) {
        if (data == null || data.isEmpty()) {
            return null;
        }
        try {
            Image image = new Image(new ByteArrayInputStream(Base64.getDecoder().decode(data)));
            return image.isError() ? null : image;
        } catch (RuntimeException e) {
            return null;
        }
    }

    protected static <T> javafx.util.StringConverter<T> stringConverter(Function<T, String> toText) {
        return new javafx.util.StringConverter<>() {
            @Override
            public String toString(T value) {
                return value == null ? "" : toText.apply(value);
            }

            @Override
            public T fromString(String text) {
                return null;
            }
        };
    }

    protected static final long MAX_IMAGE_BYTES = 6L * 1024 * 1024;

    /** Shows a base64 image response in a popup with an optional caption. */
    protected void popupImage(JsonObject response, String caption) {
        Image image = imageFromBase64(str(response, "data"));
        if (image == null) {
            error(t("failed"));
            return;
        }
        ImageView view = new ImageView(image);
        view.setFitWidth(380);
        view.setPreserveRatio(true);
        VBox content = box();
        if (caption != null && !caption.isBlank()) {
            content.getChildren().add(titleLabel(caption));
        }
        content.getChildren().add(view);
        popup(content);
    }
}
