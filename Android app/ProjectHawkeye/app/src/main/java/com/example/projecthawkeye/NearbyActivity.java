package com.example.projecthawkeye;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.example.projecthawkeye.mesh.BleTransport;
import com.example.projecthawkeye.mesh.MeshIdentity;
import com.example.projecthawkeye.mesh.MeshDiagnostics;
import com.example.projecthawkeye.mesh.MeshSecurity;
import com.example.projecthawkeye.mesh.MeshSession;
import com.example.projecthawkeye.mesh.MeshStore;
import com.example.projecthawkeye.mesh.PeerDirectory;
import com.example.projecthawkeye.mesh.Protocol;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class NearbyActivity extends AppCompatActivity {
    static final String EXTRA_SUGGESTED_NAME = "nearbySuggestedName";
    private static final int REQUEST_NEARBY = 71;
    private static final int REQUEST_NOTIFICATIONS = 73;
    private final List<UUID> peerIds = new ArrayList<>();
    private final List<String> peerLabels = new ArrayList<>();
    private final List<String> shownHistory = new ArrayList<>();
    private final DateFormat dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
    private MeshIdentity identity;
    private MeshSession session;
    private MeshService service;
    private SosPanel sosPanel;
    private UUID selectedPeer;
    private TextView identityLabel;
    private TextView status;
    private TextView counter;
    private TextView empty;
    private Button send;
    private Button permissions;
    private Button power;
    private Button fingerprints;
    private EditText composer;
    private Spinner peers;
    private ListView history;
    private ArrayAdapter<String> historyAdapter;
    private boolean bound;
    private boolean askedNotifications;
    private final Runnable serviceChanged = this::refresh;
    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((MeshService.LocalBinder) binder).getService();
            service.addChangeListener(serviceChanged);
            refresh();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            dropService();
            refresh();
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_nearby);
        applyInsets(findViewById(R.id.nearbyRoot));
        if (state != null && state.getString("peer") != null) {
            selectedPeer = UUID.fromString(state.getString("peer"));
        }
        identityLabel = findViewById(R.id.nearbyIdentity);
        status = findViewById(R.id.nearbyStatus);
        counter = findViewById(R.id.nearbyCounter);
        send = findViewById(R.id.nearbySend);
        permissions = findViewById(R.id.nearbyPermissions);
        power = findViewById(R.id.nearbyPower);
        fingerprints = findViewById(R.id.nearbyFingerprints);
        composer = findViewById(R.id.nearbyCompose);
        peers = findViewById(R.id.nearbyPeers);
        history = findViewById(R.id.nearbyHistory);
        empty = findViewById(R.id.nearbyEmpty);
        history.setEmptyView(empty);
        historyAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
        history.setAdapter(historyAdapter);
        peers.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= peerIds.size() || position != peers.getSelectedItemPosition()) return;
                UUID target = peerIds.get(position);
                if (!target.equals(selectedPeer)) {
                    selectedPeer = target;
                    refreshHistory(true);
                    updateCounter();
                    updateTrust();
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        composer.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                updateCounter();
            }

            @Override
            public void afterTextChanged(Editable s) {}
        });
        permissions.setOnClickListener(view -> {
            if (service == null) return;
            if (service.isRunning()) service.stopMesh();
            else requestMeshStart();
        });
        power.setOnClickListener(view -> settings());
        fingerprints.setOnClickListener(view -> openFingerprints());
        findViewById(R.id.nearbyEditName).setOnClickListener(view -> editName());
        send.setOnClickListener(view -> sendMessage());
        findViewById(R.id.nearbySos).setOnClickListener(view -> {
            if (sosPanel != null) sosPanel.show(selectedPeer);
        });
        refresh();
    }

    @Override
    protected void onStart() {
        super.onStart();
        bound = bindService(MeshService.bindIntent(this, suggestedName()), connection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (service != null) service.refreshPermissions();
        refresh();
    }

    @Override
    protected void onStop() {
        if (sosPanel != null) sosPanel.stopLocation();
        dropService();
        if (bound) {
            unbindService(connection);
            bound = false;
        }
        super.onStop();
    }

    private void dropService() {
        if (service != null) service.removeChangeListener(serviceChanged);
        if (sosPanel != null) sosPanel.close();
        service = null;
        session = null;
        identity = null;
        sosPanel = null;
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle state) {
        if (selectedPeer != null) state.putString("peer", selectedPeer.toString());
        super.onSaveInstanceState(state);
    }

    @Override
    public void onRequestPermissionsResult(int request, @NonNull String[] requested,
                                           @NonNull int[] results) {
        super.onRequestPermissionsResult(request, requested, results);
        if (request == REQUEST_NEARBY && hasNearbyPermissions()) requestMeshStart();
        if (request == REQUEST_NOTIFICATIONS) startMesh();
        if (request == SosPanel.REQUEST_LOCATION && sosPanel != null) sosPanel.permissionResult();
    }

    private String suggestedName() {
        return getIntent().getStringExtra(EXTRA_SUGGESTED_NAME);
    }

    private void requestMeshStart() {
        if (!hasNearbyPermissions()) {
            requestPermissions(BleTransport.permissions(), REQUEST_NEARBY);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !askedNotifications
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askedNotifications = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
        } else {
            startMesh();
        }
    }

    private void startMesh() {
        if (isFinishing() || !hasNearbyPermissions()) return;
        try {
            MeshService.start(this, suggestedName());
        } catch (RuntimeException unavailable) {
            MeshDiagnostics.process().error(MeshDiagnostics.Event.PLATFORM_ERROR, System.currentTimeMillis());
            Toast.makeText(this, R.string.nearby_start_error, Toast.LENGTH_LONG).show();
        }
    }

    private boolean hasNearbyPermissions() {
        for (String permission : BleTransport.permissions()) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void refresh() {
        if (service != null && service.session() != session) {
            session = service.session();
            identity = service.identity();
            if (sosPanel != null) sosPanel.close();
            sosPanel = session == null ? null : new SosPanel(this, session);
        }
        boolean ready = session != null && identity != null;
        boolean active = service != null && service.isRunning();
        status.setText(service != null && service.error() != null ? service.error()
                : ready && active ? session.status() : getString(ready ? R.string.nearby_mesh_off : R.string.nearby_connecting_service));
        permissions.setText(active ? R.string.nearby_stop_mesh : R.string.nearby_start_mesh);
        permissions.setEnabled(ready);
        fingerprints.setEnabled(ready);
        findViewById(R.id.nearbyEditName).setEnabled(ready);
        findViewById(R.id.nearbySos).setEnabled(ready);
        if (!ready) {
            send.setEnabled(false);
            return;
        }
        identityLabel.setText(getString(R.string.nearby_identity, identity.name(), shortId(identity.id)));
        List<PeerDirectory.Peer> entries = session.peers();
        entries.sort(Comparator.comparing((PeerDirectory.Peer peer) -> peer.name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(peer -> peer.id));
        List<UUID> ids = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (PeerDirectory.Peer peer : entries) {
            ids.add(peer.id);
            labels.add(getString(peer.connected ? R.string.nearby_peer_connected : R.string.nearby_peer_offline,
                    peer.name, shortId(peer.id)));
        }
        UUID previous = selectedPeer;
        if (!ids.contains(selectedPeer)) selectedPeer = ids.isEmpty() ? null : ids.get(0);
        if (!ids.equals(peerIds) || !labels.equals(peerLabels)) {
            peerIds.clear();
            peerIds.addAll(ids);
            peerLabels.clear();
            peerLabels.addAll(labels);
            ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            peers.setAdapter(adapter);
            if (selectedPeer != null) peers.setSelection(ids.indexOf(selectedPeer));
        }
        peers.setVisibility(ids.isEmpty() ? View.GONE : View.VISIBLE);
        refreshHistory(!java.util.Objects.equals(previous, selectedPeer));
        updateCounter();
        updateTrust();
        if (sosPanel != null) sosPanel.refresh();
    }

    private void settings() {
        MeshService mesh = service;
        boolean canChangePower = mesh != null && mesh.session() != null;
        String diagnostics = getString(R.string.mesh_diagnostics);
        String[] items = canChangePower ? new String[]{diagnostics,
                getString(mesh.isPowerSaving() ? R.string.nearby_saver : R.string.nearby_balanced)}
                : new String[]{diagnostics};
        new AlertDialog.Builder(this).setTitle(R.string.nearby_settings).setItems(items, (dialog, which) -> {
            if (which == 0) startActivity(new Intent(this, DiagnosticsActivity.class));
            else if (service == mesh) mesh.setPowerSaving(!mesh.isPowerSaving());
        }).show();
    }

    private void refreshHistory(boolean newConversation) {
        List<String> rows = new ArrayList<>();
        empty.setText(selectedPeer == null ? R.string.nearby_no_peers : R.string.nearby_no_messages);
        if (selectedPeer != null && session != null) {
            String name = session.peers().stream().filter(peer -> peer.id.equals(selectedPeer))
                    .map(peer -> peer.name).findFirst().orElse(shortId(selectedPeer));
            for (MeshStore.Message message : session.history(selectedPeer)) {
                String time = dateFormat.format(new Date(message.timestamp));
                rows.add(message.outgoing
                        ? getString(R.string.nearby_sent_row, message.state == MeshStore.State.DELIVERED
                            && !message.protectedMessage ? getString(R.string.nearby_legacy_delivery)
                            : stateLabel(message.state), time, message.text)
                        : getString(R.string.nearby_received_row, name, time, message.text));
            }
        }
        if (rows.equals(shownHistory) && !newConversation) return;
        boolean atEnd = history.getLastVisiblePosition() >= shownHistory.size() - 1;
        shownHistory.clear();
        shownHistory.addAll(rows);
        historyAdapter.setNotifyOnChange(false);
        historyAdapter.clear();
        historyAdapter.addAll(rows);
        historyAdapter.notifyDataSetChanged();
        if ((newConversation || atEnd) && !rows.isEmpty()) history.setSelection(rows.size() - 1);
    }

    private void updateCounter() {
        String value = composer.getText().toString();
        try {
            int bytes = Protocol.byteCount(value);
            counter.setText(getString(R.string.nearby_message_bytes, bytes, Protocol.CHAT_BYTES));
            send.setEnabled(session != null && session.canSendTo(selectedPeer)
                    && bytes <= Protocol.CHAT_BYTES && Protocol.hasText(value));
        } catch (IllegalArgumentException invalid) {
            counter.setText(R.string.nearby_invalid_unicode);
            send.setEnabled(false);
        }
    }

    private void sendMessage() {
        if (!send.isEnabled()) return;
        if (session.send(selectedPeer, composer.getText().toString())) {
            composer.setText("");
        } else {
            Toast.makeText(this, R.string.nearby_queue_failed, Toast.LENGTH_LONG).show();
        }
    }

    private void editName() {
        if (identity == null || session == null) return;
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(identity.name());
        input.setSelectAllOnFocus(true);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.nearby_name_prompt, Protocol.NAME_BYTES))
                .setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.nearby_save, null)
                .create();
        dialog.setOnShowListener(unused -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            try {
                if (!identity.setName(input.getText().toString())) {
                    input.setError(getString(R.string.nearby_name_save_failed));
                    return;
                }
            } catch (IllegalArgumentException invalid) {
                input.setError(getString(R.string.nearby_name_invalid, Protocol.NAME_BYTES));
                return;
            }
            session.nameChanged();
            refresh();
            dialog.dismiss();
        }));
        dialog.show();
    }

    private void updateTrust() {
        MeshSecurity.Contact contact = session == null ? null : session.contact(selectedPeer);
        int label = R.string.nearby_fingerprints;
        if (selectedPeer != null) {
            label = contact == null ? R.string.nearby_no_key
                    : contact.status == MeshSecurity.Status.KEY_CHANGED ? R.string.nearby_changed_key
                    : contact.verified() ? R.string.nearby_verified_key : R.string.nearby_unverified_key;
        }
        fingerprints.setText(label);
    }

    private void openFingerprints() {
        if (session == null) return;
        UUID peer = selectedPeer;
        MeshSecurity.Contact contact = session.contact(peer);
        String details = getString(R.string.nearby_own_fingerprint, formatFingerprint(session.fingerprint()));
        if (contact == null) {
            new AlertDialog.Builder(this).setTitle(R.string.nearby_fingerprints)
                    .setMessage(details + "\n\n" + getString(R.string.nearby_fingerprint_no_contact))
                    .setPositiveButton(android.R.string.ok, null).show();
            return;
        }
        details += "\n\n" + getString(R.string.nearby_peer_fingerprint, formatFingerprint(contact.fingerprint));
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle(R.string.nearby_fingerprints)
                .setPositiveButton(android.R.string.ok, null);
        if (contact.status == MeshSecurity.Status.KEY_CHANGED) {
            details += "\n\n" + getString(R.string.nearby_fingerprint_replacement,
                    formatFingerprint(contact.pendingFingerprint));
        }
        if (contact.verified() || contact.status == MeshSecurity.Status.KEY_CHANGED) {
            dialog.setNeutralButton(R.string.nearby_reset_trust, (ignored, which) -> confirmReset(peer));
        } else {
            dialog.setNeutralButton(R.string.nearby_compare, (ignored, which) -> confirmFingerprint(peer));
        }
        dialog.setMessage(details).show();
    }

    private void confirmReset(UUID peer) {
        new AlertDialog.Builder(this).setTitle(R.string.nearby_reset_trust)
                .setMessage(R.string.nearby_reset_trust_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.nearby_reset_trust, (dialog, which) -> {
                    if (session != null) session.resetTrust(peer);
                }).show();
    }

    private void confirmFingerprint(UUID peer) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(R.string.nearby_fingerprint_hint);
        AlertDialog verification = new AlertDialog.Builder(this).setTitle(R.string.nearby_compare)
                .setMessage(R.string.nearby_compare_instruction).setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.nearby_verify, null).create();
        verification.setOnShowListener(dialog -> verification.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(view -> {
                    String fingerprint = input.getText().toString().replaceAll("[\\s:-]", "").toUpperCase(Locale.ROOT);
                    if (session != null && session.verify(peer, fingerprint)) verification.dismiss();
                    else input.setError(getString(R.string.nearby_fingerprint_mismatch));
                }));
        verification.show();
    }

    private static String formatFingerprint(String input) {
        if (input == null) return "";
        return input.replaceAll("(.{8})(?!$)", "$1 ");
    }

    private static String shortId(UUID id) {
        return id.toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }

    private static String stateLabel(MeshStore.State state) {
        String value = state.name().toLowerCase(Locale.ROOT);
        return Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    private static void applyInsets(View root) {
        int padding = root.getPaddingLeft();
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, windowInsets) -> {
            Insets inset = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            view.setPadding(padding + inset.left, padding + inset.top,
                    padding + inset.right, padding + inset.bottom);
            return windowInsets;
        });
        ViewCompat.requestApplyInsets(root);
    }
}
