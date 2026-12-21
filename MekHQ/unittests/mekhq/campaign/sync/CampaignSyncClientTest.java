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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.zip.GZIPInputStream;

import mekhq.campaign.sync.CampaignSyncClient.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CampaignSyncClientTest {
    private static final String TOKEN = "test-token";
    private static final byte[] CAMPAIGN_XML = "<campaign/>".getBytes(StandardCharsets.UTF_8);

    private CampaignSyncServer server;
    private URI serverUri;

    @TempDir
    Path directory;

    @BeforeEach
    void startServer() throws IOException {
        server = CampaignSyncServer.start(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
              directory.resolve("server"), TOKEN, List.of());
        serverUri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    @AfterEach
    void stopServer() {
        server.stop();
    }

    private CampaignSyncClient client(String name) {
        return new CampaignSyncClient(serverUri, TOKEN, directory.resolve(name).resolve("campaign.cpnx.gz"));
    }

    private static byte[] unzipped(Path file) throws IOException {
        try (InputStream input = new GZIPInputStream(Files.newInputStream(file))) {
            return input.readAllBytes();
        }
    }

    @Test
    void pullFromAnEmptyServerFindsNothing() throws IOException {
        assertEquals(Result.EMPTY, client("gm").pull());
    }

    @Test
    void pushedCampaignIsGzippedAndPulledByAnotherClient() throws IOException {
        Path save = directory.resolve("save.cpnx");
        Files.write(save, CAMPAIGN_XML);
        CampaignSyncClient gm = client("gm");
        assertEquals(Result.EMPTY, gm.pull());
        assertEquals(Result.DONE, gm.push(save));
        assertEquals(1, gm.getRevision());

        CampaignSyncClient reader = client("reader");
        assertEquals(Result.DONE, reader.pull());
        assertArrayEquals(CAMPAIGN_XML, unzipped(reader.getLocalFile()));
        assertEquals(Result.UP_TO_DATE, reader.pull());
        assertEquals(1, reader.fetchRevision());
    }

    @Test
    void pushOverSomeoneElsesNewerCampaignIsAConflict() throws IOException {
        Path save = directory.resolve("save.cpnx");
        Files.write(save, CAMPAIGN_XML);
        CampaignSyncClient first = client("first");
        CampaignSyncClient second = client("second");
        first.pull();
        second.pull();

        assertEquals(Result.DONE, first.push(save));
        assertEquals(Result.CONFLICT, second.push(save));
        assertEquals(Result.DONE, second.pull());
        assertEquals(Result.DONE, second.push(save));
        assertEquals(2, server.getRevision());
    }

    @Test
    void wrongTokenIsReported() {
        CampaignSyncClient stranger = new CampaignSyncClient(serverUri, "wrong", directory.resolve("x.cpnx.gz"));
        assertThrows(IOException.class, stranger::pull);
    }

    @Test
    void revisionIsRememberedAcrossRestarts() throws IOException {
        Path save = directory.resolve("save.cpnx");
        Files.write(save, CAMPAIGN_XML);
        CampaignSyncClient gm = client("gm");
        gm.push(save);
        gm.pull();
        assertFalse(gm.hasUnpushedChanges());

        CampaignSyncClient restarted = client("gm");
        assertEquals(1, restarted.getRevision());
        assertEquals(Result.UP_TO_DATE, restarted.pull());
    }

    @Test
    void campaignSavedAfterASyncIsUnpushedAndCanBeKeptOverTheServer() throws IOException {
        Path save = directory.resolve("save.cpnx");
        Files.write(save, CAMPAIGN_XML);
        CampaignSyncClient gm = client("gm");
        gm.push(save);
        gm.pull();
        CampaignSyncClient other = client("other");
        other.pull();
        other.push(save);
        // The GM saves locally after their last sync (the sync is dated a minute earlier), without pulling the other push
        Path revisionFile = gm.getLocalFile().resolveSibling("campaign.cpnx.gz.revision");
        Files.setLastModifiedTime(revisionFile, FileTime.fromMillis(System.currentTimeMillis() - 60_000));

        CampaignSyncClient restarted = client("gm");
        assertTrue(restarted.hasUnpushedChanges());
        assertEquals(Result.CONFLICT, restarted.push(restarted.getLocalFile()));
        restarted.keepLocalCampaign(restarted.fetchRevision());
        assertEquals(Result.DONE, restarted.push(restarted.getLocalFile()));
        assertEquals(3, server.getRevision());
        assertFalse(restarted.hasUnpushedChanges());
    }
}
