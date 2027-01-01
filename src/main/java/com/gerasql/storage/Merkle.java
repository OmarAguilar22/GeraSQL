package com.gerasql.storage;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

// Resume las huellas de todas las páginas. Cambiar una solo recalcula su camino hasta la raíz
class Merkle {

    // niveles[0] son las hojas; el último tiene un solo elemento
    private final List<List<byte[]>> niveles = new ArrayList<>();
    private final MessageDigest sha;

    Merkle(List<byte[]> huellas) {
        this(huellas, false);
    }

    // Con las hojas ya calculadas, como las da hojas()
    static Merkle deHojas(List<byte[]> hojas) {
        return new Merkle(hojas, true);
    }

    private Merkle(List<byte[]> valores, boolean sonHojas) {

        sha = sha256();

        List<byte[]> nivel = new ArrayList<>();

        for (int id = 0; id < valores.size(); id++) {
            nivel.add(sonHojas ? valores.get(id) : hoja(sha, id, valores.get(id)));
        }

        niveles.add(nivel);

        while (nivel.size() > 1) {

            List<byte[]> superior = new ArrayList<>();

            for (int i = 0; i < nivel.size(); i += 2) {
                superior.add(padre(nivel, i));
            }

            niveles.add(superior);
            nivel = superior;
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    List<byte[]> hojas() {
        return niveles.get(0);
    }

    // id puede ser el siguiente al último: añade una página
    void poner(int id, byte[] huella) {

        int i = id;
        byte[] valor = hoja(sha, id, huella);

        for (int n = 0; ; n++) {

            if (n == niveles.size()) {
                niveles.add(new ArrayList<>());
            }

            List<byte[]> nivel = niveles.get(n);

            if (i == nivel.size()) {
                nivel.add(valor);
            } else {
                nivel.set(i, valor);
            }

            if (nivel.size() == 1) {
                return;
            }

            // Un nivel que acaba de pasar a tener dos elementos aún no tiene padre para el primero
            valor = padre(nivel, i & ~1);
            i /= 2;
        }
    }

    byte[] raiz() {
        int total = niveles.get(0).size();
        return resumir(sha, 2, ByteBuffer.allocate(4).putInt(total).array(),
                total == 0 ? new byte[0] : niveles.get(niveles.size() - 1).get(0));
    }

    // Se puede usar desde varios hilos
    static byte[] hoja(int id, byte[] huella) {
        return hoja(sha256(), id, huella);
    }

    private static byte[] hoja(MessageDigest sha, int id, byte[] huella) {
        return resumir(sha, 0, ByteBuffer.allocate(4).putInt(id).array(), huella);
    }

    // El último de un nivel impar sube solo
    private byte[] padre(List<byte[]> nivel, int i) {
        return i + 1 == nivel.size() ? nivel.get(i) : resumir(sha, 1, nivel.get(i), nivel.get(i + 1));
    }

    private static byte[] resumir(MessageDigest sha, int clase, byte[] a, byte[] b) {
        sha.update((byte) clase);
        sha.update(a);
        return sha.digest(b);
    }
}
