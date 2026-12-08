package com.example.projecthawkeye;

import android.Manifest;
import android.content.pm.PackageManager;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.example.projecthawkeye.mesh.GpsFixRequest;
import com.example.projecthawkeye.mesh.MeshSession;
import com.example.projecthawkeye.mesh.MeshStore;
import com.example.projecthawkeye.mesh.PeerDirectory;
import com.example.projecthawkeye.mesh.SosLocation;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class SosPanel {
    static final int REQUEST_LOCATION = 72;
    private final NearbyActivity activity;
    private final MeshSession session;
    private final GpsFixRequest gps;
    private final DateFormat dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
    private final List<String> shown = new ArrayList<>();
    private AlertDialog dialog;
    private Button prepare;
    private TextView feedback;
    private ArrayAdapter<String> events;
    private UUID pendingResponder;
    private boolean awaitingPermission;

    SosPanel(NearbyActivity activity, MeshSession session) {
        this.activity = activity;
        this.session = session;
        gps = new GpsFixRequest(activity);
    }

    void show(UUID responder) {
        if (dialog != null) return;
        View view = activity.getLayoutInflater().inflate(R.layout.dialog_nearby_sos, null);
        TextView label = view.findViewById(R.id.sosResponder);
        boolean verified = session.canSendTo(responder);
        label.setText(responder == null ? activity.getString(R.string.nearby_sos_choose_peer)
                : !verified ? activity.getString(R.string.nearby_sos_verify_peer)
                : activity.getString(R.string.nearby_sos_responder, peerLabel(responder)));
        prepare = view.findViewById(R.id.sosPrepare);
        prepare.setEnabled(verified);
        prepare.setOnClickListener(unused -> {
            if (responder != null) confirm(responder);
        });
        feedback = view.findViewById(R.id.sosFeedback);
        ListView list = view.findViewById(R.id.sosEvents);
        events = new ArrayAdapter<>(activity, android.R.layout.simple_list_item_1);
        list.setAdapter(events);
        shown.clear();
        dialog = new AlertDialog.Builder(activity).setTitle(R.string.nearby_sos_title)
                .setView(view).setNeutralButton(android.R.string.ok, null).create();
        dialog.setOnDismissListener(unused -> {
            gps.cancel();
            pendingResponder = null;
            awaitingPermission = false;
            dialog = null;
            events = null;
        });
        dialog.show();
        refresh();
    }

    void refresh() {
        if (dialog == null) return;
        List<MeshStore.Message> history = session.emergencies();
        List<String> rows = new ArrayList<>();
        for (int i = history.size() - 1; i >= 0; i--) {
            MeshStore.Message item = history.get(i);
            String time = dateFormat.format(new Date(item.timestamp));
            String label = item.outgoing
                    ? activity.getString(R.string.nearby_sos_outgoing, peerLabel(item.peer),
                        item.state == MeshStore.State.DELIVERED && !item.protectedMessage
                            ? activity.getString(R.string.nearby_legacy_delivery) : state(item.state), time)
                    : activity.getString(R.string.nearby_sos_incoming, peerLabel(item.peer), time);
            rows.add(label + "\n" + location(item.location));
        }
        if (rows.isEmpty()) rows.add(activity.getString(R.string.nearby_sos_empty));
        if (shown.equals(rows)) return;
        shown.clear();
        shown.addAll(rows);
        events.setNotifyOnChange(false);
        events.clear();
        events.addAll(rows);
        events.notifyDataSetChanged();
    }

    private void confirm(UUID responder) {
        new AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.nearby_sos_confirm_title, peerLabel(responder)))
                .setMessage(R.string.nearby_sos_confirm_body)
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.nearby_sos_without_gps, (dialog, which) -> queue(responder, null))
                .setPositiveButton(R.string.nearby_sos_with_gps, (dialog, which) -> locate(responder))
                .show();
    }

    private void locate(UUID responder) {
        pendingResponder = responder;
        prepare.setEnabled(false);
        feedback.setText(R.string.nearby_sos_locating);
        if (hasFineLocation()) {
            gps.start(this::finishLocation);
        } else {
            awaitingPermission = true;
            activity.requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQUEST_LOCATION);
        }
    }

    void permissionResult() {
        awaitingPermission = false;
        if (pendingResponder == null || dialog == null) return;
        if (hasFineLocation()) gps.start(this::finishLocation);
        else finishLocation(null);
    }

    void stopLocation() {
        if (pendingResponder != null && !awaitingPermission) {
            gps.cancel();
            finishLocation(null);
        }
    }

    void close() {
        gps.cancel();
        if (dialog != null) dialog.dismiss();
    }

    private boolean hasFineLocation() {
        return activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void finishLocation(SosLocation location) {
        UUID responder = pendingResponder;
        pendingResponder = null;
        if (dialog != null && responder != null) queue(responder, location);
    }

    private void queue(UUID responder, SosLocation location) {
        if (dialog == null) return;
        if (!session.canSendTo(responder)) {
            feedback.setText(R.string.nearby_sos_verify_peer);
            prepare.setEnabled(false);
            return;
        }
        SosLocation fresh = location != null && location.isFresh(System.currentTimeMillis()) ? location : null;
        boolean queued = session.sendSos(responder, fresh);
        feedback.setText(!queued ? R.string.nearby_sos_queue_failed : fresh == null
                ? R.string.nearby_sos_queued_no_fix : R.string.nearby_sos_queued);
        prepare.setEnabled(true);
    }

    private String state(MeshStore.State state) {
        int text;
        switch (state) {
            case SENDING: text = R.string.nearby_sos_sending_state; break;
            case SENT: text = R.string.nearby_sos_sent_state; break;
            case FORWARDED: text = R.string.nearby_sos_forwarded_state; break;
            case DELIVERED: text = R.string.nearby_sos_delivered_state; break;
            case FAILED: text = R.string.nearby_sos_failed_state; break;
            case EXPIRED: text = R.string.nearby_sos_expired_state; break;
            default: text = R.string.nearby_sos_queued_state;
        }
        return activity.getString(text);
    }

    private String location(SosLocation fix) {
        if (fix == null) return activity.getString(R.string.nearby_sos_no_fix);
        String coords = String.format(Locale.ROOT, "%.6f, %.6f", fix.latitude, fix.longitude);
        String time = dateFormat.format(new Date(fix.timestamp));
        String label = activity.getString(R.string.nearby_sos_fix, coords, time);
        if (fix.accuracyMeters >= 0) label += activity.getString(R.string.nearby_sos_accuracy, fix.accuracyMeters);
        if (!fix.isFresh(System.currentTimeMillis())) label += activity.getString(R.string.nearby_sos_stale);
        return label;
    }

    private String peerLabel(UUID id) {
        for (PeerDirectory.Peer peer : session.peers()) {
            if (peer.id.equals(id)) return peer.name + " · " + shortId(id);
        }
        return shortId(id);
    }

    private static String shortId(UUID id) {
        return id.toString().substring(0, 8).toUpperCase(Locale.ROOT);
    }
}
