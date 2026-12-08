package com.example.projecthawkeye.mesh;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** Persistent foreground chat history, outbox and receive receipts. */
public final class MeshStore extends SQLiteOpenHelper {
    private static final String DATABASE = "hawkeye_nearby.db";
    private static final int MAX_OUTBOX = 128;
    private static final int MAX_CHAT_OUTBOX = 112;
    private static final int MAX_HISTORY = 512;
    private static final int MAX_RECEIPTS = 4096;
    private static final long OPPORTUNISTIC_DELAY_MS = 6_000;
    private static final long CUSTODY_PAUSE_MS = 30_000;
    private static final String ACTIVE = "state IN ('PENDING','SENDING','SENT','FORWARDED')";
    private static final String DUE = "state IN ('PENDING','SENT','FORWARDED')"
            + " AND next_attempt <= ? AND expires_at > ? AND attempts < ?";
    private static final String TERMINAL = "state IN ('DELIVERED','FAILED','EXPIRED')";

    public enum State { PENDING, SENDING, SENT, FORWARDED, DELIVERED, FAILED, EXPIRED }

    public enum ReceiveResult { STORED, DUPLICATE, REJECTED }

    public static final class Message {
        public final UUID id;
        public final UUID peer;
        public final String text;
        public final boolean outgoing;
        public final State state;
        public final long timestamp;
        public final Packet.Type type;
        public final SosLocation location;

        public final boolean protectedMessage;

        Message(Cursor row, byte[] content) {
            id = UUID.fromString(row.getString(0));
            peer = UUID.fromString(row.getString(1));
            outgoing = row.getInt(3) != 0;
            state = State.valueOf(row.getString(4));
            timestamp = row.getLong(5);
            type = Packet.Type.fromCode(row.getInt(6));
            text = type == Packet.Type.CHAT ? new String(content, StandardCharsets.UTF_8) : "";
            location = type == Packet.Type.SOS ? SosLocation.decode(content) : null;
            protectedMessage = row.getInt(11) != 0 || !row.isNull(12);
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
        try (Cursor row = database.rawQuery("SELECT COUNT(*) FROM messages WHERE outgoing = 1"
                + " AND " + ACTIVE + " AND expires_at > ?", new String[]{Long.toString(now)})) {
            row.moveToFirst();
            return row.getInt(0);
        }
    }

    public MeshStore(Context context) {
        this(context, new DeliveryPolicy());
    }

    public MeshStore(Context context, DeliveryPolicy policy) {
        this(context, DATABASE, policy);
    }

    MeshStore(Context context, String name, DeliveryPolicy policy) {
        this(context, name, policy, null);
    }

    public MeshStore(Context context, StorageCipher cipher) {
        this(context, DATABASE, new DeliveryPolicy(), cipher);
    }

    MeshStore(Context context, String name, DeliveryPolicy policy, StorageCipher cipher) {
        super(context.getApplicationContext(), name, null, 3);
        this.policy = policy;
        this.cipher = cipher;
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE messages ("
                + "id TEXT NOT NULL, peer TEXT NOT NULL, local_id TEXT NOT NULL,"
                + " body TEXT NOT NULL, outgoing INTEGER NOT NULL, state TEXT NOT NULL,"
                + " expires_at INTEGER NOT NULL, created_at INTEGER NOT NULL,"
                + " attempts INTEGER NOT NULL DEFAULT 0, next_attempt INTEGER NOT NULL DEFAULT 0,"
                + " PRIMARY KEY(peer, id, outgoing))");
        db.execSQL("CREATE INDEX outbox_due ON messages(outgoing, peer, next_attempt)");
        db.execSQL("CREATE TABLE receipts ("
                + "peer TEXT NOT NULL, id TEXT NOT NULL, local_id TEXT NOT NULL,"
                + " expires_at INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY(peer, id))");
        db.execSQL("CREATE INDEX receipt_expiry ON receipts(expires_at)");
        addRelayColumns(db);
        addSecureColumns(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (newVersion != 3 || oldVersion < 1 || oldVersion > 2) {
            throw new IllegalStateException("Missing nearby database migration");
        }
        if (oldVersion == 1) addRelayColumns(db);
        addSecureColumns(db);
    }

    private static void addRelayColumns(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE messages ADD COLUMN kind INTEGER NOT NULL DEFAULT 2");
        db.execSQL("ALTER TABLE messages ADD COLUMN sos BLOB");
        db.execSQL("ALTER TABLE messages ADD COLUMN via TEXT");
        db.execSQL("ALTER TABLE messages ADD COLUMN handoff TEXT");
        db.execSQL("ALTER TABLE receipts ADD COLUMN kind INTEGER NOT NULL DEFAULT 2");
        db.execSQL("ALTER TABLE receipts ADD COLUMN sos BLOB");
    }

    private static void addSecureColumns(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE messages ADD COLUMN content BLOB");
        db.execSQL("ALTER TABLE messages ADD COLUMN envelope BLOB");
        db.execSQL("ALTER TABLE messages ADD COLUMN key_binding TEXT");
        db.execSQL("ALTER TABLE messages ADD COLUMN protected_message INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE receipts ADD COLUMN content BLOB");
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
            migrateContent(db, "messages", false);
            migrateContent(db, "receipts", true);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private void migrateContent(SQLiteDatabase db, String table, boolean receipt) {
        String select = "SELECT rowid,id,peer,local_id,expires_at,kind,body,sos,"
                + (receipt ? "0" : "outgoing,state") + " FROM " + table + " WHERE content IS NULL LIMIT 64";
        while (true) {
            try (Cursor row = db.rawQuery(select, null)) {
                if (!row.moveToFirst()) return;
                do {
                    Packet.Type type = Packet.Type.fromCode(row.getInt(5));
                    Packet item = storedPacket(type, row.getString(1), row.getString(2), row.getString(3),
                            row.getLong(4), row.getInt(8) != 0, legacyContent(type, row.getString(6), row.getBlob(7)));
                    ContentValues update = encryptedContent(item, receipt);
                    if (!receipt && row.getInt(8) != 0 && !isTerminal(State.valueOf(row.getString(9)))) {
                        update.put("state", State.PENDING.name());
                        update.put("attempts", 0);
                        update.put("next_attempt", 0);
                        update.putNull("via");
                        update.putNull("handoff");
                    }
                    db.update(table, update, "rowid = ?", new String[]{Long.toString(row.getLong(0))});
                } while (row.moveToNext());
            }
        }
    }

    private static boolean isTerminal(State state) {
        return state == State.DELIVERED || state == State.FAILED || state == State.EXPIRED;
    }

    public boolean enqueue(Packet chat, long now) {
        if (!chat.type.isMessage() || !Protocol.isCurrent(chat, now)) {
            return false;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            maintain(db, now);
            boolean stored = false;
            String queued = "SELECT COUNT(*) FROM messages WHERE outgoing = 1 AND " + ACTIVE;
            if (count(db, queued) < MAX_OUTBOX
                    && (chat.type == Packet.Type.SOS || count(db, queued + " AND kind = 2") < MAX_CHAT_OUTBOX)) {
                ContentValues values = messageValues(chat, now, true, State.PENDING);
                values.put("next_attempt", now);
                stored = db.insertWithOnConflict("messages", null, values,
                        SQLiteDatabase.CONFLICT_IGNORE) != -1;
            }
            db.setTransactionSuccessful();
            return stored;
        } finally {
            db.endTransaction();
        }
    }

    public Packet beginAttempt(UUID peer, long now) {
        Packet next = nextAttempt(peer, false, Collections.emptySet(), Packet.Type.CHAT, now);
        return next != null && beginAttempt(next, peer, now) ? next : null;
    }

    public Packet nextAttempt(UUID neighbor, boolean advanced, Set<UUID> hints, Packet.Type type, long now) {
        return nextAttempt(neighbor, advanced, hints, type, now, null);
    }

    public Packet nextAttempt(UUID neighbor, boolean advanced, Set<UUID> hints, Packet.Type type, long now,
                              Function<UUID, String> trustedFingerprint) {
        String[] args = {Integer.toString(type.code), Long.toString(now), Long.toString(now),
                Integer.toString(policy.maxAttempts())};
        Packet best = null;
        int bestRank = 0;
        try (Cursor row = getReadableDatabase().rawQuery(
                "SELECT id, local_id, peer, expires_at, body, sos, created_at, handoff,content,key_binding"
                + " FROM messages WHERE outgoing = 1 AND kind = ? AND " + DUE
                + " ORDER BY next_attempt, created_at, rowid", args)) {
            while (row.moveToNext()) {
                UUID recipient = UUID.fromString(row.getString(2));
                if (trustedFingerprint != null) {
                    String trusted = trustedFingerprint.apply(recipient);
                    if (trusted == null || (!row.isNull(9) && !trusted.equals(row.getString(9)))) continue;
                }
                boolean direct = recipient.equals(neighbor);
                if (!direct && (!advanced || neighbor.toString().equals(row.getString(7))
                        || (type == Packet.Type.CHAT && !hints.contains(recipient)
                            && now - row.getLong(6) < OPPORTUNISTIC_DELAY_MS))) {
                    continue;
                }
                UUID id = UUID.fromString(row.getString(0));
                UUID sender = UUID.fromString(row.getString(1));
                Packet packet = storedPacket(type, id.toString(), recipient.toString(), sender.toString(),
                        row.getLong(3), true, null);
                int rank = Routing.rank(packet, sender, null, neighbor, advanced, null, hints);
                if (rank <= bestRank) continue;
                best = withContent(packet, readContent(packet, false, row.getBlob(8),
                        row.getString(4), row.getBlob(5)));
                bestRank = rank;
                if (rank == 3) break;
            }
        }
        return best;
    }

    public Packet durableEnvelope(Packet item, String binding, Supplier<Packet> protect) {
        if (binding == null) return null;
        SQLiteDatabase db = getWritableDatabase();
        String[] key = outgoingArgs(item);
        try (Cursor row = db.query("messages", new String[]{"envelope", "key_binding"}, outgoingKey(),
                key, null, null, null)) {
            if (!row.moveToFirst()) return null;
            if (!row.isNull(0)) {
                return binding.equals(row.getString(1)) ? Protocol.decode(row.getBlob(0)) : null;
            }
        }
        Packet protectedItem = protect.get();
        ContentValues update = new ContentValues();
        update.put("envelope", Protocol.encode(protectedItem));
        update.put("key_binding", binding);
        return db.update("messages", update, outgoingKey() + " AND envelope IS NULL", key) == 1
                ? protectedItem : null;
    }

    public boolean beginAttempt(Packet packet, UUID neighbor, long now) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String key = outgoingKey() + " AND kind = ? AND " + DUE;
            String[] args = {packet.recipient.toString(), packet.id.toString(), packet.sender.toString(),
                    Long.toString(packet.expiresAt), Integer.toString(packet.type.code), Long.toString(now),
                    Long.toString(now), Integer.toString(policy.maxAttempts())};
            boolean claimed = false;
            try (Cursor row = db.query("messages", new String[]{"attempts"}, key, args, null, null, null)) {
                if (row.moveToFirst()) {
                    int attempts = row.getInt(0) + 1;
                    ContentValues update = stateValues(State.SENDING);
                    update.put("attempts", attempts);
                    update.put("next_attempt", policy.retryAt(attempts, now));
                    update.put("via", neighbor.toString());
                    claimed = db.update("messages", update, key, args) != 0;
                    if (claimed && attempts > 1 && diagnostics != null) {
                        diagnostics.increment(MeshDiagnostics.Counter.RETRIES);
                    }
                }
            }
            db.setTransactionSuccessful();
            return claimed;
        } finally {
            db.endTransaction();
        }
    }

    public void finishAttempt(Packet chat, boolean sent, long now) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String key = outgoingKey() + " AND state = 'SENDING'";
            String[] args = outgoingArgs(chat);
            try (Cursor row = db.query("messages", new String[]{"attempts", "next_attempt", "handoff"},
                    key, args, null, null, null)) {
                if (row.moveToFirst()) {
                    int attempts = row.getInt(0);
                    if (chat.expiresAt <= now) {
                        int expired = db.update("messages", stateValues(State.EXPIRED), key, args);
                        if (diagnostics != null) diagnostics.add(MeshDiagnostics.Counter.MESSAGES_EXPIRED, expired);
                        pruneHistory(db);
                    } else {
                        State state = row.isNull(2) ? (sent ? State.SENT : State.PENDING) : State.FORWARDED;
                        ContentValues values = stateValues(state);
                        // Give a completed write a full ACK window. Failed writes keep the
                        // original backoff unless the failure itself took longer than that window.
                        long scheduled = sent || row.getLong(1) <= now
                                ? policy.retryAt(attempts, now) : row.getLong(1);
                        values.put("next_attempt", scheduled);
                        db.update("messages", values, key, args);
                    }
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public boolean acknowledge(Packet ack, long now) {
        if (ack.type != Packet.Type.ACK || !Protocol.isCurrent(ack, now)) {
            return false;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String[] args = {ack.sender.toString(), ack.id.toString(),
                    ack.recipient.toString(), Long.toString(ack.expiresAt)};
            boolean updated = db.update("messages", stateValues(State.DELIVERED),
                    outgoingKey() + " AND attempts > 0" + (cipher == null ? "" : " AND envelope IS NOT NULL")
                    + " AND state IN ('PENDING','SENDING','SENT','FORWARDED','FAILED')", args) != 0;
            if (updated) {
                pruneHistory(db);
            }
            db.setTransactionSuccessful();
            return updated;
        } finally {
            db.endTransaction();
        }
    }

    public boolean hasDeliveryReceipt(Packet ack) {
        if (ack.type != Packet.Type.ACK) return false;
        try (Cursor row = getReadableDatabase().query("messages", new String[]{"id"},
                outgoingKey() + " AND state = 'DELIVERED'" + (cipher == null ? "" : " AND envelope IS NOT NULL"),
                new String[]{ack.sender.toString(),
                        ack.id.toString(), ack.recipient.toString(), Long.toString(ack.expiresAt)},
                null, null, null)) {
            return row.moveToFirst();
        }
    }

    public boolean markForwarded(Protocol.Custody receipt, UUID neighbor, long now) {
        if (!receipt.type.logical().isMessage() || receipt.recipient.equals(neighbor) || receipt.expiresAt <= now) return false;
        ContentValues update = stateValues(State.FORWARDED);
        update.put("handoff", neighbor.toString());
        update.put("next_attempt", now + CUSTODY_PAUSE_MS);
        return getWritableDatabase().update("messages", update,
                outgoingKey() + " AND kind = ? AND via = ? AND attempts > 0"
                        + (cipher == null ? "" : " AND envelope IS NOT NULL")
                        + " AND state IN ('PENDING','SENDING','SENT','FORWARDED','FAILED')",
                new String[]{receipt.recipient.toString(), receipt.id.toString(), receipt.sender.toString(),
                        Long.toString(receipt.expiresAt), Integer.toString(receipt.type.logical().code),
                        neighbor.toString()}) != 0;
    }

    public ReceiveResult receive(Packet chat, long now) {
        if (!chat.type.isMessage() || !Protocol.isCurrent(chat, now)) {
            return ReceiveResult.REJECTED;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String[] key = {chat.sender.toString(), chat.id.toString()};
            String body = chat.type == Packet.Type.CHAT ? Protocol.text(chat) : "";
            byte[] sos = chat.type == Packet.Type.SOS ? chat.payload() : null;
            ReceiveResult result;
            try (Cursor row = db.query("receipts", new String[]{"local_id", "expires_at", "body", "kind", "sos", "content"},
                    "peer = ? AND id = ?", key, null, null, null)) {
                if (row.moveToFirst()) {
                    boolean same = chat.recipient.toString().equals(row.getString(0))
                            && chat.expiresAt == row.getLong(1) && chat.type.code == row.getInt(3)
                            && Arrays.equals(chat.payload(), readContent(chat, true, row.getBlob(5),
                                row.getString(2), row.getBlob(4)));
                    result = same ? ReceiveResult.DUPLICATE : ReceiveResult.REJECTED;
                    db.setTransactionSuccessful();
                    return result;
                }
            }
            pruneReceipts(db, now);
            if (count(db, "SELECT COUNT(*) FROM receipts") < MAX_RECEIPTS) {
                ContentValues receipt = new ContentValues();
                receipt.put("peer", key[0]);
                receipt.put("id", key[1]);
                receipt.put("local_id", chat.recipient.toString());
                receipt.put("expires_at", chat.expiresAt);
                receipt.put("body", body);
                receipt.put("kind", chat.type.code);
                receipt.put("sos", sos);
                if (cipher != null) receipt.putAll(encryptedContent(chat, true));
                db.insertOrThrow("receipts", null, receipt);
                // A receipt can expire while its history row remains. Preserve that row
                // if a sender attempts to reuse the identifier with a different expiry.
                if (db.insertWithOnConflict("messages", null,
                        messageValues(chat, now, false, State.DELIVERED),
                        SQLiteDatabase.CONFLICT_IGNORE) == -1) {
                    return ReceiveResult.REJECTED;
                }
                pruneHistory(db);
                result = ReceiveResult.STORED;
            } else {
                result = ReceiveResult.REJECTED;
            }
            db.setTransactionSuccessful();
            return result;
        } finally {
            db.endTransaction();
        }
    }

    public boolean maintain(long now) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            boolean changed = maintain(db, now);
            pruneReceipts(db, now);
            db.setTransactionSuccessful();
            return changed;
        } finally {
            db.endTransaction();
        }
    }

    public void recover(long now) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            // An interrupted write may have reached the recipient. Keep its persisted
            // attempt and delay, and allow a late ACK or a deduplicated retry.
            db.execSQL("UPDATE messages SET state = CASE WHEN handoff IS NULL THEN 'PENDING'"
                    + " ELSE 'FORWARDED' END WHERE outgoing = 1 AND state = 'SENDING'");
            maintain(db, now);
            pruneReceipts(db, now);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public List<Message> history(UUID peer) {
        return listMessages("kind = 2 AND peer = ?", new String[]{peer.toString()});
    }

    public List<Message> emergencies() {
        return listMessages("kind = 4", null);
    }

    private List<Message> listMessages(String condition, String[] args) {
        List<Message> messages = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT id, peer, body, outgoing, state, created_at, kind, sos,content,local_id,expires_at,"
                + " protected_message,envelope"
                + " FROM messages WHERE " + condition + " ORDER BY created_at, rowid", args)) {
            while (rows.moveToNext()) {
                Packet header = storedPacket(Packet.Type.fromCode(rows.getInt(6)), rows.getString(0),
                        rows.getString(1), rows.getString(9), rows.getLong(10), rows.getInt(3) != 0, null);
                messages.add(new Message(rows, readContent(header, false, rows.getBlob(8),
                        rows.getString(2), rows.getBlob(7))));
            }
        }
        return messages;
    }

    private boolean maintain(SQLiteDatabase db, long now) {
        String time = Long.toString(now);
        int expired = db.update("messages", stateValues(State.EXPIRED),
                "outgoing = 1 AND " + ACTIVE + " AND expires_at <= ?", new String[]{time});
        int failed = db.update("messages", stateValues(State.FAILED),
                "outgoing = 1 AND handoff IS NULL AND state IN ('PENDING','SENT')"
                        + " AND attempts >= ? AND next_attempt <= ?",
                new String[]{Integer.toString(policy.maxAttempts()), time});
        if (expired + failed > 0) {
            if (diagnostics != null) {
                diagnostics.add(MeshDiagnostics.Counter.MESSAGES_FAILED, failed);
                diagnostics.add(MeshDiagnostics.Counter.MESSAGES_EXPIRED, expired);
            }
            pruneHistory(db);
            return true;
        }
        return false;
    }

    private static int count(SQLiteDatabase db, String query) {
        try (Cursor result = db.rawQuery(query, null)) {
            result.moveToFirst();
            return result.getInt(0);
        }
    }

    private static void pruneHistory(SQLiteDatabase db) {
        db.execSQL("DELETE FROM messages WHERE rowid IN (SELECT rowid FROM messages WHERE "
                + TERMINAL + " ORDER BY created_at DESC, rowid DESC LIMIT -1 OFFSET ?)",
                new Object[]{MAX_HISTORY});
    }

    private static void pruneReceipts(SQLiteDatabase db, long now) {
        db.delete("receipts", "expires_at <= ?", new String[]{Long.toString(now)});
    }

    private static String outgoingKey() {
        return "outgoing = 1 AND peer = ? AND id = ? AND local_id = ? AND expires_at = ?";
    }

    private static String[] outgoingArgs(Packet chat) {
        return new String[]{chat.recipient.toString(), chat.id.toString(),
                chat.sender.toString(), Long.toString(chat.expiresAt)};
    }

    private static ContentValues stateValues(State state) {
        ContentValues values = new ContentValues();
        values.put("state", state.name());
        return values;
    }

    private ContentValues messageValues(Packet chat, long now, boolean outgoing, State state) {
        ContentValues values = stateValues(state);
        values.put("id", chat.id.toString());
        values.put("peer", (outgoing ? chat.recipient : chat.sender).toString());
        values.put("local_id", (outgoing ? chat.sender : chat.recipient).toString());
        values.put("kind", chat.type.code);
        values.put("body", chat.type == Packet.Type.CHAT ? Protocol.text(chat) : "");
        if (chat.type == Packet.Type.SOS) values.put("sos", chat.payload());
        values.put("outgoing", outgoing ? 1 : 0);
        values.put("expires_at", chat.expiresAt);
        values.put("created_at", now);
        if (cipher != null) {
            values.putAll(encryptedContent(chat, false));
            if (!outgoing) values.put("protected_message", 1);
        }
        return values;
    }

    private ContentValues encryptedContent(Packet item, boolean receipt) {
        ContentValues values = new ContentValues();
        values.put("content", cipher.encryptAtRest(storageAad(item, receipt), item.payload()));
        values.put("body", "");
        values.putNull("sos");
        return values;
    }

    private byte[] readContent(Packet item, boolean receipt, byte[] blob, String body, byte[] sos) {
        if (blob == null) return legacyContent(item.type, body, sos);
        if (cipher == null) throw new SecurityException("Local content key unavailable");
        return cipher.decryptAtRest(storageAad(item, receipt), blob);
    }

    private static byte[] storageAad(Packet item, boolean receipt) {
        byte[] wire = Protocol.authenticationData(item);
        byte[] aad = Arrays.copyOf(wire, wire.length + 1);
        aad[wire.length] = (byte) (receipt ? 2 : 1);
        return aad;
    }

    private static byte[] legacyContent(Packet.Type type, String body, byte[] sos) {
        return type == Packet.Type.SOS ? sos : body.getBytes(StandardCharsets.UTF_8);
    }

    private static Packet storedPacket(Packet.Type type, String id, String peer, String local, long expiry,
                                       boolean outgoing, byte[] content) {
        UUID remote = UUID.fromString(peer);
        UUID here = UUID.fromString(local);
        return new Packet(type, UUID.fromString(id), outgoing ? here : remote, outgoing ? remote : here,
                expiry, Protocol.DEFAULT_HOPS, 0, content == null ? new byte[0] : content);
    }

    private static Packet withContent(Packet header, byte[] content) {
        return new Packet(header.type, header.id, header.sender, header.recipient, header.expiresAt,
                header.hopsRemaining, header.hopCount, content);
    }
}
