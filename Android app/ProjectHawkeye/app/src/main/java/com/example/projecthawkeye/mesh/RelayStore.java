package com.example.projecthawkeye.mesh;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Durable relay queue and per-neighbor custody history. */
public final class RelayStore extends SQLiteOpenHelper {
    static final int MAX_LIVE = 128;
    static final int MAX_CHAT = 96;
    static final int MAX_CHAT_AND_ACK = 112;
    static final int MAX_RECEIPTS = 2048;
    static final int MAX_NEIGHBORS = 8;
    static final long MIN_EGRESS_SPACING_MS = 500;
    private static final UUID ZERO = new UUID(0, 0);
    private static final String DATABASE = "hawkeye_relay.db";

    public enum ReceiveResult { STORED, DUPLICATE, REJECTED }

    public static final class Candidate {
        public final Packet packet;
        public final UUID ingress;
        public final UUID reverseHint;
        private final long rowId;
        private final boolean queued;

        Candidate(Cursor row) {
            rowId = row.getLong(0);
            packet = Protocol.decode(row.getBlob(1));
            ingress = row.isNull(2) ? null : UUID.fromString(row.getString(2));
            reverseHint = row.isNull(3) ? null : UUID.fromString(row.getString(3));
            queued = row.getInt(4) != 0;
        }
    }

    private final DeliveryPolicy policy;
    private final StorageCipher cipher;
    private MeshDiagnostics diagnostics;

    void setDiagnostics(MeshDiagnostics diagnostics) {
        this.diagnostics = diagnostics;
    }

    int pendingCount(long now) {
        return pendingCount(getReadableDatabase(), now);
    }

    static Integer pendingCount(Context context, long now) {
        java.io.File file = context.getDatabasePath(DATABASE);
        if (!file.isFile()) return null;
        try (SQLiteDatabase database = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READONLY)) {
            return pendingCount(database, now);
        } catch (android.database.sqlite.SQLiteException | SecurityException unavailable) {
            return null;
        }
    }

    private static int pendingCount(SQLiteDatabase database, long now) {
        return count(database, "SELECT COUNT(*) FROM relay WHERE queued = 1 AND expires_at > ?"
                        + " AND type IN ('SEALED_CHAT','SEALED_SOS','SEALED_ACK')",
                new String[]{Long.toString(now)});
    }

    public RelayStore(Context context) {
        this(context, DATABASE, new DeliveryPolicy(4, 2_000, 15_000));
    }

    RelayStore(Context context, String database, DeliveryPolicy policy) {
        this(context, database, policy, null);
    }

    public RelayStore(Context context, StorageCipher cipher) {
        this(context, DATABASE, new DeliveryPolicy(4, 2_000, 15_000), cipher);
    }

    RelayStore(Context context, String database, DeliveryPolicy policy, StorageCipher cipher) {
        super(context.getApplicationContext(), database, null, 2);
        this.policy = policy;
        this.cipher = cipher;
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE relay ("
                + " entry_id INTEGER PRIMARY KEY AUTOINCREMENT, type TEXT NOT NULL,"
                + " message_id TEXT NOT NULL, sender TEXT NOT NULL, recipient TEXT NOT NULL,"
                + " expires_at INTEGER NOT NULL, wire BLOB NOT NULL, ingress TEXT, reverse_hint TEXT,"
                + " queued INTEGER NOT NULL DEFAULT 1, next_egress INTEGER NOT NULL DEFAULT 0, legacy_archive BLOB,"
                + " UNIQUE(type, message_id, sender))");
        db.execSQL("CREATE INDEX relay_expiry ON relay(expires_at)");
        db.execSQL("CREATE TABLE attempts ("
                + " entry_id INTEGER NOT NULL REFERENCES relay(entry_id) ON DELETE CASCADE,"
                + " neighbor TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,"
                + " state TEXT NOT NULL, next_attempt INTEGER NOT NULL DEFAULT 0,"
                + " transmitted INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(entry_id, neighbor))");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion != 1 || newVersion != 2) throw new IllegalStateException("Missing relay database migration");
        db.execSQL("ALTER TABLE relay ADD COLUMN legacy_archive BLOB");
    }

    @Override
    public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        if (cipher == null || db.isReadOnly()) return;
        try (Cursor ignored = db.rawQuery("PRAGMA secure_delete=ON", null)) {
            ignored.moveToFirst();
        }
        db.beginTransaction();
        try {
            while (true) {
                try (Cursor row = db.rawQuery("SELECT entry_id,wire FROM relay WHERE type IN ('CHAT','SOS','ACK')"
                        + " AND legacy_archive IS NULL LIMIT 64", null)) {
                    if (!row.moveToFirst()) break;
                    do {
                        String id = Long.toString(row.getLong(0));
                        byte[] aad = ("hawkeye-legacy-relay/" + id).getBytes(StandardCharsets.US_ASCII);
                        ContentValues update = new ContentValues();
                        update.put("legacy_archive", cipher.encryptAtRest(aad, row.getBlob(1)));
                        update.put("wire", new byte[0]);
                        update.put("queued", 0);
                        db.update("relay", update, "entry_id = ?", new String[]{id});
                    } while (row.moveToNext());
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public ReceiveResult receive(Packet packet, UUID ingress, long now) {
        if (ingress == null || ZERO.equals(ingress) || ingress.equals(packet.recipient)
                || packet.hopsRemaining < 1) {
            return ReceiveResult.REJECTED;
        }
        return store(packet, ingress, null, now);
    }

    public ReceiveResult enqueueAck(Packet ack, UUID preferredNeighbor, long now) {
        if (ack.type.logical() != Packet.Type.ACK || ack.hopCount != 0 || ZERO.equals(preferredNeighbor)) {
            return ReceiveResult.REJECTED;
        }
        return store(ack, null, preferredNeighbor, now);
    }

    public Packet storedProtectedAck(Packet ack) {
        String[] key = {ack.id.toString(), ack.sender.toString(), ack.recipient.toString(),
                Long.toString(ack.expiresAt)};
        try (Cursor row = getReadableDatabase().query("relay", new String[]{"wire"},
                "type = 'SEALED_ACK' AND message_id = ? AND sender = ? AND recipient = ? AND expires_at = ?"
                        + " AND ingress IS NULL", key, null, null, null)) {
            return row.moveToFirst() ? Protocol.decode(row.getBlob(0)) : null;
        }
    }

    private ReceiveResult store(Packet packet, UUID ingress, UUID preferredNeighbor, long now) {
        if (!packet.type.isRoutable() || (cipher != null && !Protocol.protectedTraffic(packet))
                || !Protocol.isCurrent(packet, now)) {
            return ReceiveResult.REJECTED;
        }
        byte[] wire;
        try {
            wire = Protocol.encode(packet);
        } catch (IllegalArgumentException malformed) {
            return ReceiveResult.REJECTED;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            prune(db, now);
            Candidate existing = find(db, packet);
            if (existing != null) {
                if (!sameEvent(existing.packet, packet) || (ingress == null && existing.ingress != null)) {
                    return ReceiveResult.REJECTED;
                }
                if (ingress != null) {
                    if (!ingress.equals(existing.ingress) && !ingress.equals(packet.sender)) {
                        markVisited(db, existing.rowId, ingress);
                    }
                    UUID reverseHint = consumeAcknowledged(db, packet);
                    if (existing.reverseHint == null && reverseHint != null) {
                        setReverseHint(db, existing.rowId, reverseHint);
                    }
                } else if (preferredNeighbor != null) {
                    if (existing.queued) {
                        setReverseHint(db, existing.rowId, preferredNeighbor);
                        rearmAcknowledgement(db, existing.rowId, preferredNeighbor);
                    } else if (packet.recipient.equals(preferredNeighbor) && canQueue(db, packet.type)
                            && rearmAcknowledgement(db, existing.rowId, preferredNeighbor)) {
                        setReverseHint(db, existing.rowId, preferredNeighbor);
                        setQueued(db, existing.rowId, true);
                    }
                }
                db.setTransactionSuccessful();
                return ReceiveResult.DUPLICATE;
            }

            // Transfer a matched data packet's queue slot to its ACK in one transaction.
            UUID reverseHint = ingress == null ? preferredNeighbor : consumeAcknowledged(db, packet);
            if (count(db, "SELECT COUNT(*) FROM relay", null) >= MAX_RECEIPTS
                    || !canQueue(db, packet.type)) {
                return ReceiveResult.REJECTED;
            }
            ContentValues values = new ContentValues();
            values.put("type", packet.type.name());
            values.put("message_id", packet.id.toString());
            values.put("sender", packet.sender.toString());
            values.put("recipient", packet.recipient.toString());
            values.put("expires_at", packet.expiresAt);
            values.put("wire", wire);
            if (ingress != null) values.put("ingress", ingress.toString());
            if (reverseHint != null) values.put("reverse_hint", reverseHint.toString());
            db.insertOrThrow("relay", null, values);
            db.setTransactionSuccessful();
            return ReceiveResult.STORED;
        } finally {
            db.endTransaction();
        }
    }

    public List<Candidate> candidates(UUID neighbor, long now) {
        List<Candidate> eligible = new ArrayList<>();
        if (neighbor == null || ZERO.equals(neighbor)) return eligible;
        try (Cursor rows = eligible(getReadableDatabase(), neighbor, now, null)) {
            while (rows.moveToNext()) eligible.add(new Candidate(rows));
        }
        return eligible;
    }

    public boolean beginAttempt(Candidate candidate, UUID neighbor, long now) {
        if (neighbor == null || ZERO.equals(neighbor)) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try (Cursor row = eligible(db, neighbor, now, candidate.rowId)) {
            if (!row.moveToFirst()) {
                db.setTransactionSuccessful();
                return false;
            }
            int attempts = row.getInt(5) + 1;
            long next = policy.retryAt(attempts, now);
            ContentValues values = attemptValues("SENDING", next);
            values.put("attempts", attempts);
            String[] key = attemptKey(candidate.rowId, neighbor);
            if (db.update("attempts", values, "entry_id = ? AND neighbor = ?", key) == 0) {
                values.put("entry_id", candidate.rowId);
                values.put("neighbor", neighbor.toString());
                db.insertOrThrow("attempts", null, values);
            }
            ContentValues cooldown = new ContentValues();
            cooldown.put("next_egress", now > Long.MAX_VALUE - MIN_EGRESS_SPACING_MS
                    ? Long.MAX_VALUE : now + MIN_EGRESS_SPACING_MS);
            db.update("relay", cooldown, "entry_id = ?", new String[]{key[0]});
            db.setTransactionSuccessful();
            if (attempts > 1 && diagnostics != null) diagnostics.increment(MeshDiagnostics.Counter.RETRIES);
            return true;
        } finally {
            db.endTransaction();
        }
    }

    public void finishAttempt(Candidate candidate, UUID neighbor, boolean sent, long now) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String key = "entry_id = ? AND neighbor = ? AND state = 'SENDING'";
            String[] args = attemptKey(candidate.rowId, neighbor);
            try (Cursor row = db.query("attempts", new String[]{"attempts", "next_attempt"},
                    key, args, null, null, null)) {
                if (row.moveToFirst()) {
                    long next = row.getLong(1);
                    if (sent || next <= now) next = policy.retryAt(row.getInt(0), now);
                    ContentValues values = attemptValues("READY", next);
                    if (sent) values.put("transmitted", 1);
                    db.update("attempts", values, key, args);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public boolean acceptCustody(Protocol.Custody receipt, UUID neighbor, long now) {
        if (!receipt.type.isRoutable() || receipt.expiresAt <= now || neighbor == null) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String[] args = {receipt.type.name(), receipt.id.toString(), receipt.sender.toString(),
                    receipt.recipient.toString(), Long.toString(receipt.expiresAt)};
            boolean accepted = false;
            try (Cursor row = db.query("relay", new String[]{"entry_id"},
                    "type = ? AND message_id = ? AND sender = ? AND recipient = ? AND expires_at = ?"
                    + " AND queued = 1", args, null, null, null)) {
                if (row.moveToFirst()) {
                    long entryId = row.getLong(0);
                    ContentValues values = new ContentValues();
                    values.put("state", "VISITED");
                    values.put("transmitted", 1);
                    accepted = db.update("attempts", values,
                            "entry_id = ? AND neighbor = ? AND attempts > 0",
                            attemptKey(entryId, neighbor)) > 0;
                    if (accepted && receipt.type.logical() == Packet.Type.ACK
                            && receipt.recipient.equals(neighbor)) {
                        setQueued(db, entryId, false);
                    }
                }
            }
            db.setTransactionSuccessful();
            return accepted;
        } finally {
            db.endTransaction();
        }
    }

    public void maintain(long now) {
        prune(getWritableDatabase(), now);
    }

    public void recover(long now) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            prune(db, now);
            // A remote may have received a write just before process death.
            ContentValues values = new ContentValues();
            values.put("state", "READY");
            values.put("transmitted", 1);
            db.update("attempts", values, "state = 'SENDING'", null);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private Cursor eligible(SQLiteDatabase db, UUID neighbor, long now, Long rowId) {
        String peer = neighbor.toString();
        String time = Long.toString(now);
        String maxAttempts = Integer.toString(policy.maxAttempts());
        String[] args = rowId == null ? new String[]{peer, time, time, peer, peer, time, maxAttempts, peer}
                : new String[]{peer, time, time, peer, peer, time, maxAttempts, peer, Long.toString(rowId)};
        return db.rawQuery("SELECT r.entry_id, r.wire, r.ingress, r.reverse_hint, r.queued,"
                + " COALESCE(a.attempts, 0)"
                + " FROM relay r LEFT JOIN attempts a ON r.entry_id = a.entry_id AND a.neighbor = ?"
                + " WHERE r.queued = 1 AND r.expires_at > ? AND r.next_egress <= ?"
                + " AND (r.ingress IS NULL OR r.ingress <> ?) AND r.sender <> ?"
                + " AND (a.state IS NULL OR (a.state = 'READY' AND a.next_attempt <= ? AND a.attempts < ?))"
                + " AND (a.state IS NOT NULL OR (SELECT COUNT(*) FROM attempts n"
                + " WHERE n.entry_id = r.entry_id) < CASE WHEN r.recipient = ? THEN " + MAX_NEIGHBORS
                + " ELSE " + (MAX_NEIGHBORS - 1) + " END)"
                + " AND NOT EXISTS (SELECT 1 FROM attempts f WHERE f.entry_id = r.entry_id"
                + " AND (f.state = 'SENDING' OR (f.state = 'VISITED' AND f.neighbor = r.recipient)))"
                + (rowId == null ? "" : " AND r.entry_id = ?")
                + " ORDER BY CASE WHEN r.type IN ('SOS','SEALED_SOS') THEN 0"
                + " WHEN r.type IN ('ACK','SEALED_ACK') THEN 1 ELSE 2 END, r.entry_id",
                args);
    }

    private static Candidate find(SQLiteDatabase db, Packet packet) {
        String[] args = {packet.type.name(), packet.id.toString(), packet.sender.toString()};
        try (Cursor row = db.query("relay", new String[]{"entry_id", "wire", "ingress", "reverse_hint", "queued"},
                "type = ? AND message_id = ? AND sender = ?", args, null, null, null)) {
            return row.moveToFirst() ? new Candidate(row) : null;
        }
    }

    private static boolean sameEvent(Packet original, Packet duplicate) {
        return original.recipient.equals(duplicate.recipient) && original.expiresAt == duplicate.expiresAt
                && Arrays.equals(original.payload(), duplicate.payload());
    }

    private static UUID consumeAcknowledged(SQLiteDatabase db, Packet packet) {
        if (packet.type.logical() != Packet.Type.ACK) return null;
        String[] args = {packet.id.toString(), packet.recipient.toString(),
                packet.sender.toString(), Long.toString(packet.expiresAt)};
        try (Cursor row = db.rawQuery("SELECT r.entry_id, r.ingress FROM relay r"
                + " WHERE r.type IN ('CHAT','SOS','SEALED_CHAT','SEALED_SOS') AND r.message_id = ? AND r.sender = ?"
                + " AND r.recipient = ? AND r.expires_at = ?"
                + " AND EXISTS (SELECT 1 FROM attempts a WHERE a.entry_id = r.entry_id"
                + " AND (a.transmitted = 1 OR a.state = 'SENDING')) LIMIT 2", args)) {
            if (!row.moveToFirst()) return null;
            long entryId = row.getLong(0);
            UUID ingress = UUID.fromString(row.getString(1));
            if (row.moveToNext()) return null;
            // Use the route hint without crediting an ACK the relay cannot authenticate.
            if (!packet.type.isSealed()) setQueued(db, entryId, false);
            return ingress;
        }
    }

    private static void markVisited(SQLiteDatabase db, long rowId, UUID neighbor) {
        ContentValues values = new ContentValues();
        values.put("state", "VISITED");
        String[] args = attemptKey(rowId, neighbor);
        if (db.update("attempts", values, "entry_id = ? AND neighbor = ?", args) != 0) return;
        if (count(db, "SELECT COUNT(*) FROM attempts WHERE entry_id = ?", new String[]{args[0]})
                >= MAX_NEIGHBORS - 1) return;
        values.put("entry_id", rowId);
        values.put("neighbor", neighbor.toString());
        db.insertOrThrow("attempts", null, values);
    }

    private static void setReverseHint(SQLiteDatabase db, long rowId, UUID neighbor) {
        ContentValues values = new ContentValues();
        values.put("reverse_hint", neighbor.toString());
        db.update("relay", values, "entry_id = ?", new String[]{Long.toString(rowId)});
    }

    private boolean rearmAcknowledgement(SQLiteDatabase db, long rowId, UUID neighbor) {
        ContentValues values = new ContentValues();
        values.put("state", "READY");
        String[] args = {Long.toString(rowId), neighbor.toString(), Integer.toString(policy.maxAttempts())};
        return db.update("attempts", values, "entry_id = ? AND neighbor = ? AND state = 'VISITED'"
                + " AND attempts < ?", args) > 0;
    }

    private static void setQueued(SQLiteDatabase db, long rowId, boolean queued) {
        ContentValues values = new ContentValues();
        values.put("queued", queued ? 1 : 0);
        db.update("relay", values, "entry_id = ?", new String[]{Long.toString(rowId)});
    }

    private static boolean canQueue(SQLiteDatabase db, Packet.Type type) {
        if (count(db, "SELECT COUNT(*) FROM relay WHERE queued = 1", null) >= MAX_LIVE) return false;
        if (type.logical() == Packet.Type.SOS) return true;
        if (count(db, "SELECT COUNT(*) FROM relay WHERE queued = 1"
                + " AND type IN ('CHAT','ACK','SEALED_CHAT','SEALED_ACK')", null)
                >= MAX_CHAT_AND_ACK) return false;
        return type.logical() != Packet.Type.CHAT
                || count(db, "SELECT COUNT(*) FROM relay WHERE queued = 1 AND type IN ('CHAT','SEALED_CHAT')", null) < MAX_CHAT;
    }

    private static int count(SQLiteDatabase db, String query, String[] args) {
        try (Cursor row = db.rawQuery(query, args)) {
            row.moveToFirst();
            return row.getInt(0);
        }
    }

    private static void prune(SQLiteDatabase db, long now) {
        db.delete("relay", "expires_at <= ?", new String[]{Long.toString(now)});
    }

    private static String[] attemptKey(long rowId, UUID neighbor) {
        return new String[]{Long.toString(rowId), neighbor.toString()};
    }

    private static ContentValues attemptValues(String state, long nextAttempt) {
        ContentValues values = new ContentValues();
        values.put("state", state);
        values.put("next_attempt", nextAttempt);
        return values;
    }
}
