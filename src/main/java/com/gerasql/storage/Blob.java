package com.gerasql.storage;

import java.util.Arrays;
import java.util.HexFormat;

// Bytes tal cual. Se escriben y se muestran como \x0a1b
public final class Blob implements Comparable<Blob> {

    private final byte[] bytes;

    public Blob(byte[] bytes) {
        this.bytes = bytes.clone();
    }

    static Blob leer(String texto) {

        if (!texto.startsWith("\\x")) {
            throw new IllegalArgumentException("Un BLOB se escribe en hexadecimal: X'0a1b' o '\\x0a1b'");
        }

        return new Blob(HexFormat.of().parseHex(texto, 2, texto.length()));
    }

    public byte[] getBytes() {
        return bytes.clone();
    }

    public int longitud() {
        return bytes.length;
    }

    @Override
    public int compareTo(Blob otro) {
        return Arrays.compareUnsigned(bytes, otro.bytes);
    }

    @Override
    public boolean equals(Object otro) {
        return otro instanceof Blob blob && Arrays.equals(bytes, blob.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return "\\x" + HexFormat.of().formatHex(bytes);
    }
}
