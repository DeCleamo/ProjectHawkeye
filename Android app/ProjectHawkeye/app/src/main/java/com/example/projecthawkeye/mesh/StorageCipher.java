package com.example.projecthawkeye.mesh;

/** Locally authenticated storage for content moved out of legacy SQLite columns. */
public interface StorageCipher {
    byte[] encryptAtRest(byte[] aad, byte[] clear);
    byte[] decryptAtRest(byte[] aad, byte[] blob);
}
