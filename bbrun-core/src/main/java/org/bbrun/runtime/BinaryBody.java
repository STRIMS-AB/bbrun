package org.bbrun.runtime;

import java.util.Base64;
import java.util.HexFormat;

/**
 * A request body of raw bytes, sent as they are with its content type: {@code bytes("logo.png")}
 * (a file) or {@code base64Bytes(text, type)}. A script reads its {@code size}, {@code sha256}
 * and {@code base64}, as it reads a response's.
 */
public record BinaryBody(byte[] bytes, String contentType) {

    public BinaryBody {
        bytes = bytes != null ? bytes : new byte[0];
    }

    public int size() {
        return bytes.length;
    }

    public String sha256() {
        return sha256(bytes);
    }

    public String base64() {
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** The SHA-256 of bytes, in lower-case hex. */
    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String toString() {
        return "<" + bytes.length + " bytes" + (contentType != null ? ", " + contentType : "") + ">";
    }
}
