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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.zip.GZIPOutputStream;

/**
 * Connects MekHQ to a {@link CampaignSyncServer}: pulls the group's campaign into a local file, which MekHQ then loads
 * like any other save, and pushes that file back after saving.
 *
 * <p>It remembers the revision it last pulled or pushed, in a small file beside the local campaign, so it is still known
 * after MekHQ restarts. A push names that revision, so if someone else pushed in the meantime the server refuses it
 * with {@link Result#CONFLICT} instead of losing their work. A campaign saved after that file was written has changes
 * the server doesn't have yet ({@link #hasUnpushedChanges()}).</p>
 */
public class CampaignSyncClient {
    /** What a pull or push did. */
    public enum Result {
        /** The campaign was transferred. */
        DONE,
        /** A pull found nothing newer than the local copy. */
        UP_TO_DATE,
        /** A pull found the server has no campaign yet. */
        EMPTY,
        /** A push was refused because the server has a newer campaign; pull first. */
        CONFLICT
    }

    private static final int HTTP_OK = 200;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final int HTTP_NOT_FOUND = 404;
    private static final int HTTP_PRECONDITION_FAILED = 412;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final URI campaignUri;
    private final String token;
    private final Path localFile;
    private final Path revisionFile;
    private long revision;

    /**
     * @param serverUri the server's address, such as {@code https://example.org/mekhq}
     * @param token     the server's token
     * @param localFile where the pulled campaign is kept; MekHQ loads and saves this file
     */
    public CampaignSyncClient(URI serverUri, String token, Path localFile) {
        String base = serverUri.toString().replaceAll("/+$", "");
        this.campaignUri = URI.create(base + CampaignSyncServer.CAMPAIGN_PATH);
        this.token = token;
        this.localFile = localFile;
        this.revisionFile = localFile.resolveSibling(localFile.getFileName() + ".revision");
        this.revision = readRevision(revisionFile);
    }

    /**
     * @return the file the campaign is pulled into and pushed from
     */
    public Path getLocalFile() {
        return localFile;
    }

    /**
     * @return the server revision the local file matches, 0 if nothing has been pulled or pushed
     */
    public long getRevision() {
        return revision;
    }

    /**
     * @return {@code true} if the local campaign was saved after it was last pulled or pushed, or was never synced
     */
    public boolean hasUnpushedChanges() {
        try {
            return Files.exists(localFile) && (!Files.exists(revisionFile)
                                                     || (Files.getLastModifiedTime(localFile)
                                                               .compareTo(Files.getLastModifiedTime(revisionFile)) > 0));
        } catch (IOException exception) {
            return true;
        }
    }

    /**
     * Makes the next push replace the given server revision with the local campaign, for when the player chooses
     * to keep their copy over the server's.
     *
     * @param serverRevision the server's current revision, from {@link #fetchRevision()}
     */
    public void keepLocalCampaign(long serverRevision) {
        revision = serverRevision;
    }

    /**
     * @return the server's current revision, without downloading the campaign
     *
     * @throws IOException if the server can't be reached or refuses the token
     */
    public long fetchRevision() throws IOException {
        HttpResponse<Void> response = send(request().method("HEAD", HttpRequest.BodyPublishers.noBody()),
              HttpResponse.BodyHandlers.discarding());
        return revisionOf(response);
    }

    /**
     * Downloads the server's campaign into the local file, unless the local file already matches it.
     *
     * @return {@link Result#DONE}, {@link Result#UP_TO_DATE} or {@link Result#EMPTY}
     *
     * @throws IOException if the server can't be reached, refuses the token or the file can't be written
     */
    public Result pull() throws IOException {
        HttpResponse<InputStream> response = send(request().GET(), HttpResponse.BodyHandlers.ofInputStream());
        long serverRevision = revisionOf(response);
        try (InputStream body = response.body()) {
            if (response.statusCode() == HTTP_NOT_FOUND) {
                revision = serverRevision;
                return Result.EMPTY;
            }
            expect(response, HTTP_OK);
            if ((serverRevision == revision) && Files.exists(localFile)) {
                return Result.UP_TO_DATE;
            }
            Files.createDirectories(localFile.toAbsolutePath().getParent());
            Path partial = localFile.resolveSibling(localFile.getFileName() + ".download");
            Files.copy(body, partial, StandardCopyOption.REPLACE_EXISTING);
            Files.move(partial, localFile, StandardCopyOption.REPLACE_EXISTING);
        }
        setRevision(serverRevision);
        return Result.DONE;
    }

    /**
     * Uploads a campaign file as the next revision, gzipping it first if it isn't already.
     *
     * @param file the saved campaign, usually {@link #getLocalFile()}
     *
     * @return {@link Result#DONE}, or {@link Result#CONFLICT} if the server has a newer campaign
     *
     * @throws IOException if the file can't be read, the server can't be reached or it refuses the upload
     */
    public Result push(Path file) throws IOException {
        HttpResponse<Void> response = send(request().header("If-Match", CampaignSyncServer.toETag(revision))
                                                 .PUT(HttpRequest.BodyPublishers.ofByteArray(gzipped(file))),
              HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() == HTTP_PRECONDITION_FAILED) {
            return Result.CONFLICT;
        }
        expect(response, HTTP_OK);
        setRevision(revisionOf(response));
        return Result.DONE;
    }

    /**
     * Records the revision the local file now matches, in memory and beside the file.
     */
    private void setRevision(long newRevision) throws IOException {
        revision = newRevision;
        Files.createDirectories(revisionFile.toAbsolutePath().getParent());
        Files.writeString(revisionFile, Long.toString(newRevision));
    }

    /**
     * @return the revision recorded beside a local campaign, 0 if there is none
     */
    private static long readRevision(Path revisionFile) {
        try {
            return Files.exists(revisionFile) ? Long.parseLong(Files.readString(revisionFile).trim()) : 0;
        } catch (IOException | NumberFormatException exception) {
            return 0;
        }
    }

    /**
     * @return a request for the campaign that carries the token
     */
    private HttpRequest.Builder request() {
        return HttpRequest.newBuilder(campaignUri).timeout(TIMEOUT).header("Authorization", "Bearer " + token);
    }

    /**
     * Sends a request and waits for the answer.
     *
     * @throws IOException if the server can't be reached or refuses the token
     */
    private <T> HttpResponse<T> send(HttpRequest.Builder request, HttpResponse.BodyHandler<T> bodyHandler)
          throws IOException {
        try {
            HttpResponse<T> response = httpClient.send(request.build(), bodyHandler);
            if (response.statusCode() == HTTP_UNAUTHORIZED) {
                throw new IOException("The campaign server refused the token");
            }
            return response;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while talking to the campaign server", exception);
        }
    }

    /**
     * @throws IOException if the response doesn't have the expected status
     */
    private static void expect(HttpResponse<?> response, int status) throws IOException {
        if (response.statusCode() != status) {
            throw new IOException("The campaign server answered " + response.statusCode());
        }
    }

    /**
     * @return the revision in the response's {@code ETag}
     *
     * @throws IOException if the response has no revision, so it didn't come from a campaign server
     */
    private static long revisionOf(HttpResponse<?> response) throws IOException {
        String eTag = response.headers().firstValue("ETag").orElse("");
        try {
            return Long.parseLong(eTag.replace("\"", ""));
        } catch (NumberFormatException exception) {
            throw new IOException("The campaign server sent no revision (answered " + response.statusCode() + ")",
                  exception);
        }
    }

    /**
     * @return the file's bytes, gzipped unless they already are
     */
    private static byte[] gzipped(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        if ((bytes.length >= 2) && (bytes[0] == (byte) 0x1f) && (bytes[1] == (byte) 0x8b)) {
            return bytes;
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(buffer)) {
            gzip.write(bytes);
        }
        return buffer.toByteArray();
    }
}
