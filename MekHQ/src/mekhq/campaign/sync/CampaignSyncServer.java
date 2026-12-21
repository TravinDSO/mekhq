/*
 * Copyright (C) 2026 The MegaMek Team. All Rights Reserved.
 *
 * This file is part of MekHQ.
 *
 * MekHQ is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License (GPL),
 * version 3 or (at your option) any later version,
 * as published by the Free Software Foundation.
 *
 * MekHQ is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty
 * of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * A copy of the GPL should have been included with this project;
 * if not, see <https://www.gnu.org/licenses/>.
 *
 * NOTICE: The MegaMek organization is a non-profit group of volunteers
 * creating free software for the BattleTech community.
 *
 * MechWarrior, BattleMech, `Mech and AeroTech are registered trademarks
 * of The Topps Company, Inc. All Rights Reserved.
 *
 * Catalyst Game Labs and the Catalyst Game Labs logo are trademarks of
 * InMediaRes Productions, LLC.
 *
 * MechWarrior Copyright Microsoft Corporation. MekHQ was created under
 * Microsoft's "Game Content Usage Rules"
 * <https://www.xbox.com/en-US/developers/rules> and it is not endorsed by or
 * affiliated with Microsoft.
 */
package mekhq.campaign.sync;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import megamek.MegaMek;
import megamek.logging.MMLogger;
import megamek.server.status.ServerStatusService;
import mekhq.MHQConstants;

/**
 * Keeps a group's campaign on a server so a GM can work on it from anywhere and other programs can read it. It only
 * stores the campaign file: it never opens the campaign, so it needs no display and works with any MekHQ version.
 *
 * <p>It answers one path, {@value #CAMPAIGN_PATH}, and every request must carry the token as
 * {@code Authorization: Bearer <token>}:</p>
 * <ul>
 *     <li>{@code GET} returns the campaign as a gzipped {@code .cpnx}, with its revision as the {@code ETag}, or 404
 *     before the first upload.</li>
 *     <li>{@code HEAD} returns just the revision, so a client can check for a newer campaign cheaply.</li>
 *     <li>{@code PUT} stores a new campaign. It must name the revision it was based on in {@code If-Match}; if someone
 *     else uploaded since, it is refused with 412 and nothing is overwritten. An empty server is revision 0.</li>
 * </ul>
 *
 * <p>Each upload is written to a new file, {@code campaign.<revision>.cpnx.gz}, and the last
 * {@value #KEPT_REVISIONS} are kept, so an upload can never leave a half-written campaign and a bad one can be rolled
 * back by deleting it. Like {@link ServerStatusService}, it listens on the loopback address unless given a host, and is
 * meant to sit behind a web server that adds HTTPS.</p>
 *
 * <p>Web pages on the sites it is told to allow, such as a virtual tabletop, may call it from a browser: it answers
 * their CORS checks and lets them read the {@code ETag}. Other sites' pages can't read its answers.</p>
 */
public final class CampaignSyncServer {
    private static final MMLogger LOGGER = MMLogger.create(CampaignSyncServer.class);

    /** The only path this server answers. */
    public static final String CAMPAIGN_PATH = "/campaign";
    /** The environment variable {@link #main(String...)} reads the token from, so it never shows in a process list. */
    public static final String TOKEN_VARIABLE = "MHQ_SYNC_TOKEN";
    /**
     * The environment variable {@link #main(String...)} reads the allowed web sites from, comma-separated, such as
     * {@code https://vtt.example.com}. Optional.
     */
    public static final String ORIGINS_VARIABLE = "MHQ_SYNC_ORIGINS";
    /** How many uploads are kept on disk. */
    static final int KEPT_REVISIONS = 10;
    /** The largest campaign accepted, far above any real campaign, so a bad client can't fill the disk. */
    static final int MAX_CAMPAIGN_BYTES = 256 * 1024 * 1024;

    private static final Pattern CAMPAIGN_FILE = Pattern.compile("campaign\\.(\\d+)\\.cpnx\\.gz");
    private static final int HTTP_OK = 200;
    private static final int HTTP_NO_CONTENT = 204;
    private static final int HTTP_BAD_REQUEST = 400;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final int HTTP_NOT_FOUND = 404;
    private static final int HTTP_METHOD_NOT_ALLOWED = 405;
    private static final int HTTP_PRECONDITION_FAILED = 412;
    private static final int HTTP_TOO_LARGE = 413;
    private static final int HTTP_PRECONDITION_REQUIRED = 428;
    /** Tells {@code sendResponseHeaders} that the response has no body. */
    private static final int NO_BODY = -1;
    private static final int REQUEST_THREADS = 4;

    private final HttpServer httpServer;
    private final ExecutorService executor;
    private final Path directory;
    private final byte[] token;
    private final Set<String> allowedOrigins;
    private long revision;

    private CampaignSyncServer(HttpServer httpServer, ExecutorService executor, Path directory, String token,
          Collection<String> allowedOrigins) throws IOException {
        this.httpServer = httpServer;
        this.executor = executor;
        this.directory = directory;
        this.token = token.getBytes(StandardCharsets.UTF_8);
        this.allowedOrigins = Set.copyOf(allowedOrigins);
        this.revision = storedRevisions(directory).stream().mapToLong(Long::longValue).max().orElse(0);
    }

    /**
     * Starts the server.
     *
     * @param address        where to listen, usually from {@link ServerStatusService#parseAddress(String)}
     * @param directory      where the campaign files are kept; created if missing
     * @param token          the secret every request must carry
     * @param allowedOrigins the web sites whose pages may call the server from a browser, such as
     *                       {@code https://vtt.example.com}; may be empty
     *
     * @return the running server
     *
     * @throws IOException if the directory can't be created or read, or the address can't be bound
     */
    public static CampaignSyncServer start(InetSocketAddress address, Path directory, String token,
          Collection<String> allowedOrigins) throws IOException {
        if ((token == null) || token.isBlank()) {
            throw new IllegalArgumentException("a token is required");
        }
        Files.createDirectories(directory);
        HttpServer httpServer = HttpServer.create(address, 0);
        ExecutorService executor = Executors.newFixedThreadPool(REQUEST_THREADS, runnable -> {
            Thread thread = new Thread(runnable, "Campaign Sync");
            thread.setDaemon(true);
            return thread;
        });
        CampaignSyncServer server = new CampaignSyncServer(httpServer, executor, directory, token,
              allowedOrigins);
        httpServer.setExecutor(executor);
        httpServer.createContext(CAMPAIGN_PATH, server::handle);
        httpServer.start();
        LOGGER.info("[CampaignSync] Serving {} at revision {} on {}", directory, server.getRevision(),
              httpServer.getAddress());
        return server;
    }

    /**
     * @return the address the server is listening on, with the real port if port {@code 0} was asked for
     */
    public InetSocketAddress getAddress() {
        return httpServer.getAddress();
    }

    /**
     * @return the revision of the stored campaign, 0 before the first upload
     */
    public synchronized long getRevision() {
        return revision;
    }

    /**
     * Stops the server and frees its port.
     */
    public void stop() {
        httpServer.stop(0);
        executor.shutdownNow();
        LOGGER.info("[CampaignSync] Stopped");
    }

    /**
     * Answers one request: checks the path and the token, then hands it to the method for its HTTP method.
     */
    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!CAMPAIGN_PATH.equals(exchange.getRequestURI().getPath())) {
                exchange.sendResponseHeaders(HTTP_NOT_FOUND, NO_BODY);
                return;
            }
            if (answeredCorsPreflight(exchange)) {
                return;
            }
            if (!isAuthorized(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                exchange.sendResponseHeaders(HTTP_UNAUTHORIZED, NO_BODY);
                return;
            }
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            switch (exchange.getRequestMethod()) {
                case "GET" -> sendCampaign(exchange, false);
                case "HEAD" -> sendCampaign(exchange, true);
                case "PUT" -> receiveCampaign(exchange);
                default -> {
                    exchange.getResponseHeaders().set("Allow", "GET, HEAD, PUT");
                    exchange.sendResponseHeaders(HTTP_METHOD_NOT_ALLOWED, NO_BODY);
                }
            }
        }
    }

    /**
     * Adds the CORS headers when the request comes from a page on an allowed site, and answers that site's preflight
     * check, which a browser sends without the token before a request that carries it.
     *
     * @return {@code true} if the request was a preflight check and has been answered
     */
    private boolean answeredCorsPreflight(HttpExchange exchange) throws IOException {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if ((origin == null) || !allowedOrigins.contains(origin)) {
            return false;
        }
        Headers headers = exchange.getResponseHeaders();
        headers.set("Access-Control-Allow-Origin", origin);
        headers.set("Access-Control-Expose-Headers", "ETag");
        headers.set("Vary", "Origin");
        if (!"OPTIONS".equals(exchange.getRequestMethod())) {
            return false;
        }
        headers.set("Access-Control-Allow-Methods", "GET, HEAD, PUT");
        headers.set("Access-Control-Allow-Headers", "Authorization, If-Match, Content-Type");
        exchange.sendResponseHeaders(HTTP_NO_CONTENT, NO_BODY);
        return true;
    }

    /**
     * @param header the request's {@code Authorization} header, or {@code null} if it had none
     *
     * @return {@code true} if the header carries this server's token
     */
    private boolean isAuthorized(String header) {
        String prefix = "Bearer ";
        if ((header == null) || !header.startsWith(prefix)) {
            return false;
        }
        // Compared in constant time, so the token can't be guessed from how long a refusal takes
        return MessageDigest.isEqual(token, header.substring(prefix.length()).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Sends the current campaign and its revision, or only the revision for a {@code HEAD} request.
     */
    private synchronized void sendCampaign(HttpExchange exchange, boolean isHead) throws IOException {
        exchange.getResponseHeaders().set("ETag", toETag(revision));
        if (revision == 0) {
            exchange.sendResponseHeaders(HTTP_NOT_FOUND, NO_BODY);
            return;
        }
        Path file = campaignFile(revision);
        exchange.getResponseHeaders().set("Content-Type", "application/gzip");
        if (isHead) {
            exchange.sendResponseHeaders(HTTP_OK, NO_BODY);
            return;
        }
        exchange.sendResponseHeaders(HTTP_OK, Files.size(file));
        try (OutputStream responseBody = exchange.getResponseBody()) {
            Files.copy(file, responseBody);
        }
    }

    /**
     * Stores an uploaded campaign as the next revision, if it was based on the current one.
     */
    private synchronized void receiveCampaign(HttpExchange exchange) throws IOException {
        String ifMatch = exchange.getRequestHeaders().getFirst("If-Match");
        if (ifMatch == null) {
            exchange.sendResponseHeaders(HTTP_PRECONDITION_REQUIRED, NO_BODY);
            return;
        }
        exchange.getResponseHeaders().set("ETag", toETag(revision));
        if (!toETag(revision).equals(ifMatch.trim())) {
            exchange.sendResponseHeaders(HTTP_PRECONDITION_FAILED, NO_BODY);
            return;
        }

        byte[] campaign = exchange.getRequestBody().readNBytes(MAX_CAMPAIGN_BYTES + 1);
        if (campaign.length > MAX_CAMPAIGN_BYTES) {
            exchange.sendResponseHeaders(HTTP_TOO_LARGE, NO_BODY);
            return;
        }
        // Only gzipped campaigns are stored, so every download is the same format
        if ((campaign.length < 2) || (campaign[0] != (byte) 0x1f) || (campaign[1] != (byte) 0x8b)) {
            exchange.sendResponseHeaders(HTTP_BAD_REQUEST, NO_BODY);
            return;
        }

        long newRevision = revision + 1;
        Path partial = directory.resolve("campaign.upload");
        Files.write(partial, campaign);
        Files.move(partial, campaignFile(newRevision), StandardCopyOption.ATOMIC_MOVE);
        revision = newRevision;
        removeOldRevisions();
        LOGGER.info("[CampaignSync] Stored revision {} ({} bytes)", revision, campaign.length);

        exchange.getResponseHeaders().set("ETag", toETag(revision));
        exchange.sendResponseHeaders(HTTP_OK, NO_BODY);
    }

    /**
     * Deletes the campaign files older than the last {@value #KEPT_REVISIONS} revisions.
     */
    private void removeOldRevisions() throws IOException {
        for (long oldRevision : storedRevisions(directory)) {
            if (oldRevision <= (revision - KEPT_REVISIONS)) {
                Files.deleteIfExists(campaignFile(oldRevision));
            }
        }
    }

    /**
     * @param fileRevision a campaign revision
     *
     * @return the file that revision is stored in
     */
    private Path campaignFile(long fileRevision) {
        return directory.resolve("campaign." + fileRevision + ".cpnx.gz");
    }

    /**
     * @param directory the server's campaign directory
     *
     * @return the revisions of every campaign file in it
     */
    private static List<Long> storedRevisions(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> CAMPAIGN_FILE.matcher(file.getFileName().toString()))
                         .filter(Matcher::matches)
                         .map(matcher -> Long.parseLong(matcher.group(1)))
                         .toList();
        }
    }

    /**
     * @param revision a campaign revision
     *
     * @return the revision as an HTTP entity tag, as sent in {@code ETag} and expected in {@code If-Match}
     */
    static String toETag(long revision) {
        return "\"" + revision + "\"";
    }

    /**
     * @param origins a comma-separated list of web sites, or {@code null}
     *
     * @return the sites, without blanks or trailing slashes
     */
    static List<String> parseOrigins(String origins) {
        List<String> parsed = new ArrayList<>();
        if (origins != null) {
            for (String origin : origins.split(",")) {
                String trimmed = origin.trim().replaceAll("/+$", "");
                if (!trimmed.isEmpty()) {
                    parsed.add(trimmed);
                }
            }
        }
        return parsed;
    }

    /**
     * Runs the server until the program is stopped:
     * {@code java -cp "MekHQ.jar:lib/*" mekhq.campaign.sync.CampaignSyncServer <port or host:port> <directory>},
     * with the token in the {@value #TOKEN_VARIABLE} environment variable and any web sites to allow in
     * {@value #ORIGINS_VARIABLE}. Like the other suite programs, it runs from
     * the MekHQ folder, where it finds its configuration and writes its log.
     *
     * @param args the address to listen on and the directory to keep the campaign in
     */
    public static void main(String... args) {
        MegaMek.initializeLogging(MHQConstants.PROJECT_NAME);
        String token = System.getenv(TOKEN_VARIABLE);
        if ((args.length != 2) || (token == null) || token.isBlank()) {
            LOGGER.error("Usage: CampaignSyncServer <port or host:port> <directory>, with the token in {}",
                  TOKEN_VARIABLE);
            System.exit(1);
        }
        try {
            CampaignSyncServer server = start(ServerStatusService.parseAddress(args[0]), Path.of(args[1]), token,
                  parseOrigins(System.getenv(ORIGINS_VARIABLE)));
            Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "Campaign Sync Shutdown"));
        } catch (IOException | IllegalArgumentException exception) {
            LOGGER.fatal(exception, "[CampaignSync] Could not start");
            System.exit(1);
        }
    }
}
