package com.example.projecthawkeye.mesh;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

public final class MeshIdentity {
    static final String PREFERENCES = "hawkeye_nearby";
    public final UUID id;
    private final SharedPreferences preferences;
    private final String defaultName;

    private MeshIdentity(UUID id, SharedPreferences preferences, String defaultName) {
        this.id = id;
        this.preferences = preferences;
        this.defaultName = defaultName;
    }

    public static MeshIdentity load(Context context, String suggestedName) throws IOException {
        AtomicFile file = identityFile(context);
        UUID id;
        try {
            id = UUID.fromString(new String(file.readFully(), StandardCharsets.US_ASCII));
        } catch (FileNotFoundException e) {
            id = UUID.randomUUID();
            FileOutputStream stream = file.startWrite();
            try {
                stream.write(id.toString().getBytes(StandardCharsets.US_ASCII));
                file.finishWrite(stream);
            } catch (IOException writeFailure) {
                file.failWrite(stream);
                throw writeFailure;
            }
            if (!id.toString().equals(new String(file.readFully(), StandardCharsets.US_ASCII))) {
                throw new IOException("Unable to persist the installation identity");
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("Unable to read the installation identity", e);
        }
        String name = "HWK-" + id.toString().substring(0, 8).toUpperCase(Locale.ROOT);
        if (suggestedName != null) {
            try {
                Protocol.hello(id, suggestedName);
                name = suggestedName;
            } catch (IllegalArgumentException ignored) {
                // Use the installation-specific default when the infrastructure label is incompatible.
            }
        }
        return new MeshIdentity(id, context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE), name);
    }

    /** Read the installation ID without creating an identity just to show diagnostics. */
    public static UUID existingId(Context context) {
        try {
            return UUID.fromString(new String(identityFile(context).readFully(), StandardCharsets.US_ASCII));
        } catch (IOException | IllegalArgumentException unavailable) {
            return null;
        }
    }

    private static AtomicFile identityFile(Context context) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(), "hawkeye-nearby-id"));
    }

    public String name() {
        return preferences.getString("name", defaultName);
    }

    public boolean setName(String name) {
        Protocol.hello(id, name);
        return preferences.edit().putString("name", name).commit();
    }
}
