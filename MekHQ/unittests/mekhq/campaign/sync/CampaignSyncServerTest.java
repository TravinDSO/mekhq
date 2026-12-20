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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CampaignSyncServerTest {
    private static final String TOKEN = "test-token";
    private static final String ALLOWED_ORIGIN = "https://vtt.example.com";
    private static final byte[] GZIP_CAMPAIGN = { (byte) 0x1f, (byte) 0x8b, 1, 2, 3 };

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private CampaignSyncServer server;
    private URI campaignUri;

    @TempDir
    Path directory;

    @BeforeEach
    void startServer() throws IOException {
        server = CampaignSyncServer.start(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), directory,
              TOKEN, List.of(ALLOWED_ORIGIN));
        campaignUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort()
                                       + CampaignSyncServer.CAMPAIGN_PATH);
    }

    @AfterEach
    void stopServer() {
        server.stop();
    }

    private HttpResponse<byte[]> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return httpClient.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpRequest.Builder authorized() {
        return HttpRequest.newBuilder(campaignUri).header("Authorization", "Bearer " + TOKEN);
    }

    private HttpRequest.Builder put(long basedOn, byte[] campaign) {
        return authorized().header("If-Match", CampaignSyncServer.toETag(basedOn))
                     .PUT(HttpRequest.BodyPublishers.ofByteArray(campaign));
    }

    @Test
    void requestsWithoutTheTokenAreRefused() throws Exception {
        assertEquals(401, send(HttpRequest.newBuilder(campaignUri)).statusCode());
        assertEquals(401,
              send(HttpRequest.newBuilder(campaignUri).header("Authorization", "Bearer wrong")).statusCode());
    }

    @Test
    void emptyServerIsRevisionZero() throws Exception {
        HttpResponse<byte[]> response = send(authorized());
        assertEquals(404, response.statusCode());
        assertEquals("\"0\"", response.headers().firstValue("ETag").orElse(""));
    }

    @Test
    void uploadIsStoredAndServedBack() throws Exception {
        HttpResponse<byte[]> upload = send(put(0, GZIP_CAMPAIGN));
        assertEquals(200, upload.statusCode());
        assertEquals("\"1\"", upload.headers().firstValue("ETag").orElse(""));

        HttpResponse<byte[]> download = send(authorized());
        assertEquals(200, download.statusCode());
        assertEquals("\"1\"", download.headers().firstValue("ETag").orElse(""));
        assertEquals(GZIP_CAMPAIGN.length, download.body().length);
    }

    @Test
    void uploadBasedOnAnOldRevisionIsRefused() throws Exception {
        send(put(0, GZIP_CAMPAIGN));
        assertEquals(412, send(put(0, GZIP_CAMPAIGN)).statusCode());
        assertEquals(1, server.getRevision());
    }

    @Test
    void uploadWithoutABaseRevisionIsRefused() throws Exception {
        HttpRequest.Builder request = authorized().PUT(HttpRequest.BodyPublishers.ofByteArray(GZIP_CAMPAIGN));
        assertEquals(428, send(request).statusCode());
    }

    @Test
    void uploadThatIsNotGzippedIsRefused() throws Exception {
        assertEquals(400, send(put(0, new byte[] { '<', 'x', '>' })).statusCode());
        assertEquals(0, server.getRevision());
    }

    @Test
    void onlyTheLastRevisionsAreKeptAndTheNewestSurvivesARestart() throws Exception {
        int uploads = CampaignSyncServer.KEPT_REVISIONS + 3;
        for (int revision = 0; revision < uploads; revision++) {
            send(put(revision, GZIP_CAMPAIGN));
        }
        try (var files = Files.list(directory)) {
            assertEquals(CampaignSyncServer.KEPT_REVISIONS, files.count());
        }

        server.stop();
        startServer();
        assertEquals(uploads, server.getRevision());
    }

    @Test
    void blankTokenIsRefused() {
        InetSocketAddress address = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        assertThrows(IllegalArgumentException.class, () -> CampaignSyncServer.start(address, directory, " ",
              List.of()));
    }

    @Test
    void allowedSiteGetsItsPreflightAnsweredWithoutTheToken() throws Exception {
        HttpRequest.Builder preflight = HttpRequest.newBuilder(campaignUri).header("Origin", ALLOWED_ORIGIN)
                                              .method("OPTIONS", HttpRequest.BodyPublishers.noBody());
        HttpResponse<byte[]> response = send(preflight);
        assertEquals(204, response.statusCode());
        assertEquals(ALLOWED_ORIGIN, response.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
        assertTrue(response.headers().firstValue("Access-Control-Allow-Headers").orElse("").contains("Authorization"));
    }

    @Test
    void allowedSiteCanReadTheRevision() throws Exception {
        HttpResponse<byte[]> response = send(authorized().header("Origin", ALLOWED_ORIGIN));
        assertEquals(ALLOWED_ORIGIN, response.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
        assertEquals("ETag", response.headers().firstValue("Access-Control-Expose-Headers").orElse(""));
    }

    @Test
    void otherSitesGetNoCorsHeaders() throws Exception {
        HttpRequest.Builder preflight = HttpRequest.newBuilder(campaignUri).header("Origin", "https://other.example.com")
                                              .method("OPTIONS", HttpRequest.BodyPublishers.noBody());
        HttpResponse<byte[]> response = send(preflight);
        assertEquals(401, response.statusCode());
        assertTrue(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
    }

    @Test
    void originsAreParsedFromACommaSeparatedList() {
        assertEquals(List.of("https://a.example.com", "http://b.example.com:30000"),
              CampaignSyncServer.parseOrigins(" https://a.example.com/, ,http://b.example.com:30000"));
        assertEquals(List.of(), CampaignSyncServer.parseOrigins(null));
    }
}
