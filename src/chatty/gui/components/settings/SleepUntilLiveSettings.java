package chatty.gui.components.settings;

import chatty.AutoReplyManager;
import chatty.AutoReplyManager.AutoReplyProfile;
import chatty.SleepUntilLiveManager;
import chatty.SleepUntilLiveManager.StreamerProfilePair;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.util.ArrayList;
import java.util.List;
import javax.swing.BorderFactory;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.table.AbstractTableModel;

/**
 * Settings panel for the Sleep-Until-Live feature.  Lets the user configure
 * which streamer/profile pairs to watch and whether the feature is enabled.
 */
public class SleepUntilLiveSettings extends JPanel {

    private final AutoReplyManager autoReplyManager;

    private final JCheckBox enabledCheck;
    private final PairTableModel tableModel;
    private final JTable table;
    private final JButton addButton;
    private final JButton removeButton;
    private final JLabel statusLabel;

    public SleepUntilLiveSettings(SettingsDialog dialog,
                                   SleepUntilLiveManager sleepManager,
                                   AutoReplyManager autoReplyManager) {
        this.autoReplyManager = autoReplyManager;

        setLayout(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 6, 4, 6);
        gbc.anchor = GridBagConstraints.NORTHWEST;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.gridx = 0;
        gbc.gridy = 0;
        gbc.weightx = 1;

        // Enable toggle
        enabledCheck = new JCheckBox("Enable Sleep-Until-Live mode");
        add(enabledCheck, gbc);

        // Description
        gbc.gridy++;
        JLabel desc = new JLabel("<html><i>When enabled, Chatty will watch for configured streamers to go live "
                + "and automatically activate the paired auto-reply profile.</i></html>");
        add(desc, gbc);

        // Pairs table
        gbc.gridy++;
        gbc.fill = GridBagConstraints.BOTH;
        gbc.weighty = 1;
        tableModel = new PairTableModel();
        table = new JTable(tableModel);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.getColumnModel().getColumn(0).setPreferredWidth(160);
        table.getColumnModel().getColumn(1).setPreferredWidth(200);
        JScrollPane scroll = new BoundaryAwareScrollPane(table);
        scroll.setBorder(BorderFactory.createTitledBorder("Streamer \u2192 Profile pairs"));
        scroll.setPreferredSize(new java.awt.Dimension(400, 180));
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        add(scroll, gbc);

        // Buttons
        gbc.gridy++;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weighty = 0;
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        addButton = new JButton("Add");
        removeButton = new JButton("Remove");
        buttons.add(addButton);
        buttons.add(removeButton);
        add(buttons, gbc);

        // Status
        gbc.gridy++;
        statusLabel = new JLabel(" ");
        add(statusLabel, gbc);

        // Wire buttons
        addButton.addActionListener(e -> showAddDialog());
        removeButton.addActionListener(e -> removeSelected());

        // Sync remove-button enabled state with selection
        table.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                removeButton.setEnabled(table.getSelectedRow() >= 0);
            }
        });
        removeButton.setEnabled(false);
    }

    // -------------------------------------------------------------------------

    public void setData(SleepUntilLiveManager.Config config) {
        enabledCheck.setSelected(config.enabled);
        tableModel.setPairs(config.pairs);
    }

    public SleepUntilLiveManager.Config getData() {
        return new SleepUntilLiveManager.Config(
                enabledCheck.isSelected(),
                tableModel.getPairs());
    }

    // -------------------------------------------------------------------------

    private void showAddDialog() {
        List<AutoReplyProfile> profiles = autoReplyManager.getConfig().getProfiles();
        if (profiles.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "No auto-reply profiles found. Please create a profile first in Auto Reply settings.",
                    "No Profiles", JOptionPane.WARNING_MESSAGE);
            return;
        }

        JTextField streamerField = new JTextField(20);
        JComboBox<ProfileItem> profileCombo = new JComboBox<>();
        for (AutoReplyProfile p : profiles) {
            profileCombo.addItem(new ProfileItem(p));
        }

        JPanel panel = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(2, 4, 2, 4);
        c.anchor = GridBagConstraints.WEST;

        c.gridx = 0; c.gridy = 0;
        panel.add(new JLabel("Streamer login name:"), c);
        c.gridx = 1;
        panel.add(streamerField, c);

        c.gridx = 0; c.gridy = 1;
        panel.add(new JLabel("Auto-reply profile:"), c);
        c.gridx = 1;
        panel.add(profileCombo, c);

        int result = JOptionPane.showConfirmDialog(this, panel,
                "Add Streamer/Profile Pair", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (result != JOptionPane.OK_OPTION) {
            return;
        }

        String streamer = streamerField.getText().trim().toLowerCase(java.util.Locale.ENGLISH);
        if (streamer.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Streamer name cannot be empty.", "Error", JOptionPane.ERROR_MESSAGE);
            return;
        }
        ProfileItem selected = (ProfileItem) profileCombo.getSelectedItem();
        if (selected == null) {
            return;
        }
        tableModel.addPair(new StreamerProfilePair(streamer, selected.profile.getId()));
    }

    private void removeSelected() {
        int row = table.getSelectedRow();
        if (row >= 0) {
            tableModel.removePair(row);
        }
    }

    // -------------------------------------------------------------------------
    // Helpers

    private static final class ProfileItem {
        final AutoReplyProfile profile;

        ProfileItem(AutoReplyProfile profile) {
            this.profile = profile;
        }

        @Override
        public String toString() {
            return profile.getName();
        }
    }

    /** Non-static so it can look up profile names from autoReplyManager. */
    private final class PairTableModel extends AbstractTableModel {

        private final List<StreamerProfilePair> pairs = new ArrayList<>();
        /** Cached profile list — refreshed in setPairs/addPair, not per cell render. */
        private List<AutoReplyProfile> cachedProfiles = new ArrayList<>();

        void setPairs(List<StreamerProfilePair> newPairs) {
            pairs.clear();
            pairs.addAll(newPairs);
            cachedProfiles = autoReplyManager.getConfig().getProfiles();
            fireTableDataChanged();
        }

        List<StreamerProfilePair> getPairs() {
            return new ArrayList<>(pairs);
        }

        void addPair(StreamerProfilePair pair) {
            pairs.add(pair);
            cachedProfiles = autoReplyManager.getConfig().getProfiles();
            fireTableRowsInserted(pairs.size() - 1, pairs.size() - 1);
        }

        void removePair(int row) {
            pairs.remove(row);
            fireTableRowsDeleted(row, row);
        }

        @Override
        public int getRowCount() {
            return pairs.size();
        }

        @Override
        public int getColumnCount() {
            return 2;
        }

        @Override
        public String getColumnName(int col) {
            return col == 0 ? "Streamer" : "Profile";
        }

        @Override
        public Object getValueAt(int row, int col) {
            StreamerProfilePair pair = pairs.get(row);
            if (col == 0) {
                return pair.streamer;
            }
            // Look up profile name from cache (not a deep copy per cell render)
            for (AutoReplyProfile p : cachedProfiles) {
                if (p.getId().equals(pair.profileId)) {
                    return p.getName();
                }
            }
            return pair.profileId;
        }
    }
}
