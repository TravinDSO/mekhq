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
package mekhq.gui;

import static mekhq.utilities.MHQInternationalization.getFormattedTextAt;
import static mekhq.utilities.MHQInternationalization.getTextAt;

import java.awt.Cursor;
import java.awt.GridLayout;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.prefs.Preferences;
import javax.swing.JCheckBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JTextField;

import jakarta.annotation.Nullable;
import megamek.logging.MMLogger;
import mekhq.MekHQ;
import mekhq.campaign.Campaign;
import mekhq.campaign.sync.CampaignSyncClient;
import mekhq.campaign.sync.CampaignSyncClient.Result;
import mekhq.gui.dialog.DataLoadingDialog;

/**
 * The menu and button actions that connect MekHQ to a campaign server ({@link CampaignSyncClient}). Connecting pulls
 * the server's campaign into a local file and opens it like any other save; Push saves the open campaign to that file
 * and uploads it; Pull downloads the server's newest campaign and reopens it.
 *
 * <p>Connecting never overwrites changes saved on this computer but not pushed without asking. A campaign that is
 * already open can also be connected (File menu), so its next Push uploads it.</p>
 *
 * <p>The network calls are short and run while the window shows a wait cursor.</p>
 */
public final class CampaignSyncActions {
    private static final MMLogger LOGGER = MMLogger.create(CampaignSyncActions.class);
    private static final String RESOURCE_BUNDLE = "mekhq.resources.CampaignSync";
    /** Where the last server address is remembered. */
    private static final String SERVER_PREFERENCE = "serverUri";
    /** Where the token is remembered, only if the player ticks the box: user preferences are not encrypted. */
    private static final String TOKEN_PREFERENCE = "token";

    private CampaignSyncActions() {
    }

    /**
     * Asks for the server's address and token and opens its campaign. If the server has no campaign yet, offers to
     * upload one first. If this computer has changes the server doesn't, asks which copy to keep. On success the
     * connection is kept on {@code app} for Push and Pull.
     *
     * @param frame the window to show dialogs over
     * @param app   the running MekHQ
     *
     * @return the campaign file to load, or {@code null} if the player cancelled or it failed
     */
    public static @Nullable File connect(JFrame frame, MekHQ app) {
        CampaignSyncClient client = askForServer(frame);
        if (client == null) {
            return null;
        }
        frame.setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        try {
            long serverRevision = client.fetchRevision();
            if (serverRevision == 0) {
                if (!uploadFirstCampaign(frame, client)) {
                    return null;
                }
            } else if (client.hasUnpushedChanges() && (serverRevision != client.getRevision())) {
                // Both copies changed: the player decides which one to keep
                int choice = choose(frame,
                      getFormattedTextAt(RESOURCE_BUNDLE, "connect.localChanges", client.getRevision(), serverRevision),
                      "connect.keepLocal", "connect.useServer");
                if (choice == 0) {
                    client.keepLocalCampaign(serverRevision);
                } else if ((choice != 1) || (client.pull() == Result.EMPTY)) {
                    return null;
                }
            } else if (!client.hasUnpushedChanges() && (client.pull() == Result.EMPTY)) {
                return null;
            }
            app.setCampaignSyncClient(client);
            LOGGER.info("Connected to campaign server at revision {}", client.getRevision());
            return client.getLocalFile().toFile();
        } catch (IOException exception) {
            showError(frame, exception);
            return null;
        } finally {
            frame.setCursor(Cursor.getDefaultCursor());
        }
    }

    /**
     * Connects the open campaign to a server, so Push uploads it. If the server already has a campaign, the player
     * chooses between keeping the open campaign (the next Push replaces the server's) and opening the server's.
     *
     * @param gui the open campaign's window
     * @param app the running MekHQ
     */
    public static void connectOpenCampaign(CampaignGUI gui, MekHQ app) {
        JFrame frame = gui.getFrame();
        CampaignSyncClient client = askForServer(frame);
        if (client == null) {
            return;
        }
        long serverRevision;
        frame.setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        try {
            serverRevision = client.fetchRevision();
        } catch (IOException exception) {
            showError(frame, exception);
            return;
        } finally {
            frame.setCursor(Cursor.getDefaultCursor());
        }
        if (serverRevision > 0) {
            int choice = choose(frame,
                  getFormattedTextAt(RESOURCE_BUNDLE, "connect.openCampaign", serverRevision, client.getRevision()),
                  "connect.keepOpen", "connect.openServer");
            if (choice == 1) {
                app.setCampaignSyncClient(client);
                pullAndReopen(gui, app, client);
                return;
            } else if (choice != 0) {
                return;
            }
        }
        client.keepLocalCampaign(serverRevision);
        app.setCampaignSyncClient(client);
        JOptionPane.showMessageDialog(frame, getFormattedTextAt(RESOURCE_BUNDLE, "connect.connected", serverRevision),
              getTextAt(RESOURCE_BUNDLE, "connect.title"), JOptionPane.INFORMATION_MESSAGE);
    }

    /**
     * Asks for the server's address and token, prefilled from the last connection.
     *
     * @return a client for that server, or {@code null} if the player cancelled or the address is not valid
     */
    private static @Nullable CampaignSyncClient askForServer(JFrame frame) {
        Preferences preferences = Preferences.userNodeForPackage(CampaignSyncActions.class);
        String savedToken = preferences.get(TOKEN_PREFERENCE, "");
        JTextField txtServer = new JTextField(preferences.get(SERVER_PREFERENCE, "https://"), 30);
        JPasswordField txtToken = new JPasswordField(savedToken, 30);
        JCheckBox chkRemember = new JCheckBox(getTextAt(RESOURCE_BUNDLE, "connect.remember"), !savedToken.isEmpty());
        JPanel panel = new JPanel(new GridLayout(0, 1));
        panel.add(new JLabel(getTextAt(RESOURCE_BUNDLE, "connect.server")));
        panel.add(txtServer);
        panel.add(new JLabel(getTextAt(RESOURCE_BUNDLE, "connect.token")));
        panel.add(txtToken);
        panel.add(chkRemember);
        int choice = JOptionPane.showConfirmDialog(frame, panel, getTextAt(RESOURCE_BUNDLE, "connect.title"),
              JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) {
            return null;
        }
        String token = new String(txtToken.getPassword());
        try {
            URI serverUri = URI.create(txtServer.getText().trim());
            preferences.put(SERVER_PREFERENCE, serverUri.toString());
            if (chkRemember.isSelected()) {
                preferences.put(TOKEN_PREFERENCE, token);
            } else {
                preferences.remove(TOKEN_PREFERENCE);
            }
            return new CampaignSyncClient(serverUri, token, localFileFor(serverUri));
        } catch (IllegalArgumentException exception) {
            showError(frame, exception);
            return null;
        }
    }

    /**
     * Asks the player to pick one of two choices or cancel.
     *
     * @return 0 for the first choice, 1 for the second, anything else for cancel
     */
    private static int choose(JFrame frame, String message, String firstKey, String secondKey) {
        String[] options = { getTextAt(RESOURCE_BUNDLE, firstKey), getTextAt(RESOURCE_BUNDLE, secondKey),
                             getTextAt(RESOURCE_BUNDLE, "connect.cancel") };
        return JOptionPane.showOptionDialog(frame, message, getTextAt(RESOURCE_BUNDLE, "connect.title"),
              JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE, null, options, options[2]);
    }

    /**
     * Saves the open campaign and uploads it to the server. If someone else pushed since this campaign was pulled,
     * nothing is uploaded and the player is told to pull first.
     *
     * @param gui the open campaign's window
     * @param app the running MekHQ
     */
    public static void push(CampaignGUI gui, MekHQ app) {
        CampaignSyncClient client = connectedClient(gui.getFrame(), app);
        if (client == null) {
            return;
        }
        Campaign campaign = gui.getCampaign();
        if (!CampaignGUI.saveCampaign(gui.getFrame(), campaign, client.getLocalFile().toFile())) {
            return;
        }

        gui.getFrame().setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        try {
            Result result = client.push(client.getLocalFile());
            String message = (result == Result.CONFLICT) ?
                                   getTextAt(RESOURCE_BUNDLE, "push.conflict") :
                                   getFormattedTextAt(RESOURCE_BUNDLE, "push.done", client.getRevision());
            JOptionPane.showMessageDialog(gui.getFrame(), message, getTextAt(RESOURCE_BUNDLE, "push.title"),
                  (result == Result.CONFLICT) ? JOptionPane.WARNING_MESSAGE : JOptionPane.INFORMATION_MESSAGE);
        } catch (IOException exception) {
            showError(gui.getFrame(), exception);
        } finally {
            gui.getFrame().setCursor(Cursor.getDefaultCursor());
        }
    }

    /**
     * Downloads the server's newest campaign and reopens it in place of the open one, after the player confirms that
     * changes not yet pushed will be lost.
     *
     * @param gui the open campaign's window
     * @param app the running MekHQ
     */
    public static void pull(CampaignGUI gui, MekHQ app) {
        CampaignSyncClient client = connectedClient(gui.getFrame(), app);
        if (client == null) {
            return;
        }
        int choice = JOptionPane.showConfirmDialog(gui.getFrame(), getTextAt(RESOURCE_BUNDLE, "pull.confirm"),
              getTextAt(RESOURCE_BUNDLE, "pull.title"), JOptionPane.OK_CANCEL_OPTION);
        if (choice != JOptionPane.OK_OPTION) {
            return;
        }

        pullAndReopen(gui, app, client);
    }

    /**
     * Downloads the server's newest campaign and reopens it in place of the open one.
     */
    private static void pullAndReopen(CampaignGUI gui, MekHQ app, CampaignSyncClient client) {
        Result result;
        gui.getFrame().setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        try {
            result = client.pull();
        } catch (IOException exception) {
            showError(gui.getFrame(), exception);
            return;
        } finally {
            gui.getFrame().setCursor(Cursor.getDefaultCursor());
        }
        if (result != Result.DONE) {
            JOptionPane.showMessageDialog(gui.getFrame(), getTextAt(RESOURCE_BUNDLE, "pull.upToDate"),
                  getTextAt(RESOURCE_BUNDLE, "pull.title"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        // Reopen it the way File > Load Campaign does
        JFrame frame = gui.getFrame();
        frame.setVisible(false);
        new DataLoadingDialog(frame, app, client.getLocalFile().toFile(), campaign -> {
            if (campaign != null) {
                app.activateCampaign(campaign);
            } else {
                frame.setVisible(true);
            }
        }).setVisible(true);
    }

    /**
     * Offers to upload a campaign to a server that has none yet, then pulls it back as the local copy.
     *
     * @return {@code true} if a campaign was uploaded and pulled
     */
    private static boolean uploadFirstCampaign(JFrame frame, CampaignSyncClient client) throws IOException {
        int choice = JOptionPane.showConfirmDialog(frame, getTextAt(RESOURCE_BUNDLE, "connect.empty"),
              getTextAt(RESOURCE_BUNDLE, "connect.title"), JOptionPane.OK_CANCEL_OPTION);
        if (choice != JOptionPane.OK_OPTION) {
            return false;
        }
        File file = FileDialogs.openCampaign(frame).orElse(null);
        if (file == null) {
            return false;
        }
        // Someone may have uploaded while the file was being chosen; then their campaign is used instead
        client.push(file.toPath());
        return client.pull() == Result.DONE;
    }

    /**
     * @return the connection, or {@code null} after telling the player the open campaign isn't from a server
     */
    private static @Nullable CampaignSyncClient connectedClient(JFrame frame, MekHQ app) {
        CampaignSyncClient client = app.getCampaignSyncClient();
        if (client == null) {
            JOptionPane.showMessageDialog(frame, getTextAt(RESOURCE_BUNDLE, "notConnected"),
                  getTextAt(RESOURCE_BUNDLE, "connect.title"), JOptionPane.INFORMATION_MESSAGE);
        }
        return client;
    }

    /**
     * @return where a server's campaign is kept: its own folder in the campaigns directory, so two servers never
     *       share a file
     */
    private static Path localFileFor(URI serverUri) {
        String folder = (serverUri.getHost() + "-" + serverUri.getPort()).replaceAll("[^A-Za-z0-9.-]", "_");
        return Path.of(MekHQ.getCampaignsDirectory().getValue(), "server", folder, "campaign.cpnx.gz");
    }

    /**
     * Logs a failed server call and tells the player what went wrong.
     */
    private static void showError(JFrame frame, Exception exception) {
        LOGGER.error(exception, "Campaign server request failed");
        JOptionPane.showMessageDialog(frame,
              getFormattedTextAt(RESOURCE_BUNDLE, "error.text", exception.getMessage()),
              getTextAt(RESOURCE_BUNDLE, "error.title"), JOptionPane.ERROR_MESSAGE);
    }
}
