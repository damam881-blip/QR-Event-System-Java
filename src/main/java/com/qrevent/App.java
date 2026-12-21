package com.qrevent;

import com.qrevent.admin.AdminService;
import com.qrevent.db.Database;
import com.qrevent.event.EventService;
import com.qrevent.registration.ImageStore;
import com.qrevent.registration.RegistrationService;
import com.qrevent.registration.RegistrationValidator;
import com.qrevent.server.Router;
import com.qrevent.server.TlsServer;
import com.qrevent.tickets.EmailSender;
import com.qrevent.volunteer.VolunteerService;

import java.io.BufferedReader;
import java.io.Console;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Entry point: server startup plus the {@code --init-db}, {@code --migrate},
 * {@code --backup} and {@code --hash-password} maintenance commands.
 */
public final class App {

    private static final Logger LOGGER = Logger.getLogger(App.class.getName());

    private App() {
    }

    public static void main(String[] args) {
        int exit = run(args, System.out, System.err);
        if (exit != 0) {
            System.exit(exit);
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            Arguments arguments = Arguments.parse(args);
            if (arguments.help()) {
                printUsage(out);
                return 0;
            }
            Config config = arguments.configPath() == null
                    ? Config.loadOrDefault(Config.DEFAULT_CONFIG)
                    : Config.load(arguments.configPath());
            if (arguments.databasePath() != null) {
                config = config.withDatabase(arguments.databasePath());
            }
            configureLogging(config.logLevel);

            if (arguments.hashPassword()) {
                char[] password = readPassword(err);
                try {
                    out.println(Auth.PasswordHasher.hash(password));
                } finally {
                    Arrays.fill(password, '\0');
                }
                return 0;
            }
            if (arguments.initDb()) {
                Database.initialize(config.database);
                out.println("Initialized database: " + config.database.toAbsolutePath().normalize());
                return 0;
            }
            if (arguments.backupTarget() != null) {
                Path copy = Database.backupTo(config.database, arguments.backupTarget());
                out.println("Verified backup written to: " + copy);
                return 0;
            }
            if (arguments.migrate()) {
                Database.MigrationResult result = Database.migrateIfNeeded(config.database, config);
                if (result.migrated()) {
                    out.println("Migrated database from schema version " + result.fromVersion()
                            + " to " + result.toVersion() + ".");
                    out.println("Pre-migration backup: " + result.backup().toAbsolutePath().normalize());
                } else {
                    out.println("Database already at schema version " + result.toVersion() + "; nothing to do.");
                }
                return 0;
            }

            // Normal server startup: upgrade a legacy database in place (after a
            // verified backup) before validating and opening it.
            Database.MigrationResult migration = Database.migrateIfNeeded(config.database, config);
            if (migration.migrated()) {
                out.println("Migrated database from schema version " + migration.fromVersion()
                        + " to " + migration.toVersion() + ".");
                out.println("Pre-migration backup: " + migration.backup().toAbsolutePath().normalize());
            }
            Database.validateExisting(config.database);
            Files.createDirectories(config.logs);
            Files.createDirectories(config.backups);

            ImageStore images = new ImageStore(config.uploads, config.imageConcurrency);
            RegistrationValidator validator = new RegistrationValidator(config.maxCompanions);
            RateLimiter registerLimiter = new RateLimiter(config.registerMaxAttempts,
                    config.registerWindowSeconds, config.registerExemptLocalhost,
                    config.maxTrackedAddresses);
            RateLimiter lookupLimiter = new RateLimiter(config.lookupMaxAttempts,
                    config.lookupWindowSeconds, false, config.maxTrackedAddresses);
            RegistrationService registration =
                    new RegistrationService(config, validator, images, registerLimiter, lookupLimiter);
            EventService events = new EventService(config, images);

            Auth.Sessions sessions = new Auth.Sessions(config.sessionTtlSeconds);
            RateLimiter adminLoginLimiter = new RateLimiter(config.loginMaxAttempts,
                    config.loginWindowSeconds, false, config.maxTrackedAddresses);
            RateLimiter volunteerLoginLimiter = new RateLimiter(config.loginMaxAttempts,
                    config.loginWindowSeconds, false, config.maxTrackedAddresses);
            EmailSender email = EmailSender.from(config);
            AdminService admin = new AdminService(config, sessions, adminLoginLimiter, images, email);
            VolunteerService volunteer = new VolunteerService(config, sessions, volunteerLoginLimiter);

            Router router = new Router(events, registration, admin, volunteer, sessions);
            TlsServer server = new TlsServer(config, router);
            int port = server.start();
            out.println("QR Event System listening on " + config.bindHost + ":" + port + " (TLS)");
            out.println("Database: " + config.database.toAbsolutePath().normalize());
            if (config.adminUsername.isEmpty()) {
                out.println("Admin sign-in is disabled (set admin.username and admin.passwordHash).");
            }

            Runtime.getRuntime().addShutdownHook(new Thread(server::shutdown, "qrevent-shutdown"));
            server.awaitTermination();
            return 0;
        } catch (Exception e) {
            err.println("Server command failed: " + e.getMessage());
            LOGGER.log(Level.SEVERE, "Server command failed: " + e.getClass().getSimpleName());
            return 1;
        }
    }

    private static void configureLogging(String level) {
        try {
            Logger.getLogger("").setLevel(Level.parse(level));
        } catch (IllegalArgumentException e) {
            Logger.getLogger("").setLevel(Level.INFO);
        }
    }

    private static char[] readPassword(PrintStream err) throws Exception {
        Console console = System.console();
        if (console != null) {
            err.print("Password: ");
            char[] first = console.readPassword();
            err.print("Confirm password: ");
            char[] second = console.readPassword();
            if (first == null || second == null || !Arrays.equals(first, second)) {
                throw new IllegalArgumentException("Passwords do not match");
            }
            Arrays.fill(second, '\0');
            return first;
        }
        err.print("Password (stdin): ");
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line = reader.readLine();
        if (line == null || line.isEmpty()) {
            throw new IllegalArgumentException("Password is required");
        }
        return line.toCharArray();
    }

    private static void printUsage(PrintStream out) {
        out.println("Usage: java -jar qr-event-system.jar [options]");
        out.println();
        out.println("  (no options)        Migrate a legacy database if needed, then start the TLS/TCP server.");
        out.println("  --config <path>     Load configuration from a properties file.");
        out.println("  --db <path>         Override database.path.");
        out.println("  --init-db           Create a new empty multi-event database (refuses an existing one).");
        out.println("  --migrate           Upgrade a legacy database to the multi-event schema (verified backup first).");
        out.println("  --backup <path>     Write a verified consistent copy of the database to <path> and exit.");
        out.println("  --hash-password     Read a password and print its PBKDF2 hash.");
        out.println("  --help              Show this help.");
        out.println();
        out.println("Default config: " + Config.DEFAULT_CONFIG);
        out.println("Default database: " + Config.DEFAULT_DATABASE);
    }

    private record Arguments(boolean initDb, boolean migrate, boolean hashPassword, boolean help,
                             Path configPath, Path databasePath, Path backupTarget) {

        static Arguments parse(String[] args) {
            boolean initDb = false;
            boolean migrate = false;
            boolean hashPassword = false;
            boolean help = false;
            Path config = null;
            Path database = null;
            Path backup = null;
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--init-db" -> initDb = true;
                    case "--migrate" -> migrate = true;
                    case "--hash-password" -> hashPassword = true;
                    case "--help", "-h" -> help = true;
                    case "--config" -> config = Path.of(requireValue(args, ++i, "--config"));
                    case "--db" -> database = Path.of(requireValue(args, ++i, "--db"));
                    case "--backup" -> backup = Path.of(requireValue(args, ++i, "--backup"));
                    default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
                }
            }
            return new Arguments(initDb, migrate, hashPassword, help, config, database, backup);
        }

        private static String requireValue(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException("Missing value for " + option);
            }
            return args[index];
        }
    }
}
